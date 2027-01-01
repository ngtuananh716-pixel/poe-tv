"""Đếm lỗ rune trống của món đang chọn (PoE2). Tooltip không ghi số lỗ; game chỉ vẽ lỗ đè lên hình món trong ô đồ: mỗi lỗ
là một vòng kim loại sáng quanh lòng tối (ảnh TV 01/01/2027: nỏ 3 lỗ; ảnh 24/12/2026: gậy 2 lỗ).

Cách nhận: món w×h ô chiếm một khung viền vàng nhạt, sáng, cao h ô; cụm lỗ luôn nằm giữa khung theo bố cục cố định
(LAYOUT). Phải thấy đủ hai cạnh đứng của khung VÀ mọi lỗ của một bố cục thì mới tính, nên đồ đang mặc, nút bấm, hoa văn
tròn quanh đó không bị đếm nhầm. Chỉ dùng độ sáng, tính bằng số nguyên trên ảnh thu nhỏ để bản Kotlin ra y hệt.
Bản Kotlin: poetv/Sockets.kt (sửa ở đây thì sửa cả bên đó)."""
from __future__ import annotations

import math

import numpy as np

CELL = 0.0487           # cạnh một ô đồ / chiều cao màn hình (52,6 điểm ở 1080p; túi đồ và kho bằng nhau)
SMALL = 26              # thu nhỏ để một ô còn bấy nhiêu điểm ảnh
SIZES = (26.0, 25.25, 26.75, 24.5, 27.5)     # cửa sổ Remote Play có thể dư viền, nên thử ô lệch vài %
# tâm các lỗ so với tâm món, tính bằng ô; khóa: (món rộng 1 ô?, số lỗ)
LAYOUT = {
    (False, 1): ((0, 0),), (False, 2): ((-.5, 0), (.5, 0)), (False, 3): ((-.5, -.5), (.5, -.5), (.5, .5)),
    (False, 4): ((-.5, -.5), (.5, -.5), (.5, .5), (-.5, .5)),
    (True, 1): ((0, 0),), (True, 2): ((0, -.5), (0, .5)), (True, 3): ((0, -1), (0, 0), (0, 1)),
}
# loại đồ → (rộng, cao) tính bằng ô (Wand có 2 cỡ); loại không có ở đây thì không gắn rune được
GRID = {
    "Crossbow": ((2, 4),), "Bow": ((2, 4),), "Warstaff": ((2, 4),), "Staff": ((1, 4),), "Spear": ((1, 4),),
    "Two Hand Sword": ((2, 4),), "Two Hand Axe": ((2, 4),), "Two Hand Mace": ((2, 4),), "Talisman": ((2, 2),),
    "One Hand Sword": ((2, 3),), "One Hand Axe": ((2, 3),), "One Hand Mace": ((2, 3),), "Flail": ((2, 3),),
    "Dagger": ((1, 3),), "Wand": ((1, 3), (2, 3)), "Sceptre": ((2, 3),), "Body Armour": ((2, 3),), "Helmet": ((2, 2),),
    "Gloves": ((2, 2),), "Boots": ((2, 2),), "Shield": ((2, 4),), "Targe": ((2, 3),), "CrestShield": ((2, 3),),
    "Buckler": ((2, 2),), "Focus": ((2, 3),),
}
# đồ trắng thường có tối đa 2 lỗ ở các loại này, 1 lỗ ở loại khác; "Exceptional" được thêm 1
TWO = {"Crossbow", "Bow", "Warstaff", "Staff", "Two Hand Sword", "Two Hand Axe", "Two Hand Mace", "Talisman", "Body Armour"}
NORMAL_QUALITY = 20     # "Exceptional" mà quality không quá mức này thì chắc chắn là dư lỗ
EDGE = 150              # viền khung sáng hơn mức này
EDGE_PART = 0.8         # mỗi cạnh đứng phải sáng liền ít nhất bấy nhiêu phần
DARK = 70               # lòng lỗ tối hơn mức này
RING = 30               # vòng kim loại sáng hơn lòng lỗ ít nhất bấy nhiêu
RING_R = (0.31, 0.345, 0.38, 0.415)          # bán kính vòng kim loại, tính bằng ô
SIDES = 16
LOOSE = 3               # bỏ qua bấy nhiêu hướng mờ nhất trong 16 hướng (hình món che)
NEAR = 3                # tâm lỗ được lệch bấy nhiêu điểm ảnh nhỏ


def _r(v: float) -> int:
    return math.floor(v + 0.5)


