"""Giá đồ bán theo lô PoE2 (currency, rune, xương Abyss, omen, essence, soul core, lineage gem…) lấy từ poe.ninja.

Trang trade không tra được từng món loại này; poe.ninja tính giá theo giao dịch đã khớp trên sàn trao đổi trong game và
trả cả nhóm trong một lần gọi: 14 nhóm ≈ 680 món. Tải một lượt, nhớ 30 phút; lỗi mạng thì giữ bảng cũ, thử lại sau 2 phút.
Trang trade hết lượt tra thì unique cũng lấy tạm giá ở đây (UniqueTable, chỉ tải khi cần).
Bản Kotlin: poetv/Ninja.kt (sửa ở đây thì sửa cả bên đó)."""
from __future__ import annotations

import re
import threading
import time
from dataclasses import dataclass

import requests
from rapidfuzz import fuzz, process

from .data import letters
from .trade import USER_AGENT

URL = "https://poe.ninja/poe2/api/economy/exchange/current/overview"
TYPES = ("Currency", "Fragments", "Abyss", "UncutGems", "LineageSupportGems", "Essences", "SoulCores", "Idols", "Runes",
         "Ritual", "Expedition", "Delirium", "Breach", "Verisium")
UNIQUE_URL = "https://poe.ninja/poe2/api/economy/stash/current/item/overview"
UNIQUE_TYPES = ("UniqueWeapons", "UniqueArmours", "UniqueAccessories", "UniqueFlasks", "UniqueCharms", "UniqueJewels")
TTL = 1800              # giây: nhớ bảng giá 30 phút
RETRY = 120             # tải lỗi (hoặc thiếu nhóm): bấy nhiêu giây sau mới thử lại
TIMEOUT = 15
CUTOFF = 88             # điểm khớp tên khi OCR sai vài chữ
DIV_FROM = 0.1          # từ 0,1 Divine trở lên ghi bằng div, dưới mức đó ghi bằng ex
EX_TO = 10              # dưới 10 Divine thì ghi thêm giá quy ra ex
LOW_DIV, LOW_UNITS = 10, 20     # khớp dưới 10 div VÀ dưới 20 món: "ít giao dịch", giá dễ sai
FEW_LISTED = 10         # unique có dưới bấy nhiêu món đang bán: giá dễ sai
MAX_LISTED = 10000      # poe.ninja chỉ đếm tới đây

# đuôi "(Level 18)" của uncut gem, Thaumaturgic Flux; OCR hay đọc l/1/i lẫn nhau, mất dấu cách và dấu ngoặc
LEVEL = re.compile(r"[(\[{]?\s*[l1i|]eve[l1i|]\s*:?\s*([0-9lio|]{1,2})\s*[)\]}]?\s*$", re.I)
_DIGIT = str.maketrans({"l": "1", "i": "1", "|": "1", "o": "0"})


def fmt_each(v: float) -> str:
    """Số ngắn gọn: ≥ 10 không lẻ, ≥ 1 một số lẻ, còn lại 2 số lẻ."""
    if v >= 10:
        return f"{v:.0f}"
    if v >= 1:
        return f"{v:.1f}".rstrip("0").rstrip(".")
    return f"{v:.2f}".rstrip("0").rstrip(".")


def money(div: float, ex: float) -> str:
    """Giá ngắn gọn: "2.4 div" / "4.6 ex" / "<0.01 ex"; [ex]: 1 Divine = bấy nhiêu Exalted."""
    if div >= DIV_FROM or not ex:
        return f"{fmt_each(div)} div"
    v = div * ex
    return f"{fmt_each(v)} ex" if v >= 0.01 else "<0.01 ex"


def about(price: str) -> str:
    return price if price[0] == "<" else "≈ " + price


def rate(o: dict, currency: str = "exalted") -> float:
    """1 Divine = bấy nhiêu Exalted hoặc Chaos (0 = không ghi) trong một phản hồi của poe.ninja."""
    core = o.get("core") or {}
    if core.get("primary") != "divine":
        raise ValueError("poe.ninja đổi đơn vị giá")
    return float((core.get("rates") or {}).get(currency) or 0)


def split(text: str) -> tuple[str, int | None]:
    """Tên món → (chữ cái thường của tên, cấp độ nếu có): "Thaumaturgic Flux (Level 18)" → ("thaumaturgicflux", 18)."""
    m = LEVEL.search(text)
    if not m:
        return letters(text), None
    d = m.group(1).lower().translate(_DIGIT)
    return letters(text[:m.start()]), int(d)


