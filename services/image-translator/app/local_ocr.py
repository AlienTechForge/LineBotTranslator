"""The OCR that runs inside this process: RapidOCR with the PP-OCRv6 small models its package carries (OCR_ENGINE=rapidocr).

One set of models reads Chinese, English and Japanese. A line of text is one `Word`: the engine gives no words,
paragraphs, blocks or languages (`lang` stays None and the source language is then guessed from the script).

The ONNX sessions are built here, from the files in the package, for two reasons. RapidOCR would fetch a model whose
checksum is wrong from the internet: with our own sessions nothing is ever downloaded. And the idle threads of ONNX
Runtime spin while they wait, which took 6 cores for a limit of 4 threads: spinning is off.

Nothing in here logs a text: one line per read, with the engine, the time, the number of lines and the image size.

    python -m app.local_ocr     # checks the model files and reads one picture; the image build runs it without network
"""

from __future__ import annotations

import hashlib
import io
import logging
import threading
import time
from functools import lru_cache
from importlib.util import find_spec
from pathlib import Path

from . import deadline
from .config import get_settings
from .models import ModeError, OcrResult, Word, polygon_height

log = logging.getLogger("lab.ocr")

# RapidOCR stage -> (file in rapidocr/models, SHA-256) of rapidocr==3.10.1. A new release can bring other models:
# read pictures with it again (recognition, time, memory) before changing a checksum.
MODELS = {
    "Det": ("PP-OCRv6_det_small.onnx", "090f04abcd9d9a7498bc4ebf677e4cb9bdce1fe4197ddb7e529f1ef44e1ff94f"),
    "Cls": ("ch_ppocr_mobile_v2.0_cls_mobile.onnx", "e47acedf663230f8863ff1ab0e64dd2d82b838fceb5957146dab185a89d6215c"),
    "Rec": ("PP-OCRv6_rec_small.onnx", "6f327246b50388f3c176ae304bd95767ea6dc0c9ae92153ef8cbe210b3c14884"),
}
# How sure the engine must be that a line is upside down before it turns it. At its own 0.9 about one upright line
# in forty of a chat screenshot was turned and came out as garbage; at 0.98 none was, and upside-down text is still read.
UPSIDE_DOWN_MIN_SCORE = 0.98

READ_SLOT = threading.BoundedSemaphore(1)  # one picture at a time, process wide


def models_dir() -> Path:
    spec = find_spec("rapidocr")  # does not import the package
    if spec is None or not spec.origin:
        raise ModuleNotFoundError("rapidocr is not installed")
    return Path(spec.origin).parent / "models"


def wrong_models() -> list[str]:
    """The model files that are missing or are not the ones this code was measured with."""
    folder = models_dir()
    return [
        name for name, sha256 in MODELS.values()
        if not (folder / name).is_file() or hashlib.sha256((folder / name).read_bytes()).hexdigest() != sha256
    ]  # fmt: skip


@lru_cache(maxsize=1)  # a failure is not kept: the next read tries again
def _engine(threads: int):
    import onnxruntime
    from omegaconf import flag_override
    from rapidocr import RapidOCR

    folder = models_dir()
    engine = RapidOCR(params={"Global.log_level": "error", "Cls.cls_thresh": UPSIDE_DOWN_MIN_SCORE})
    with flag_override(engine.cfg, ["struct", "allow_objects"], [False, True]):
        for stage, (name, _) in MODELS.items():
            options = onnxruntime.SessionOptions()
            options.intra_op_num_threads = threads
            options.inter_op_num_threads = 1
            options.add_session_config_entry("session.intra_op.allow_spinning", "0")
            options.enable_cpu_mem_arena = False  # as RapidOCR does: the memory goes back after a big picture
            options.log_severity_level = 4
            engine.cfg[stage].session = onnxruntime.InferenceSession(
                str(folder / name), options, providers=["CPUExecutionProvider"]
            )
    return engine


def _words(result, width: int, height: int) -> list[Word]:
    """One Word per line, in the order of the engine; corners outside the picture are moved to its edge."""
    texts = getattr(result, "txts", None)  # None when no text was found
    if not texts:
        return []
    words: list[Word] = []
    for line, (box, text, score) in enumerate(zip(result.boxes, texts, result.scores)):
        polygon = [(min(max(float(x), 0.0), float(width)), min(max(float(y), 0.0), float(height))) for x, y in box]
        words.append(
            Word(
                id=f"w{line + 1:04d}",
                text=text,
                polygon=polygon,
                confidence=float(score),
                brk="LINE_BREAK",
                para=line,
                block=line,
                height=round(polygon_height(polygon), 2),
            )
        )
    return words


def read(image_bytes: bytes, width: int, height: int) -> OcrResult:
    """Read a picture. Waits for its turn no longer than the request may live (deadline.DeadlineExceeded)."""
    with deadline.slot(READ_SLOT):
        t0 = time.perf_counter()
        try:
            result = _engine(get_settings().ocr_threads)(image_bytes)
        except Exception as exc:  # noqa: BLE001 - a missing package, a damaged model, a failed inference
            # the class name only: the message can carry a traceback with local paths
            raise ModeError(f"the local OCR engine failed ({type(exc).__name__})") from exc
        words = _words(result, width, height)
        ms = (time.perf_counter() - t0) * 1000
    log.info("stage=ocr engine=rapidocr ms=%d lines=%d image=%dx%d", ms, len(words), width, height)
    return OcrResult(width=width, height=height, words=words, text="\n".join(w.text for w in words))


def sample_picture(lines: list[str]) -> bytes:
    """A PNG of 720 x 300 px with up to three lines of text, for the checks that run outside the tests."""
    from PIL import Image, ImageDraw

    from .fonts import load_font, resolve_font

    picture = Image.new("RGB", (720, 300), (250, 250, 250))
    draw, font = ImageDraw.Draw(picture), load_font(resolve_font(True), 38)
    for i, line in enumerate(lines):
        draw.text((40, 30 + i * 80), line, font=font, fill=(20, 20, 20))
    buf = io.BytesIO()
    picture.save(buf, "PNG")
    return buf.getvalue()


def self_check() -> str | None:
    """What is wrong with the engine in this environment; None when it reads a picture."""
    wrong = wrong_models()
    if wrong:
        return f"not the expected model files: {', '.join(wrong)}"
    lines = ["Meeting at 3:30 PM", "明日の会議は三時からです", "今天的天氣真的非常好"]
    found = [w.text.replace(" ", "") for w in read(sample_picture(lines), 720, 300).words]
    missing = sum(line.replace(" ", "") not in found for line in lines)
    return f"{missing} of {len(lines)} lines were not read" if missing else None


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    problem = self_check()
    if problem:
        raise SystemExit(f"local OCR self-check failed: {problem}")
    print("local OCR self-check passed")
