"""OCR_ENGINE=rapidocr: how its lines become words, what happens when it fails, its limits, and the real engine on drawn text."""

import io
import logging
import subprocess
import sys
import threading
import time
from pathlib import Path
from types import SimpleNamespace

import numpy as np
import ocr_pictures as pictures
import pytest
from fastapi.testclient import TestClient
from helpers import needs_cjk_font
from PIL import Image
from policy_rig import Rig, judged
from scenario import judge_record, png_of_size

from app import claude_units, deadline, jobs, judge, local_ocr, segment, vision
from app.config import get_settings
from app.imaging import load_image
from app.main import create_app
from app.models import ClaudeUnit, ModeError

TOKEN = "service-secret-token"
HEADERS = {"X-Service-Token": TOKEN}


def result(*lines):
    """What the engine returns: (box, text, score) per line, or nothing at all."""
    if not lines:
        return SimpleNamespace(boxes=None, txts=None, scores=None)
    boxes, texts, scores = zip(*lines)
    return SimpleNamespace(boxes=np.array(boxes, dtype=np.float32), txts=texts, scores=scores)


@pytest.fixture
def engine(monkeypatch):
    """A scripted engine: `engine.answer` is what it returns or raises; the calls are counted."""
    fake = SimpleNamespace(answer=result(), calls=0)

    def read(image_bytes):
        fake.calls += 1
        if isinstance(fake.answer, Exception):
            raise fake.answer
        return fake.answer

    monkeypatch.setattr(local_ocr, "_engine", lambda threads: read)
    return fake


@pytest.fixture
def client(monkeypatch, tmp_path):
    monkeypatch.setenv("LAB_DATA_DIR", str(tmp_path / "data"))
    monkeypatch.setenv("SERVICE_TOKEN", TOKEN)
    return TestClient(create_app())


def translate(client, picture: bytes | None = None, **data):
    return client.post(
        "/v1/translations", headers=HEADERS, files={"image": ("a.png", picture or png_of_size((80, 60)), "image/png")},
        data={"target_lang": "zh-TW", **data},
    )  # fmt: skip


BOX = [[10, 20], [110, 20], [110, 50], [10, 50]]


# ---------------------------------------------------------------- the settings


@pytest.mark.parametrize("value", [None, "", "  ", "tesseract", "rapidocr", "RapidOCR"])
def test_the_local_engine_is_used_unless_google_is_asked_for(monkeypatch, value):
    if value is not None:
        monkeypatch.setenv("OCR_ENGINE", value)
    assert get_settings().ocr_engine == "rapidocr"
    monkeypatch.setenv("OCR_ENGINE", "google")
    assert get_settings().ocr_engine == "google"


@pytest.mark.parametrize(
    ("value", "threads"),
    [(None, 4), ("", 4), ("1", 1), ("7", 7), ("16", 16), ("0", 4), ("17", 4), ("-2", 4), ("2.5", 4), ("many", 4)],
)
def test_the_thread_limit_is_a_whole_number_from_1_to_16_and_4_otherwise(monkeypatch, value, threads):
    if value is not None:
        monkeypatch.setenv("OCR_THREADS", value)
    assert get_settings().ocr_threads == threads


# ---------------------------------------------------------------- one line is one word


def test_every_line_becomes_one_word_in_the_order_of_the_engine(engine):
    tilted = [[100, 90], [180, 100], [177, 124], [97, 114]]
    engine.answer = result((tilted, "second by position", 0.75), (BOX, "明日の 会議", 0.98))
    read = vision.ocr_words(b"x", 200, 150)
    assert (read.width, read.height, read.text) == (200, 150, "second by position\n明日の 会議")
    first, second = read.words
    assert [w.id for w in read.words] == ["w0001", "w0002"]
    assert first.polygon == [tuple(map(float, point)) for point in tilted] and first.confidence == pytest.approx(0.75)
    assert first.height == pytest.approx(24.19, abs=0.01) and second.height == 30.0  # the short side of the box
    for i, word in enumerate(read.words):
        assert (word.brk, word.para, word.block, word.lang, word.detected_languages) == ("LINE_BREAK", i, i, None, [])


