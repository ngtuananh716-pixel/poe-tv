"""Biến các dòng OCR của tooltip thành thông tin món đồ: loại, thuộc tính, mod."""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from statistics import median

from rapidfuzz import fuzz

from . import ocr
from .data import ARMOUR, JEWELLERY, WEAPON, Data, letters, unique_fits, white_prefix

PROP_PATTERNS = {
    "quality": r"^QUALITY",
    "phys": r"^PHYSICAL ?DAMAGE",
    "ele": r"^ELEMENTAL ?DAMAGE",
    "chaos": r"^CHAOS ?DAMAGE",
    "crit": r"^CRITICAL ?STRIKE ?CHANCE",
    "aps": r"^ATTACKS ?PER ?SECOND",
    "range": r"^WEAPON ?RANGE",
    "armour": r"^ARMOUR",
    "evasion": r"^EVASION ?RATING",
    "es": r"^ENERGY ?SHIELD",
    "ward": r"^WARD",
    "block": r"^CHANCE ?TO ?BLOCK",
    "level": r"^LEVEL",
    "stack": r"^STACK ?SIZE",
    "requires": r"^REQUIRES",
    "ilvl": r"^ITEM ?LEVEL",
}
# PoE2: tên thuộc tính khác PoE1, sát thương nguyên tố ghi riêng từng hệ. Chỉ dùng khi tra PoE2 để không bắt nhầm
# dòng mod PoE1 bắt đầu bằng "Fire Damage…" (cả khối bị coi là thuộc tính thì mất mod).
PROP_PATTERNS_POE2 = {
    **{k: v for k, v in PROP_PATTERNS.items() if k not in ("crit", "block")},
    "crit": r"^CRITICAL ?(STRIKE|HIT) ?CHANCE",
    "block": r"^(CHANCE ?TO ?BLOCK|BLOCK ?CHANCE)",
    "fire": r"^FIRE ?DAMAGE\W*\d+-\d+",
    "cold": r"^COLD ?DAMAGE\W*\d+-\d+",
    "lightning": r"^LIGHTNING ?DAMAGE\W*\d+-\d+",
    "reload": r"^RELOAD ?TIME",
    "spirit": r"^SPIRIT\W*\d",
}


# Chế độ "Advanced Descriptions" (bấm R3 trong game): có thêm dòng mô tả mod và khoảng giá trị "7(6-9)"
META_LINE = re.compile(r"^\W*(PREFIX|SUFFIX|IMPLICIT|UNIQUE|MASTER\s*CRAFTED|CRAFTED|MONSTER|ENCHANT\w*|FRACTURED|"
                       r"CORRUPTED|FOULBORN|EATER|SEARING|SYNTHESI[SZ]ED|VEILED)\b.*\bMODIFIER\b")
RANGE = re.compile(r"\s*\(\s*[+-]?\d+(?:\.\d+)?\s*[-–~]\s*[+-]?\d+(?:\.\d+)?\s*\)(?:\d{1,2}(?=%))?")
# Số đứng trước khoảng giá trị. ML Kit trên điện thoại (01/01/2027: "+136(120-139)" ra 1136) hay đọc dấu "+" thành "1",
# dấu "(" thành "/", "1" hoặc mất hẳn, dấu "-" mất, "%" thành "9%" → lấy khoảng giá trị để soát lại số.
RANGED = re.compile(r"(?<![\d.])(\d+(?:\.\d+)?)(?:\s*[(\[\{/]\s*|\s+)[+-]?(\d+(?:\.\d+)?)(?:\s*[-–~]\s*|\s+)[+-]?(\d+(?:\.\d+)?)"
                    r"\s*[)\]\}](?:\d{1,2}(?=%))?")