def shrink(gray: np.ndarray, x0: int, y0: int, x1: int, y1: int, f: float) -> np.ndarray:
    """Vùng [x0, x1) × [y0, y1) của ảnh xám, thu nhỏ f lần bằng trung bình từng ô (số nguyên)."""
    w, h = int((x1 - x0) / f), int((y1 - y0) / f)
    c = np.zeros((y1 - y0 + 1, x1 - x0 + 1), np.int64)
    c[1:, 1:] = gray[y0:y1, x0:x1].astype(np.int64).cumsum(0).cumsum(1)
    xa, ya = (np.arange(w) * f).astype(int), (np.arange(h) * f).astype(int)
    xb, yb = np.maximum(xa + 1, ((np.arange(w) + 1) * f).astype(int)), np.maximum(ya + 1, ((np.arange(h) + 1) * f).astype(int))
    s = c[yb][:, xb] - c[ya][:, xb] - c[yb][:, xa] + c[ya][:, xa]
    return (s // ((yb - ya)[:, None] * (xb - xa)[None, :])).astype(np.int32)


def _ring_map(s: np.ndarray, c: float) -> np.ndarray:
    """Mỗi điểm: độ rõ của một lỗ có tâm ở đó (vòng sáng trừ lòng tối), 0 nếu không phải lỗ."""
    h, w = s.shape
    m = _r(RING_R[-1] * c) + 1
    out = np.zeros_like(s)
    if h <= 2 * m or w <= 2 * m:
        return out

    def at(r, k):
        a = 2 * math.pi * k / SIDES
        dx, dy = _r(r * c * math.cos(a)), _r(r * c * math.sin(a))
        return s[m + dy:h - m + dy, m + dx:w - m + dx]
    inner = at(0, 0)
    for r in (0.1, 0.2):
        for k in range(0, SIDES, 2):
            inner = np.maximum(inner, at(r, k))
    ring = np.sort(np.stack([np.max(np.stack([at(r, k) for r in RING_R]), 0) for k in range(SIDES)]), 0)[LOOSE]
    d = ring - inner
    out[m:h - m, m:w - m] = np.where((inner < DARK) & (d >= RING), d, 0)
    return out


def _spread(a: np.ndarray, n: int) -> np.ndarray:
    """Giá trị lớn nhất trong ô vuông ±n quanh mỗi điểm."""
    p = np.pad(a, n)
    h, w = a.shape
    a = np.max(np.stack([p[n + d:n + d + h, :] for d in range(-n, n + 1)]), 0)
    return np.max(np.stack([a[:, n + d:n + d + w] for d in range(-n, n + 1)]), 0)


def count(gray: np.ndarray, box, w: int, h: int) -> int | None:
    """Số lỗ trống của món w×h ô đang chọn, tìm quanh tooltip [box]; None = không thấy."""
    H, W = gray.shape[:2]
    f = H * CELL / SMALL
    if f < 0.5 or not w or not h or w > 2:
        return None
    px, py = int((w + 1) * H * CELL), int((h + 1) * H * CELL)
    x0, y0, x1, y1 = max(0, box[0] - px), max(0, box[1] - py), min(W, box[2] + px), min(H, box[3] + py)
    s = shrink(gray, x0, y0, x1, y1, f)
    sh, sw = s.shape
    lit = (s >= EDGE).astype(np.int32)
    lit[:, 1:-1] = np.maximum(np.maximum(lit[:, :-2], lit[:, 2:]), lit[:, 1:-1])        # cạnh khung lệch 1 điểm vẫn tính
    cum = np.zeros((sh + 1, sw), np.int32)
    cum[1:] = lit.cumsum(0)
    for c in SIZES:
        rings = None
        fw, fh = _r(w * c), _r(h * c)
        if fw >= sw or fh > sh:
            continue
        edge = cum[fh:] - cum[:-fh]                         # edge[y, x]: số điểm sáng trên đoạn đứng y … y+fh tại cột x
        need = math.ceil(EDGE_PART * fh)
        ys, xs = np.nonzero((edge[:, :-fw] >= need) & (edge[:, fw:] >= need))
        if not len(ys):
            continue
        rings = _spread(_ring_map(s, c), NEAR)
        for n in (4, 3, 2, 1):
            lay = LAYOUT.get((w == 1, n))
            if lay is None:
                continue
            ok = np.ones(len(ys), bool)
            for dx, dy in lay:
                cy, cx = ys + _r(fh / 2 + dy * c), xs + _r(fw / 2 + dx * c)
                good = (cy < sh) & (cx < sw)
                v = np.zeros(len(ys), np.int32)
                v[good] = rings[cy[good], cx[good]]
                ok &= v > 0
            if ok.any():
                return n
    return None


def of(it, gray: np.ndarray, box) -> int | None:
    """Số lỗ rune của đồ trắng [it]: đếm trên hình; không thấy thì suy từ chữ "Exceptional"; None = không biết."""
    if not it.white or it.category not in GRID:
        return None
    n = next((n for w, h in GRID[it.category] if (n := count(gray, box, w, h))), None)
    if it.exceptional and (it.props.get("quality") or [0])[0] <= NORMAL_QUALITY:
        n = max(n or 0, 3 if it.category in TWO else 2)
    return n