@dataclass
class Entry:
    name: str
    div: float          # giá 1 món tính bằng Divine
    volume: float       # tổng giá trị đã khớp, tính bằng Divine

    @property
    def low(self) -> bool:
        return self.volume < LOW_DIV and self.volume < LOW_UNITS * self.div


class Table:
    """Bảng giá một lần tải. known: mọi tên đồ theo lô và gem đã biết (kể cả món poe.ninja chưa có giá), để tên OCR sai
    không bị khớp sang món na ná có giá."""

    def __init__(self, responses: list[dict], known=(), at: float | None = None):
        self.at = time.time() if at is None else at
        self.ex = self.chaos = 0.0       # 1 Divine = bấy nhiêu Exalted, bấy nhiêu Chaos
        self.entries: dict[tuple[str, int | None], Entry] = {}
        for o in responses:
            self.ex, self.chaos = rate(o) or self.ex, rate(o, "chaos") or self.chaos
            names = {i["id"]: i.get("name") for i in o.get("items") or []}
            for l in o.get("lines") or []:
                name, v = names.get(l.get("id")), l.get("primaryValue")
                if name and v and v > 0:
                    self.entries.setdefault(split(name), Entry(name, float(v), float(l.get("volumePrimaryValue") or 0)))
        self.names = sorted({k[0] for k in self.entries} | set(known))

    def rates(self) -> dict | None:
        """Giá 1 Exalted, Divine, Chaos tính bằng Exalted (để quy giá trên trang trade về một loại tiền)."""
        if not self.ex:
            return None
        r = {"exalted": 1.0, "divine": self.ex}
        if self.chaos:
            r["chaos"] = self.ex / self.chaos
        return r

    def resolve(self, text: str) -> str | None:
        """Tên (chữ cái thường) đã biết khớp với chữ OCR, None nếu không phải tên đồ theo lô."""
        n, _ = split(text)
        if len(n) < 4:
            return None
        hit = process.extractOne(n, self.names, scorer=fuzz.ratio, score_cutoff=CUTOFF)
        return hit[0] if hit else None

    def find(self, text: str, level: int | None = None) -> Entry | None:
        """Giá của món tên [text]; [level]: cấp độ đọc ở dòng "Level: N" của tooltip khi tên không ghi."""
        n = self.resolve(text)
        if n is None:
            return None
        lv = split(text)[1]
        lv = level if lv is None else lv
        return self.entries.get((n, lv)) or self.entries.get((n, None))

    def money(self, div: float) -> str:
        return money(div, self.ex)

    def lines(self, e: Entry, max_chars: int = 30) -> list[str]:
        """Nội dung ô giá cạnh tooltip."""
        out = [e.name[:max_chars], about(self.money(e.div) + "/món")]
        if DIV_FROM <= e.div < EX_TO and self.ex:
            out.append(f"Hoặc: {fmt_each(e.div * self.ex)} ex/món")
        if e.low:
            out.append("! Ít giao dịch, giá dễ sai")
        return out + [time.strftime("poe.ninja %H:%M", time.localtime(self.at))]


@dataclass
class Unique:
    name: str
    base: str
    div: float
    listed: int         # số món đang bán


FORGED = re.compile(r"^rune(forged|mastered)")      # base đã nâng bằng rune: giá khác hẳn base thường