def test_corners_outside_the_picture_move_to_its_edge(engine):
    engine.answer = result(([[-4, -2], [205, -2], [205, 31], [-4, 31]], "edge", 0.9))
    word = vision.ocr_words(b"x", 200, 30).words[0]
    assert word.polygon == [(0.0, 0.0), (200.0, 0.0), (200.0, 30.0), (0.0, 30.0)]


def test_a_picture_without_text_is_no_text(engine, client):
    assert vision.ocr_words(b"x", 80, 60).words == []
    body = translate(client).json()
    assert (body["status"], body["reason"]) == ("no_text", "no_text")


def test_the_mock_never_reaches_the_engine(monkeypatch, engine):
    monkeypatch.setenv("LAB_MOCK", "1")
    for name in ("rapidocr", "google"):
        monkeypatch.setenv("OCR_ENGINE", name)
        assert vision.ocr_words(b"x", 640, 480).words
    assert engine.calls == 0


def test_the_three_callers_go_through_the_same_entry(engine):
    engine.answer = result((BOX, "text", 0.9))
    image = load_image(png_of_size((200, 100)))
    assert jobs.SourceOcr(image).get().words[0].text == "text"
    fields = jobs.check_output(
        jobs.SourceOcr(image), image, image.data, (200, 100), "en", {"judge": False, "verify_details": False, "ocr": True}
    )
    assert engine.calls == 3 and fields["verify_error"] is None  # the source, then the source and the output of the check


# ---------------------------------------------------------------- failures stay inside the request


@pytest.mark.parametrize("failure", [ModuleNotFoundError("No module named 'rapidocr'"), FileNotFoundError("/models/x.onnx"), RuntimeError("bad inference")])
def test_a_failing_engine_fails_mode_a_and_nothing_else(monkeypatch, client, caplog, failure):
    monkeypatch.setattr(local_ocr, "_engine", lambda threads: (_ for _ in ()).throw(failure))
    with caplog.at_level(logging.INFO):
        body = translate(client).json()
    assert (body["status"], body["reason"]) == ("error", "a_failed")
    assert "mode=A error=SourceOcrFailed" in caplog.text
    assert str(failure) not in str(body)  # the message can carry local paths
    assert client.get("/healthz").status_code == 200
    monkeypatch.setattr(local_ocr, "_engine", lambda threads: lambda image_bytes: result())
    assert translate(client).json()["status"] == "no_text"  # the next request tries again


def test_a_damaged_model_file_is_an_error_and_not_a_download(monkeypatch, tmp_path):
    for name, _ in local_ocr.MODELS.values():
        (tmp_path / name).write_bytes(b"not a model")
    monkeypatch.setattr(local_ocr, "models_dir", lambda: tmp_path)
    no_network(monkeypatch)
    local_ocr._engine.cache_clear()
    with pytest.raises(ModeError, match="local OCR engine failed"):
        vision.ocr_words(png_of_size(), 80, 60)
    assert sorted(local_ocr.wrong_models()) == sorted(name for name, _ in local_ocr.MODELS.values())
    assert {p.read_bytes() for p in tmp_path.iterdir()} == {b"not a model"}


def test_the_server_answers_healthz_before_any_model_is_loaded(tmp_path):
    code = (
        "import sys; from fastapi.testclient import TestClient; from app.main import create_app\n"
        "with TestClient(create_app()) as c: assert c.get('/healthz').status_code == 200\n"
        "assert not {'rapidocr', 'onnxruntime'} & set(sys.modules)"
    )
    env = {"PATH": "/usr/bin:/bin", "LAB_DATA_DIR": str(tmp_path), "SERVICE_TOKEN": TOKEN}
    done = subprocess.run([sys.executable, "-c", code], cwd=Path(__file__).parents[1], env=env, capture_output=True, text=True)
    assert done.returncode == 0, done.stderr


# ---------------------------------------------------------------- one picture at a time, inside the time of the request


