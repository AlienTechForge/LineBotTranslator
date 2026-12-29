"""Translate one sample picture with the settings of this environment: `python -m app.smoke`.

The deployment runs it inside the new container. It goes through the local OCR, the planner, the drawing and the judge,
so a model provider that refuses the key or the model is seen there and not first by a user. LINE is not involved, and
the budget file and the records of the running service are not touched.
"""

from __future__ import annotations

import logging
import os
import tempfile
import time
from pathlib import Path

from . import deadline, local_ocr, policy
from .imaging import load_image

LINES = ["明日の会議は三時からです", "Please reply before Friday night"]
TIME_LIMIT_S = 180.0


def run() -> policy.Outcome:
    image = load_image(local_ocr.sample_picture(LINES))
    stop_at = time.monotonic() + TIME_LIMIT_S
    with tempfile.TemporaryDirectory() as folder, deadline.until(stop_at):
        os.environ["LAB_DATA_DIR"] = folder
        return policy.run(image, "zh-TW", "a_only", "smoke", stop_at, work_dir=Path(folder) / "work")


def main() -> None:
    """The output goes to a public build log: states and numbers, the translation of the sample, no settings."""
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    out = run()
    if out.status != "image":
        raise SystemExit(f"the sample picture was not translated: {out.status}, {out.reason}")
    print(f"the sample picture was translated: {out.reason}, {out.costs['total_usd']} USD, {out.timings_ms['total']} ms")
    print(out.text["translated_text"])


if __name__ == "__main__":
    main()