GLUED = re.compile(r"(?<![A-Z\d.(\[\{/])(\d+)\s*[-–~]\s*(\d+)\s*[)\]\}](?:\d{1,2}(?=%))?")       # mất "(": "3636-40)", "30126-30)"
RANGE_LEFT = re.compile(r"\d\s*[-–~]\s*\d+(?:\.\d+)?\s*[)\]\}]")
UNSURE = 90          # điểm tối đa của dòng có số lệch hẳn khoảng giá trị: dưới query.MIN_SCORE nên không đưa vào bộ lọc
# Dòng thuộc tính "Nhãn: số" dính vài ký tự rác phía trước (số mờ của stash phía sau) hoặc OCR sai một chữ của nhãn
PROP_LABELS = ("PHYSICAL DAMAGE", "ELEMENTAL DAMAGE", "CHAOS DAMAGE", "FIRE DAMAGE", "COLD DAMAGE", "LIGHTNING DAMAGE",
               "ATTACKS PER SECOND", "ARMOUR", "EVASION RATING", "ENERGY SHIELD")
# Không thấy khoảng giá trị: số có ba, bốn chữ số bắt đầu bằng 1 mà vô lý với dòng "+#" thì số 1 đó là dấu "+"
PLUS_LIMIT = ((re.compile(r"^\+?#% to .*Resistances?$", re.I), 100), (re.compile(r"^\+?# to maximum (Life|Mana|Energy Shield)$", re.I), 1000))


def is_meta(s: str) -> bool:
    return bool(META_LINE.match(s.upper()))


def _without_plus(v: str) -> str | None:
    """Số [v] khi coi chữ số 1 đầu tiên là dấu "+" đọc sai; None nếu không thể."""
    return v[1:] if len(v) > 1 and v[0] == "1" and v[1] in "123456789" else None


def _fit(v: str, lo: str, hi: str) -> str | None:
    """Số [v] nằm trong khoảng [lo]–[hi] thì giữ; không thì thử bỏ số 1 đầu (dấu "+"); không khớp thì None."""
    a, b = sorted((float(lo), float(hi)))
    for x in (v, _without_plus(v)):
        if x and a <= float(x) <= b:
            return x
    return None


def _split_glued(run: str, hi: str) -> str | None:
    """Số và đầu dưới của khoảng dính liền vì mất dấu "(" (hoặc "(" thành "1"): số ở chỗ tách duy nhất hợp lý."""
    if float(run) <= float(hi):
        return None                     # "41-45)": chỉ là khoảng, không có số nào dính phía trước
    fits = set()
    for i in range(1, len(run)):
        for lo in (run[i:], run[i + 1:] if run[i] == "1" else ""):
            if lo and not (lo[0] == "0" and len(lo) > 1) and float(lo) <= float(hi):
                fits.add(_fit(run[:i], lo, hi))
    fits.discard(None)
    return fits.pop() if len(fits) == 1 else None


def check_range(s: str) -> tuple[str, bool]:
    """Soát số bằng khoảng giá trị rồi bỏ khoảng: "1136(120-139)" → "136". Trả (dòng chữ, số có tin được không).
    Lệch khoảng ít thì vẫn tin (đồ tăng chỉ số theo quality); lệch hẳn, hoặc số đọc hỏng thành chữ thì không."""
    sure = True

    def ranged(m):
        nonlocal sure
        v, lo, hi = m.group(1, 2, 3)
        x = _fit(v, lo, hi)
        if x is None:
            a, b = sorted((float(lo), float(hi)))
            sure = sure and a / 2 <= float(v) <= b * 1.5 + 1
        return x or v

    s = GLUED.sub(lambda m: _split_glued(*m.group(1, 2)) or m.group(0), RANGED.sub(ranged, s))
    return RANGE.sub("", s), sure and not RANGE_LEFT.search(s)        # còn sót khoảng: số phía trước đọc hỏng


def prop_line(s: str) -> str | None:
    """Dòng thuộc tính đọc chưa chuẩn ("0 ENERGY SHIELD: 198", "AENERCY SHIELD: 198") → "ENERGY SHIELD: 198"; None nếu
    không phải. Bắt buộc có dấu ":" và số, để không nhận nhầm dòng mod."""
    label, colon, rest = s.partition(":")
    k = letters(label)
    if not colon or not re.search(r"\d", rest):
        return None
    best = max(PROP_LABELS, key=lambda p: fuzz.ratio(k, letters(p)))
    return f"{best}:{rest}" if fuzz.ratio(k, letters(best)) >= 85 and abs(len(k) - len(letters(best))) <= 3 else None