def test_a_second_picture_is_read_after_the_first(monkeypatch):
    spans = []

    def read(image_bytes):
        started = time.monotonic()
        time.sleep(0.15)
        spans.append((started, time.monotonic()))
        return result()

    monkeypatch.setattr(local_ocr, "_engine", lambda threads: read)
    threads = [threading.Thread(target=vision.ocr_words, args=(b"x", 80, 60)) for _ in range(3)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    spans.sort()
    assert len(spans) == 3 and all(end <= start for (_, end), (start, _) in zip(spans, spans[1:]))


def test_a_request_that_waits_too_long_for_its_turn_ends_with_deadline(engine, client):
    started = time.monotonic()
    with deadline.slot(local_ocr.READ_SLOT):
        body = translate(client, timeout_s="10.4").json()  # 10 s of it are kept for the answer
    assert (body["status"], body["reason"], body["attempts"]) == ("error", "deadline", [])
    assert time.monotonic() - started < 5
    time.sleep(0.1)
    assert engine.calls == 0 and local_ocr.READ_SLOT._value == 1  # nothing is left in the queue


# ---------------------------------------------------------------- the policy of a request that names none


@pytest.mark.parametrize("value", [None, "", "sometimes"])
@pytest.mark.parametrize("usability", [0.95, 0.70, 0.10])
def test_by_default_no_verdict_of_mode_a_starts_the_paid_image_model(monkeypatch, tmp_path, value, usability):
    if value is not None:
        monkeypatch.setenv("V1_DEFAULT_POLICY", value)
    monkeypatch.setenv("SERVICE_TOKEN", TOKEN)
    rig = Rig(monkeypatch, tmp_path, a=[{"judge": judged(usability)}], b=[{}], now=time.monotonic())
    body = translate(TestClient(create_app())).json()
    assert rig.calls_b == [] and body["costs"]["openrouter_usd"] == 0
    assert all(item["mode"] != "B" or item["skipped"] == "policy_a_only" for item in body["attempts"])
    assert body["status"] == ("image" if usability >= 0.6 else "text_only")


def test_the_policy_of_the_request_wins_over_the_default(monkeypatch, tmp_path):
    monkeypatch.setenv("SERVICE_TOKEN", TOKEN)
    rig = Rig(monkeypatch, tmp_path, a=[{"judge": judged(0.1)}], b=[{}], now=time.monotonic())
    body = translate(TestClient(create_app()), policy="a_then_b").json()
    assert len(rig.calls_b) == 1 and body["mode"] == "B"
    assert translate(TestClient(create_app()), policy="sometimes").status_code == 400


def test_the_former_default_comes_back_with_the_setting_small_text_rule_included(monkeypatch, tmp_path):
    monkeypatch.setenv("SERVICE_TOKEN", TOKEN)
    monkeypatch.setenv("V1_DEFAULT_POLICY", "a_then_b")
    rig = Rig(monkeypatch, tmp_path, a=[{"judge": judged(0.1)}], b=[{}, {}], now=time.monotonic())
    assert translate(TestClient(create_app())).json()["reason"] == "b_better"
    rig = Rig(monkeypatch, tmp_path, a=[], b=[{}], now=time.monotonic(), glyph_px=8.0)
    body = translate(TestClient(create_app())).json()
    assert body["reason"] == "small_text" and rig.calls_a == [] and len(rig.calls_b) == 1


# ---------------------------------------------------------------- the real engine


def no_network(monkeypatch):
    import socket

    def refuse(*args, **kwargs):
        pytest.fail("the OCR opened a connection")

    monkeypatch.setattr(socket.socket, "connect", refuse)
    monkeypatch.setattr(socket, "getaddrinfo", refuse)


def test_the_package_carries_the_models_that_were_measured():
    assert local_ocr.wrong_models() == []  # after an upgrade: measure again, then change the checksums


def test_the_sessions_use_the_thread_limit_and_idle_threads_sleep(monkeypatch):
    monkeypatch.setenv("OCR_THREADS", "2")
    engine = local_ocr._engine(get_settings().ocr_threads)
    for load in (engine._load_det_model, engine._load_cls_model, engine._load_rec_model):
        options = load().session.session.get_session_options()
        assert (options.intra_op_num_threads, options.inter_op_num_threads) == (2, 1)
        assert options.get_session_config_entry("session.intra_op.allow_spinning") == "0"


def lines_of(*groups):
    return [(text, face) for texts, face in groups for text in texts]


CASES = {
    "english": (lines_of((pictures.ENGLISH, "TC")), 0.90),
    "japanese": (lines_of((pictures.JAPANESE, "JP")), 0.85),
    "traditional chinese": (lines_of((pictures.CHINESE, "TC")), 0.85),
    "mixed": (lines_of((pictures.ENGLISH[:4], "TC"), (pictures.JAPANESE[:4], "JP"), (pictures.CHINESE[:4], "TC")), 0.85),
}


@needs_cjk_font
@pytest.mark.parametrize("name", CASES)
def test_the_engine_reads_drawn_text_offline_and_logs_none_of_it(monkeypatch, caplog, capfd, name):
    lines, least = CASES[name]
    picture, truth = pictures.page(lines)
    no_network(monkeypatch)
    with caplog.at_level(logging.INFO):
        read = vision.ocr_words(pictures.png(picture), *picture.size)
    score, missed = pictures.match(read.words, truth)
    assert missed == [] and score >= least
    logged = caplog.text + "".join(capfd.readouterr())
    assert not any(word.text in logged for word in read.words)
    messages = [r.getMessage() for r in caplog.records]
    assert len(messages) == 1 and messages[0].startswith("stage=ocr engine=rapidocr ms=")
    assert messages[0].endswith(f"lines={len(read.words)} image={picture.width}x{picture.height}")


@needs_cjk_font
def test_every_vertical_column_gets_a_box():
    picture, truth = pictures.columns(["今日はとても寒いです", "明日の会議は三時から", "駅前のカフェで待つ"])
    read = vision.ocr_words(pictures.png(picture), *picture.size)
    assert pictures.match(read.words, truth)[1] == []


@needs_cjk_font
def test_an_upside_down_picture_is_still_read():
    picture, _ = pictures.page(lines_of((pictures.ENGLISH[:3], "TC"), (pictures.JAPANESE[:3], "JP")))
    read = vision.ocr_words(pictures.png(picture.rotate(180)), *picture.size)
    right = {"".join(w.text.split()) for w in read.words}
    assert len(right & {"".join(t.split()) for t in pictures.ENGLISH[:3] + pictures.JAPANESE[:3]}) >= 5


@needs_cjk_font
def test_the_segmentation_of_mode_c_accepts_the_lines():
    picture, _ = pictures.page(lines_of((pictures.JAPANESE[:4], "JP")))
    read = vision.ocr_words(pictures.png(picture), *picture.size)
    units, _ = segment.segment_units(read, np.array(picture), "zh-TW")
    assert sorted(i for u in units for i in u.word_ids) == [w.id for w in read.words]


@needs_cjk_font
def test_a_picture_goes_through_v1_with_the_real_engine_and_changes_only_at_the_text(monkeypatch, client):
    """The planner and the judge are scripted (no Anthropic call); reading, erasing and drawing are real."""
    picture, truth = pictures.page([("Thanks for dinner", "TC"), ("明日の会議は三時から", "JP"), ("Turn left here", "TC")], pitch=160)
    translations = {"Thanksfordinner": "謝謝晚餐", "明日の会議は三時から": "明天三點開會", "Turnlefthere": "這裡左轉"}
    seen = []

    def plan(image, ocr, lang, feedback=None):
        seen.extend(ocr.words)
        units = [
            ClaudeUnit(word_ids=[w.id], source_text=w.text, translation=translations["".join(w.text.split())]) for w in ocr.words
        ]
        return claude_units.ClaudeCall(
            units=units, input_tokens=1, output_tokens=1, cost_usd=0.0, model="m", served_model="m", stop_reason="end_turn",
            fallback_form="none", elapsed_ms=1,
        )  # fmt: skip

    monkeypatch.setattr(claude_units, "request_units", plan)
    monkeypatch.setattr(judge, "judge_output", lambda *args: judge_record(0.95))
    body = translate(client, pictures.png(picture)).json()
    assert (body["status"], body["tier"], body["mode"], body["source"]["words"]) == ("image", "clean", "A", 3)
    assert body["text"]["translated_text"].splitlines() == list(translations.values())
    assert body["text"]["recognized_text"].count("\n") == 2

    answer = client.get(body["image"]["path"], headers=HEADERS)
    before = np.array(picture).astype(int)
    changed = np.abs(np.array(Image.open(io.BytesIO(answer.content)).convert("RGB")).astype(int) - before).max(axis=2) > 0
    far = np.ones(changed.shape, dtype=bool)
    for word in seen:
        x0, y0, x1, y1 = map(int, pictures.extent(word.polygon))
        assert changed[y0 : y1 + 1, x0 : x1 + 1].any(), word.id
        far[max(0, y0 - 20) : y1 + 21, max(0, x0 - 20) : x1 + 21] = False
    assert far.any() and not changed[far].any()