class UniqueTable:
    """Giá unique PoE2: giá chung của món, không xét chỉ số roll. Cùng tên có thể có nhiều dòng theo base (bản
    Runeforged / Runemastered, Grand Spectrum theo màu ngọc)."""

    def __init__(self, responses: list[dict], at: float | None = None):
        self.at = time.time() if at is None else at
        self.ex = 0.0
        self.rows: dict[str, dict[str, Unique]] = {}        # chữ cái của tên → chữ cái của base → giá
        for o in responses:
            self.ex = rate(o) or self.ex
            for l in o.get("lines") or []:
                name, base, v = l.get("name"), l.get("baseType") or "", l.get("primaryValue")
                if name and v and v > 0:
                    self.rows.setdefault(letters(name), {}).setdefault(
                        letters(base), Unique(name, base, float(v), int(l.get("listingCount") or 0)))

    def find(self, name: str, base: str | None) -> Unique | None:
        rows, b = self.rows.get(letters(name)) or {}, letters(base or "")
        if b in rows:
            return rows[b]
        if FORGED.match(b):
            return None                 # bản nâng bằng rune chưa ai bán: không lấy giá bản thường
        plain = [u for k, u in rows.items() if not FORGED.match(k)]
        return plain[0] if len(plain) == 1 else None

    def lines(self, title: str, e: Unique) -> list[str]:
        """Nội dung ô giá (chưa có dòng giờ mở khóa)."""
        out = [title, about(money(e.div, self.ex))]
        if DIV_FROM <= e.div < EX_TO and self.ex:
            out.append(f"Hoặc: {fmt_each(e.div * self.ex)} ex")
        out.append(f"{e.listed}{'+' if e.listed >= MAX_LISTED else ''} món đang bán")
        if e.listed < FEW_LISTED:
            out.append("! Ít món bán, giá dễ sai")
        out.append("! Giá chung, chưa xét chỉ số")
        return out + [time.strftime("poe.ninja %H:%M", time.localtime(self.at))]


class Ninja:
    """Giữ bảng giá; league lấy theo trade2 (poe.ninja dùng cùng tên league)."""

    def __init__(self, league, known=(), session=None):
        self.league, self.known = league, known         # league: hàm trả tên league
        self.s = session or requests.Session()
        self.s.headers.update({"User-Agent": USER_AGENT, "Accept": "application/json"})
        self.lock = threading.Lock()
        self.cur: Table | None = None
        self.next_try = 0.0
        self.unique_lock = threading.Lock()
        self.unique_cur: UniqueTable | None = None
        self.unique_next = 0.0

    def _fetch(self, url: str, types) -> tuple[list[dict], int]:
        """Tải từng nhóm giá. Trả (các phản hồi, số nhóm lỗi); 2 nhóm lỗi thì dừng, khỏi chờ hết các nhóm còn lại."""
        got, failed = [], 0
        league = self.league()
        for t in types:
            try:
                r = self.s.get(url, params={"league": league, "type": t}, timeout=TIMEOUT)
                r.raise_for_status()
                got.append(r.json())
            except (requests.RequestException, ValueError):
                failed += 1
                if failed >= 2:
                    break
        return got, failed

    def due(self) -> bool:
        return time.time() >= self.next_try

    def load(self) -> Table | None:
        """Tải lại nếu tới hạn (chờ mạng, gọi ở luồng nền). Trả bảng mới nhất đang có, None nếu chưa tải được lần nào."""
        with self.lock:
            if not self.due():
                return self.cur
            got, failed = [], 0
            try:
                got, failed = self._fetch(URL, TYPES)
                # thiếu nhóm mà đang có bảng cũ đủ hơn thì giữ bảng cũ
                if got and (failed == 0 or self.cur is None):
                    t = Table(got, self.known)
                    if t.entries and t.ex:
                        self.cur = t
                    else:
                        failed += 1
            except Exception as e:
                failed += 1
                print(f"poe.ninja: {e}", flush=True)
            self.next_try = time.time() + (RETRY if failed or not got else TTL)
            return self.cur

    def prefetch(self) -> None:
        """Nạp trước ở luồng riêng khi vừa mở túi đồ, để lúc rê vào món là có giá ngay."""
        if self.due() and not self.lock.locked():
            threading.Thread(target=self.load, daemon=True).start()

    def table(self) -> Table | None:
        """Bảng giá để dùng ngay: có bảng (dù quá hạn, đang tải lại ở nền) thì dùng luôn, chưa có thì chờ tải."""
        return self.cur or self.load()

    def uniques(self) -> UniqueTable | None:
        """Bảng giá unique, chỉ tải khi trade hết lượt (6 nhóm ≈ 800 món), nhớ 30 phút. None nếu chưa tải được lần nào."""
        with self.unique_lock:
            if time.time() < self.unique_next:
                return self.unique_cur
            got, failed = [], 0
            try:
                got, failed = self._fetch(UNIQUE_URL, UNIQUE_TYPES)
                if got and (failed == 0 or self.unique_cur is None):
                    t = UniqueTable(got)
                    if t.rows and t.ex:
                        self.unique_cur = t
                    else:
                        failed += 1
            except Exception as e:
                failed += 1
                print(f"poe.ninja (unique): {e}", flush=True)
            self.unique_next = time.time() + (RETRY if failed or not got else TTL)
            return self.unique_cur