def read_numbers(s: str) -> tuple[str, bool]:
    """Sửa lỗi OCR hay gặp: chữ O/I lẫn vào con số, số 1/0 lẫn vào chữ. Soát số bằng khoảng giá trị "(6-9)" rồi bỏ
    khoảng đó và đuôi "— Unscalable Value" của chế độ Advanced Descriptions. Trả (dòng chữ, số có tin được không)."""
    s = s.upper()
    s = re.sub(r"\s*[—–-]+\s*UNSCALABLE\s*VALUE", "", s)
    s = re.sub(r"(?<=[\d.])O", "0", s)
    s = re.sub(r"(?<![A-Z])O(?=\d)", "0", s)
    s = re.sub(r"(?<![A-Z])[IL|](?=\d)", "1", s)
    s = re.sub(r"(?<=\d)[IL|](?=[\d%])", "1", s)
    s = re.sub(r"(?<=[A-Z])1(?=[A-Z])", "I", s)
    s = re.sub(r"(?<=[A-Z])0(?=[A-Z])", "O", s)
    s = re.sub(r"\bT0\b", "TO", s)
    return check_range(s)


def clean_numbers(s: str) -> str:
    return read_numbers(s)[0]


def numbers(s: str) -> list[float]:
    return [float(x) for x in re.findall(r"\d+(?:\.\d+)?", s)]


def mod_values(sm, txt: str) -> list[float]:
    """Các số của dòng mod [txt] theo mẫu đã khớp [sm]."""
    vals = numbers(txt)
    if sm.n_values and len(vals) > sm.n_values:
        vals = vals[-sm.n_values:]       # bỏ số rác dính phía trước
    if sm.fixed_value is not None and not vals:
        vals = [sm.fixed_value]
    limit = next((n for pat, n in PLUS_LIMIT if pat.match(sm.ref)), None)
    if limit and "+" not in txt and len(vals) == 1 and vals[0] >= limit and vals[0] == int(vals[0]):
        fixed = _without_plus(str(int(vals[0])))
        if fixed:
            vals = [float(fixed)]
    if sm.negate:
        vals = [-v for v in vals]
    return vals


@dataclass
class Mod:
    text: str
    ref: str
    kind: str            # implicit / explicit / enchant
    values: list
    trade_ids: dict
    score: float
    better: int = 1

    @property
    def value(self):
        """Giá trị đại diện: trung bình nếu là khoảng 'Adds # to #'."""
        if not self.values:
            return None
        return sum(self.values) / len(self.values)


@dataclass
class Item:
    rarity: str = "?"           # Unique / Rare / Magic / Normal / Gem / Other
    name: str = ""
    base: str = ""
    category: str | None = None
    props: dict = field(default_factory=dict)
    mods: list = field(default_factory=list)
    unmatched: list = field(default_factory=list)
    corrupted: bool = False
    foulborn: bool = False      # unique "Foulborn …": có một dòng mod đột biến (từ 3.26)
    mutated: list = field(default_factory=list)   # dòng đột biến nhận ra qua màu hồng: [(StatMatch, values, text)]
    white: bool = False         # đồ trắng PoE2: giá nằm ở base, số lỗ rune, quality
    exceptional: bool = False   # đồ trắng PoE2 tên có chữ "Exceptional"
    sockets: int | None = None  # đồ trắng PoE2: số lỗ rune (sockets.of đếm trên hình), None = không biết

    @property
    def title(self):
        """Tên ngắn để hiện: unique thì tên riêng, đồ khác thì loại đồ."""
        if self.rarity == "Unique" and self.name:
            return ("Foulborn " if self.foulborn else "") + self.name
        return (self.base or self.name or "?") + (" (trắng)" if self.white else "")

    # ----- chỉ số tính sẵn cho vũ khí -----
    def _avg(self, key):
        v = self.props.get(key)
        if not v:
            return 0.0
        pairs = list(zip(v[0::2], v[1::2]))
        return sum((a + b) / 2 for a, b in pairs)

    @property
    def pdps(self):
        aps = (self.props.get("aps") or [0])[0]
        return self._avg("phys") * aps

    @property
    def edps(self):
        aps = (self.props.get("aps") or [0])[0]
        return self._avg("ele") * aps

    def total(self, ref_list):
        return sum(m.value or 0 for m in self.mods if m.ref in ref_list)


