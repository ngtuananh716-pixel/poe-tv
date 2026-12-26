"""Bảng "Runeshape Combinations" (PoE2 1.0, bàn rune Kalguur): mỗi dòng "1x <phần thưởng>" → giá từng dòng.

Bảng không phải tooltip: tên món căn phải, có số lượng "1x" phía trước, phía trên là hàng ký hiệu rune và một dải trống.
Tooltip gem Kalguur cũng có nhãn "Runeshape Combinations" nhưng tên món căn giữa, số lượng ghi phía sau ("x3") → không
nhận. Bản Kotlin: poetv/Board.kt (sửa ở đây thì sửa cả bên đó)."""
from __future__ import annotations

import re
from dataclasses import dataclass
from statistics import median

from rapidfuzz import fuzz

from .data import letters

LABEL = "runeshapecombinations"
LABEL_MIN = 80          # điểm khớp nhãn (chữ viết tay, OCR hay sai 1–2 chữ)
# số lượng đứng trước tên: "1x", OCR hay ra "ix", "lx", "x"
COUNT = re.compile(r"^\s*([0-9il|!o]{0,3})\s*[x×]\s*(?=\S)", re.I)
_DIGIT = str.maketrans({"l": "1", "i": "1", "|": "1", "!": "1", "o": "0"})
ALIGN = 0.015           # mép phải các dòng lệch nhau tối đa bấy nhiêu bề ngang màn hình
# ô giá một dòng chữ vừa khít dải trống (đo trên app TV 0.9.150: app TV tự nới thêm 0,004 mỗi phía)
BOX_H, BOX_CHAR = 0.026, 0.0058
MIN_NO_LABEL = 3        # không đọc được nhãn: cần ít nhất bấy nhiêu dòng "1x <tên đồ theo lô>" thẳng mép phải


@dataclass
class Row:
    line: object            # dòng OCR (tọa độ trên khung hình gốc)
    count: int
    name: str               # tên đã bỏ số lượng
    entry: object = None    # giá (ninja.Entry), None = poe.ninja không có


def mixed_case(name: str) -> bool:
    """Tên trong bảng viết hoa đầu từ. Tooltip và lịch sử bán của NPC ("FOR: 1X CHAOS ORB") viết hoa hết → không phải bảng."""
    return sum(c.islower() for c in name) > sum(c.isupper() for c in name)


def count_of(text: str) -> tuple[int, str] | None:
    """"1x Rune of the Hunt" → (1, "Rune of the Hunt"); không có số lượng phía trước → None."""
    m = COUNT.match(text)
    if not m or not mixed_case(text[m.end():]):
        return None
    d = m.group(1).lower().translate(_DIGIT)
    return max(1, int(d) if d else 1), text[m.end():]


def label(lines):
    """Dòng nhãn "Runeshape Combinations" (tiêu đề bảng), None nếu không thấy."""
    best = None
    for l in lines:
        s = fuzz.ratio(letters(l.text), LABEL)
        if s >= LABEL_MIN and (best is None or s > best[0]):
            best = (s, l)
    return best[1] if best else None


def maybe(lines) -> bool:
    """Có thể đang mở bảng không (chưa cần bảng giá): có dòng "1x …" kèm nhãn, hoặc đủ nhiều dòng "1x …"."""
    n = sum(1 for l in lines if count_of(l.text))
    return n >= MIN_NO_LABEL or (n >= 1 and label(lines) is not None)


def find(lines, W: int, table) -> list[Row]:
    """Các dòng phần thưởng của bảng, từ trên xuống; rỗng = không phải bảng. [table]: ninja.Table."""
    lb = label(lines)
    counted, plain = [], []
    for l in lines:
        if lb is not None and (l.y0 <= lb.y0 or l.x1 <= lb.x1):
            continue
        c = count_of(l.text)
        n, name = c if c else (1, l.text)
        if not mixed_case(name) or table.resolve(name) is None:
            continue
        (counted if c else plain).append(Row(l, n, name, table.find(name)))
    if len(counted) < (1 if lb is not None else MIN_NO_LABEL):
        return []
    right = median(r.line.x1 for r in counted)
    near = lambda r: abs(r.line.x1 - right) <= ALIGN * W
    counted = [r for r in counted if near(r)]
    if len(counted) < (1 if lb is not None else MIN_NO_LABEL):
        return []
    # dòng thẳng mép phải với bảng mà OCR mất chữ "1x" vẫn là một dòng phần thưởng
    return sorted(counted + [r for r in plain if near(r)], key=lambda r: r.line.y0)


def texts(rows: list[Row], table) -> list[str | None]:
    """Chữ ô giá từng dòng (None = không có giá, không vẽ): giá × số lượng, ★ dòng đắt nhất khi có từ 2 dòng có giá,
    "?" khi món ít giao dịch (giá dễ sai)."""
    val = [r.entry.div * r.count if r.entry else None for r in rows]
    have = [v for v in val if v is not None]
    top = val.index(max(have)) if len(have) >= 2 else -1
    return [None if v is None else ("★ " if i == top else "") + table.money(v) + (" ?" if rows[i].entry.low else "")
            for i, v in enumerate(val)]


def place(rows: list[Row], out: list[str | None], W: int, H: int) -> list[list[float] | None]:
    """Ô giá mỗi dòng nằm ở dải trống ngay trên tên món, thẳng mép phải với tên. Trả [trái, trên, phải, dưới] 0–1."""
    h = median(r.line.h for r in rows) / H
    boxes = []
    for r, t in zip(rows, out):
        if t is None:
            boxes.append(None)
            continue
        w = len(t) * BOX_CHAR + 0.004
        right = r.line.x1 / W
        cy = r.line.y0 / H - 1.15 * h
        boxes.append([round(max(0.0, right - w), 4), round(max(0.0, cy - BOX_H / 2), 4), round(right, 4),
                      round(cy + BOX_H / 2, 4)])
    return boxes


def area(rows: list[Row], lines, W: int, H: int) -> tuple[int, int, int, int]:
    """Vùng bảng để đọc lại khi đang hiện giá: từ nhãn (hoặc dòng đầu) xuống gần đáy màn hình, vì bảng có thể cuộn."""
    lb = label(lines)
    x0 = min([r.line.x0 for r in rows] + ([lb.x0] if lb is not None else []))
    x1 = max(r.line.x1 for r in rows)
    h = median(r.line.h for r in rows)
    y0 = lb.y0 if lb is not None else rows[0].line.y0 - 3 * h
    return max(0, int(x0 - 0.06 * W)), max(0, int(y0 - h)), min(W, int(x1 + 0.02 * W)), int(0.95 * H)


def same(a: list[Row], b: list[Row], H: int) -> bool:
    """Hai lần đọc có phải cùng một bảng không (tên, số lượng, vị trí từng dòng; OCR lệch vài điểm ảnh thì vẫn là một)."""
    return len(a) == len(b) and all(letters(p.name) == letters(q.name) and p.count == q.count
                                    and abs(p.line.y0 - q.line.y0) < 0.008 * H for p, q in zip(a, b))
