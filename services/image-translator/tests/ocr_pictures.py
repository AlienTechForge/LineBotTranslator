"""Pictures of text drawn by the test itself, so that every line and its exact place are known."""

from __future__ import annotations

import statistics

from PIL import Image, ImageDraw

from app.fonts import load_font, resolve_font
from app.imaging import encode_image

ENGLISH = [
    "The quick brown fox jumps over", "Please reply before Friday night", "Meeting moved to 3:30 PM today",
    "Thanks for the wonderful dinner", "Your order has been shipped", "Battery is low, charge it soon",
    "New photos from the beach trip", "Turn left at the second corner", "Limited offer ends tomorrow",
    "Can we talk about the budget?",
]  # fmt: skip
JAPANESE = [
    "今日はとても寒いですね", "明日の会議は三時からです", "写真を送ってくれてありがとう", "駅前のカフェで待っています",
    "新しいゲームを買いました", "週末は家族と旅行に行きます", "このケーキは本当においしい", "電車が遅れているみたい",
    "ラーメンを食べに行きましょう", "チケットは売り切れました",
]  # fmt: skip
CHINESE = [
    "今天的天氣真的非常好", "記得帶雨傘出門喔", "會議改到下午三點半", "謝謝你昨天的幫忙", "這家餐廳的牛肉麵很好吃",
    "週末要不要一起去爬山", "包裹已經送達管理室", "請問附近有捷運站嗎", "晚餐想吃什麼呢", "機票價格又漲價了",
]  # fmt: skip
INK, PAPER = (20, 20, 20), (250, 250, 250)


def font(size: int, face: str = "TC"):
    return load_font(resolve_font(True, face), size)


def page(lines, size: int = 38, width: int = 1000, pitch: int = 80):
    """`lines` of (text, font face) one below the other: (picture, [(text, box of its ink)])."""
    picture = Image.new("RGB", (width, 60 + pitch * len(lines)), PAPER)
    draw, truth = ImageDraw.Draw(picture), []
    for i, (text, face) in enumerate(lines):
        at = (60, 40 + i * pitch)
        draw.text(at, text, font=font(size, face), fill=INK)
        truth.append((text, draw.textbbox(at, text, font=font(size, face))))
    return picture, truth


def columns(texts, size: int = 40):
    """Vertical text, one column per entry, right to left."""
    picture = Image.new("RGB", (120 + 110 * len(texts), 80 + (size + 6) * max(map(len, texts))), PAPER)
    draw, truth = ImageDraw.Draw(picture), []
    for i, text in enumerate(texts):
        boxes = []
        for j, glyph in enumerate(text):
            at = (picture.width - 100 - i * 110, 30 + j * (size + 6))
            draw.text(at, glyph, font=font(size, "JP"), fill=INK)
            boxes.append(draw.textbbox(at, glyph, font=font(size, "JP")))
        x0, y0, x1, y1 = zip(*boxes)
        truth.append((text, (min(x0), min(y0), max(x1), max(y1))))
    return picture, truth


def png(picture: Image.Image) -> bytes:
    return encode_image(picture, "PNG")


def similarity(a: str, b: str) -> float:
    """1 minus the edit distance over the longer length, blanks left out."""
    a, b = "".join(a.split()), "".join(b.split())
    row = list(range(len(b) + 1))
    for i, x in enumerate(a, 1):
        new = [i]
        for j, y in enumerate(b, 1):
            new.append(min(row[j] + 1, new[-1] + 1, row[j - 1] + (x != y)))
        row = new
    return 1 - row[-1] / max(len(a), len(b), 1)


def extent(polygon) -> tuple[float, float, float, float]:
    xs, ys = zip(*polygon)
    return min(xs), min(ys), max(xs), max(ys)


def iou(a, b) -> float:
    w, h = min(a[2], b[2]) - max(a[0], b[0]), min(a[3], b[3]) - max(a[1], b[1])
    shared = max(0.0, w) * max(0.0, h)
    return shared / ((a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - shared)


def match(words, truth):
    """(mean similarity of the lines, the lines whose box was not hit): each line against the word box that covers it best."""
    scores, missed = [], []
    for text, ink in truth:
        best = max(words, key=lambda w: iou(extent(w.polygon), ink), default=None)
        hit = best is not None and iou(extent(best.polygon), ink) >= 0.5
        scores.append(similarity(text, best.text) if hit else 0.0)
        if not hit:
            missed.append(text)
    return statistics.mean(scores), missed