def _rows(lines: list[ocr.Line]):
    """Gộp các ô chữ cùng hàng (OCR có thể cắt một dòng thành nhiều ô)."""
    rows = []
    for l in sorted(lines, key=lambda l: l.cy):
        if rows and abs(rows[-1][0].cy - l.cy) < 0.45 * max(l.h, rows[-1][0].h):
            rows[-1].append(l)
        else:
            rows.append([l])
    return rows


def _sections(rows):
    """Chia tooltip thành các khối theo khoảng trống giữa các hàng (vạch ngăn cách)."""
    if len(rows) < 2:
        return [rows]
    tops = [min(l.y0 for l in r) for r in rows]
    gaps = [b - a for a, b in zip(tops, tops[1:])]
    base_gap = median(sorted(gaps)[: max(1, len(gaps) // 2 + 1)])
    secs, cur = [], [rows[0]]
    for r, g in zip(rows[1:], gaps):
        if g > 1.2 * base_gap:
            secs.append(cur)
            cur = []
        cur.append(r)
    secs.append(cur)
    return secs


def parse(header: list[str], lines: list[ocr.Line], data: Data) -> Item:
    it = Item()
    rows = _rows(lines)
    # bỏ các hàng tiêu đề (tên, base) ở đầu
    hdr_keys = [letters(h) for h in header]
    dropped = 0
    while rows and dropped < len(header) and any(
            fuzz.ratio(letters(l.text), hk) >= 80 for l in rows[0] for hk in hdr_keys):
        rows.pop(0)
        dropped += 1

    # ---- xác định loại món ----
    if len(header) == 2:
        it.name, base_txt = header[0].title(), header[1]
        b = data.find_base(base_txt)
        it.base = b["name"] if b else base_txt.title()
        it.category = b["category"] if b else None
        uname = header[0]
        m = re.match(r"^\s*foulborn\s+(.+)$", uname, re.I)       # giống FOULBORN_NAME của Awakened PoE Trade
        if m:
            uname = m.group(1)
        u = data.find_unique(uname)
        it.foulborn = bool(m and u)
        it.rarity = "Unique" if u and unique_fits(data, u, it.base) else "Rare"
        if it.rarity == "Unique":
            it.name = u["name"]
    else:
        h = header[0]
        g = data.find_gem(h)
        b = data.find_base(h)
        o = data.find_other(h)
        if g:
            it.rarity, it.name, it.base = "Gem", g, g
        elif b:
            it.rarity, it.base, it.category = "Normal", b["name"], b["category"]
            it.white = getattr(data, "game", "poe1") == "poe2"
            it.exceptional = it.white and letters(h) not in data.bases and white_prefix(letters(h)) == "exceptional"
        elif o:
            it.rarity, it.name, it.base = "Other", o[0], o[0]
        else:
            b = data.find_base_in(h)
            it.rarity, it.name = "Magic", h.title()
            if b:
                it.base, it.category = b["name"], b["category"]

    # ---- đọc thuộc tính và mod theo từng khối ----
    secs = _sections(rows)
    patterns = PROP_PATTERNS_POE2 if getattr(data, "game", "poe1") == "poe2" else PROP_PATTERNS
    mod_secs = []
    after_req = False
    for sec in secs:
        texts = [clean_numbers(" ".join(l.text for l in sorted(r, key=lambda l: l.x0))) for r in sec]
        is_prop = False
        for r, t in zip(sec, texts):
            tt = t.replace(" ", "")
            if not any(re.match(pat.replace(" ?", ""), tt) for pat in patterns.values()):
                fixed = next(filter(None, map(prop_line, [t] + [clean_numbers(l.text) for l in r])), None)
                if fixed:
                    t, tt = fixed, fixed.replace(" ", "")
            for key, pat in patterns.items():
                if re.match(pat.replace(" ?", ""), tt):
                    if key in ("phys", "ele", "chaos", "fire", "cold", "lightning"):
                        # chỉ lấy các cặp "a-b", bỏ số rác dính vào hàng
                        pairs = [float(x) for pair in re.findall(r"(\d+)\s*-\s*(\d+)", t) for x in pair]
                        if key in ("fire", "cold", "lightning"):      # PoE2: gộp các hệ vào sát thương nguyên tố
                            it.props.setdefault("ele", []).extend(pairs)
                        else:
                            it.props[key] = pairs
                    else:
                        it.props[key] = numbers(t)
                    is_prop = True
                    if key == "requires":
                        after_req = True
                    break
            if "CORRUPTED" in tt:
                it.corrupted = True
        if is_prop:
            continue
        matched = []
        for r in sec:
            # mỗi hàng có thể gồm nhiều ô; thử cả hàng trước, rồi từng ô
            cands = [" ".join(l.text for l in sorted(r, key=lambda l: l.x0))] + ([l.text for l in r] if len(r) > 1 else [])
            if is_meta(cands[0]):
                continue            # dòng mô tả mod của chế độ Advanced Descriptions, không phải mod
            best = None
            for c in cands:
                c, sure = read_numbers(c)
                sm, score = data.match_mod(c, it.category)
                if not sure:
                    score = min(score, UNSURE)
                if sm and (best is None or score > best[1]):
                    best = (sm, score, c)
            if best:
                matched.append(best)
            else:
                it.unmatched.append(cands[0])
        if matched:
            mod_secs.append(matched)

    # khối mod đầu tiên sau yêu cầu cấp độ là implicit nếu còn khối mod khác phía sau
    for i, sec in enumerate(mod_secs):
        # đồ trắng không có mod nào ngoài dòng có sẵn của base
        kind0 = "implicit" if it.white or (len(mod_secs) > 1 and i == 0 and it.rarity != "Gem") else "explicit"
        for sm, score, txt in sec:
            ids = sm.trade_ids or {}
            # dòng trong khối đầu mà trade chỉ có mã enchant (không có mã implicit): enchant, ví dụ 3 dòng đầu của
            # cluster jewel (số passive, loại passive nhỏ, số ô jewel)
            kind = "enchant" if kind0 == "implicit" and ids.get("enchant") and not ids.get("implicit") else kind0
            it.mods.append(Mod(text=txt, ref=sm.ref, kind=kind, values=mod_values(sm, txt),
                               trade_ids=sm.trade_ids, score=score, better=sm.better))
    return it


def is_weapon(it: Item):
    return it.category in WEAPON


def is_armour(it: Item):
    return it.category in ARMOUR


def is_jewellery(it: Item):
    return it.category in JEWELLERY


def unread(it: Item) -> bool:
    """Đồ rare/magic mà chưa thấy dòng mod nào: khung hình chỉ đọc được phần đầu tooltip, tra lúc này ra giá của cả loại đồ."""
    return (it.rarity in ("Rare", "Magic") and not it.mods
            and (is_weapon(it) or is_armour(it) or is_jewellery(it) or it.category in ("Quiver", "Jewel", "Abyss Jewel")))


def add_mutated(it: Item, rows_text: list[str], data: Data, min_score: float = 90):
    """Gắn các dòng đột biến (chữ hồng của đồ Foulborn) vào món đồ để lọc trade theo đúng dòng đó."""
    for raw in rows_text:
        txt = clean_numbers(raw)
        sm, score = data.match_mod(txt, it.category)
        if not sm or score < min_score:
            continue
        it.mutated.append((sm, mod_values(sm, txt), txt))
