"""Gọi trade API của pathofexile.com, có giới hạn tốc độ và nhớ tạm ngắn hạn.
PoE1: /api/trade/…/{realm}/{league} (realm Sony). PoE2: /api/trade2/…/{league} (như Exiled Exchange 2; PoE2 không chia realm)."""
from __future__ import annotations

import json
import math
import threading
import time
from collections import Counter, defaultdict, deque
from urllib.parse import quote

import requests

BASE = "https://www.pathofexile.com"
USER_AGENT = "poe-tv-pricecheck/0.1 (personal console price check)"
CACHE_TTL = 600          # giây; chỉ nhớ trong 10 phút để khỏi tra lại cùng một món
MAX_WAIT = 15            # nếu phải chờ lâu hơn số giây này thì báo bận thay vì treo


class RateLimited(Exception):
    def __init__(self, wait):
        super().__init__(f"Đang bị giới hạn tốc độ, thử lại sau {int(wait)} giây")
        self.wait = wait


class Cancelled(Exception):
    """Người chơi đã sang món khác trong lúc đang chờ tới lượt gọi: thôi, khỏi tốn lượt."""


def open_at(wait: float, now: float | None = None) -> str:
    """Giờ trade mở lại (còn [wait] giây nữa), làm tròn lên phút: "20:39"."""
    t = (time.time() if now is None else now) + wait
    return time.strftime("%H:%M", time.localtime(math.ceil(t / 60) * 60))


def locked_line(wait: float, now: float | None = None) -> str:
    """Dòng ghi trong ô giá khi hết lượt tra."""
    return f"Trade khóa tới {open_at(wait, now)}"


class Limiter:
    """Giới hạn tốc độ của một loại lệnh, theo header X-Rate-Limit-* của trang trade. Trang trade đếm lượt theo mạng nhà
    (IP): PC, điện thoại, laptop cùng tra thì cộng chung, nên ngoài lượt của mình còn tính lượt của máy khác, lấy từ số
    lượt đã dùng ghi trong phản hồi gần nhất (X-Rate-Limit-Ip-State). Chừa lại vài lượt, vì chạm trần là bị khóa 1–60
    phút."""

    KEEP = 1000

    def __init__(self):
        self.rules = []             # [(tối đa, cửa sổ giây, lượt máy khác đã dùng)]
        self.at = 0.0               # lúc đọc phản hồi gần nhất
        self.sent = deque()         # thời điểm các lần mình gọi
        self.blocked_until = 0.0

    @staticmethod
    def room(mx: int) -> int:
        """Số lượt được dùng: chừa lại 1 (trần 5), 2 (trần 12–16) hoặc 3 (trần từ 20)."""
        return max(1, mx - 1 - min(2, mx // 10))

    def wait(self, now: float) -> float:
        """Còn phải chờ bao nhiêu giây mới được gọi (0 = gọi được ngay)."""
        need, sent, old = max(0.0, self.blocked_until - now), list(self.sent), now - self.at
        # máy khác đang tra thì từ lúc đọc phản hồi tới giờ coi như vẫn tra tiếp với nhịp đó
        pace = max((other / window for _, window, other in self.rules if window >= 60), default=0.0)
        for mx, window, other in self.rules:
            mine = [t for t in sent if now - t < window]
            other = other + int(pace * old) if other and old < window else 0
            over = len(mine) + other - self.room(mx) + 1
            if over > 0:            # phải có bấy nhiêu lượt hết hạn thì mới gọi tiếp được
                need = max(need, (mine[over - 1] + window - now if over <= len(mine) else window - old) + 0.2)
        return need

    def add(self, now: float) -> None:
        self.sent.append(now)
        while len(self.sent) > self.KEEP:
            self.sent.popleft()

    def learn(self, header, status: int, now: float) -> float | None:
        """Đọc giới hạn và số lượt đã dùng trong phản hồi; [header]: tên → giá trị hoặc None. Bị khóa (429) thì trả số
        giây phải chờ."""
        rules, locked = [], 0.0
        for kind in ("Ip", "Account"):
            limits = (header(f"X-Rate-Limit-{kind}") or "").split(",")
            state = (header(f"X-Rate-Limit-{kind}-State") or "").split(",")
            for i, part in enumerate(limits):
                p = [int(x) for x in part.split(":") if x.strip().isdigit()]
                if len(p) != 3:
                    continue
                u = [int(x) for x in state[i].split(":") if x.strip().isdigit()] if i < len(state) else []
                used, left = (u[0], u[2]) if len(u) == 3 else (0, 0)
                rules.append((p[0], p[1], max(0, used - sum(1 for t in self.sent if now - t < p[1]))))
                locked = max(locked, float(left))
        if rules:
            self.rules, self.at = rules, now
        if status == 429:
            try:
                locked = max(locked, float(header("Retry-After") or 60))
            except ValueError:
                locked = max(locked, 60.0)
        if locked > 0:
            self.blocked_until = max(self.blocked_until, now + locked + 1)     # trang trade ghi giây chẵn: đợi dư 1 giây
        return locked if status == 429 else None


# tiền dùng để định giá đồ bán theo lô: (mã trên sàn, chữ viết tắt hiện trên TV)
MAIN_CURRENCY = {"poe1": (("chaos", "c"), ("divine", "div")), "poe2": (("exalted", "ex"), ("divine", "div"))}


class Trade:
    def __init__(self, realm="sony", league=None, session=None, game="poe1"):
        self.game = game
        self.realm = realm if game == "poe1" else "poe2"
        self.api = "trade" if game == "poe1" else "trade2"
        # Gọi API với User-Agent ghi rõ tên công cụ, không giả dạng trình duyệt
        self.s = session or requests.Session()
        self.s.headers.update({"User-Agent": USER_AGENT, "Accept": "application/json"})
        self.league = league
        self.limits = defaultdict(Limiter)   # mỗi loại lệnh (search, fetch, exchange) một giới hạn riêng
        self.cache = {}
        # tra tự động (luồng đọc khung hình) và TRA LẠI trên trang (luồng máy chủ) gọi lần lượt, đúng giới hạn tốc độ
        self._lock = threading.RLock()

    def _call(self, policy, method, url, alive=None, **kw):
        with self._lock:
            return self._call_locked(policy, method, url, alive, **kw)

    def _call_locked(self, policy, method, url, alive=None, **kw):
        """alive: hàm báo người chơi còn xem món đó không; hết xem trong lúc chờ tới lượt thì thôi (Cancelled)."""
        lim = self.limits[policy]
        w = lim.wait(time.time())
        if w > MAX_WAIT:
            raise RateLimited(w)
        end = time.time() + w
        while (left := end - time.time()) > 0:
            if alive is not None and not alive():
                raise Cancelled()
            time.sleep(min(left, 0.2))
        lim.add(time.time())
        r = self.s.request(method, url, timeout=15, **kw)
        locked = lim.learn(r.headers.get, r.status_code, time.time())
        if locked is not None:
            raise RateLimited(locked)
        if r.status_code == 403:
            raise RuntimeError("Trang trade từ chối (403). Không cố vượt qua; dùng link mở trình duyệt bên dưới")
        r.raise_for_status()
        return r.json()

    # ---------------- API ----------------
    def pick_league(self):
        if self.league:
            return self.league
        data = self._call("data", "GET", f"{BASE}/api/{self.api}/data/leagues")
        cands = [l["id"] for l in data["result"] if l.get("realm", self.realm) == self.realm]
        for lid in cands:
            if not any(w in lid for w in ("Hardcore", "HC ", "HC)", "Ruthless", "Standard", "SSF", "Solo")):
                self.league = lid
                return lid
        self.league = cands[0]
        return self.league

    def _path(self, kind, league):
        """Đường dẫn API search/exchange: PoE1 có realm, PoE2 thì không."""
        if self.game == "poe1":
            return f"{BASE}/api/trade/{kind}/{self.realm}/{quote(league)}"
        return f"{BASE}/api/trade2/{kind}/{quote(league)}"

    def _site(self, kind, league, qid):
        """Link mở trang trade trên trình duyệt."""
        return f"{BASE}/{self.api}/{kind}/{self.realm}/{quote(league)}/{qid}"

    def search(self, query, fetch=10, min_total=0, alive=None):
        """Tra món: 1 lượt tìm + 1 lượt lấy giá. min_total: ra ít món hơn bấy nhiêu thì khỏi lấy giá ("listings" rỗng);
        cần thì gọi lại với min_total=0, chỉ tốn thêm lượt lấy giá."""
        league = self.pick_league()
        key = json.dumps(query, sort_keys=True)
        hit = self.cache.get(key)
        cached = bool(hit and time.time() - hit[0] < CACHE_TTL)
        if cached:
            out = hit[1]
        else:
            w = self.limits["fetch"].wait(time.time())
            if w > MAX_WAIT:                     # chưa lấy giá được thì tìm cũng vô ích, để dành lượt tìm
                raise RateLimited(w)
            res = self._call("search", "POST", self._path("search", league), alive, json=query)
            out = {"total": res.get("total", 0), "league": league, "listings": [],
                   "todo": res.get("result", [])[:fetch], "qid": res.get("id"),
                   "url": self._site("search", league, res.get("id"))}
            self.cache[key] = (time.time(), out)
        if out["todo"] and out["total"] >= min_total:
            try:
                out["listings"] = self._listings(out["todo"], out["qid"], alive)
                out["todo"] = []
            except (RateLimited, Cancelled):
                raise                            # giữ kết quả tìm: lần sau chỉ cần lấy giá
            except Exception:
                self.cache.pop(key, None)
                raise
        return {**out, "cached": cached}

    def _listings(self, ids, qid, alive=None):
        extra = f"&realm={self.realm}" if self.game == "poe1" else ""
        got = self._call("fetch", "GET", f"{BASE}/api/{self.api}/fetch/{','.join(ids)}?query={qid}{extra}", alive)
        listings = []
        for x in got.get("result", []):
            if not x:
                continue
            p = (x.get("listing") or {}).get("price") or {}
            listings.append({
                "amount": p.get("amount"), "currency": p.get("currency"),
                "name": f"{x['item'].get('name', '')} {x['item'].get('typeLine', '')}".strip(),
                "ilvl": x["item"].get("ilvl"), "indexed": x["listing"].get("indexed"),
                "mods": [m if isinstance(m, str) else str(m) for m in x["item"].get("explicitMods", [])],
            })
        return listings

    def exchange_any(self, tag):
        """Như exchange; không ai online bán thì tính cả người offline."""
        res = self.exchange(tag, "online")
        if not res["best"]:
            res = {**self.exchange(tag, "any"), "offline": True}
        return res

    # ---- Currency Exchange trong game (Faustus): giao dịch đã khớp theo giờ, API công khai của GGG ----
    CX_URL = "https://web.poecdn.com/api/currency-exchange/{realm}/{hour}"
    CHAOS_ID, DIVINE_ID = "CurrencyRerollRare", "CurrencyModValues"

    def _cx_hour(self, hour):
        key = ("cx", hour)
        if key in self.cache:
            return self.cache[key][1]
        try:
            r = self.s.get(self.CX_URL.format(realm=self.realm, hour=hour), timeout=15)
            data = r.json().get("markets", []) if r.status_code == 200 else None
        except (requests.RequestException, ValueError):
            data = None
        if data is not None:
            self.cache[key] = (time.time(), data)
        return data

    def market(self, stem, hours=3):
        """Giá đã khớp trên Currency Exchange của món có mã nội bộ kết thúc bằng `stem`, gộp `hours` giờ gần nhất.
        Trả {"chaos": giá c/món, "divine": giá div/món, "volume": số món đã khớp} hoặc None nếu không có giao dịch.
        Chỉ PoE1: chưa kiểm chứng API này cho PoE2."""
        if self.game != "poe1":
            return None
        league = self.pick_league()
        now_h = int(time.time()) // 3600 * 3600
        agg = {"chaos": [0.0, 0.0], "divine": [0.0, 0.0]}   # [tổng tiền, tổng món]
        got = 0
        for k in range(1, hours + 2):
            if got >= hours:
                break
            markets = self._cx_hour(now_h - 3600 * k)
            if markets is None:
                continue
            got += 1
            for m in markets:
                if m.get("league") != league:
                    continue
                a, _, b = (m.get("market_id") or "").partition("|")
                vol = m.get("volume_traded") or {}
                for mine, other in ((a, b), (b, a)):
                    if not mine.endswith("/" + stem):
                        continue
                    for cur, cid in (("chaos", self.CHAOS_ID), ("divine", self.DIVINE_ID)):
                        if other.endswith("/" + cid) and vol.get(mine) and vol.get(other):
                            agg[cur][0] += vol[other]
                            agg[cur][1] += vol[mine]
        out = {cur: tot / n for cur, (tot, n) in agg.items() if n}
        if not out:
            return None
        out["volume"] = int(max(n for _, n in agg.values()))
        out["hours"] = got
        return out

    def exchange(self, tag, status="online"):
        """Tra giá đồ bán theo lô (currency, fragment, offering, scarab…) trên sàn trao đổi: 1 lần gọi là có giá,
        không cần bước fetch. Trả giá mỗi món tính bằng tiền chính của game (PoE1 chaos/divine, PoE2 exalted/divine),
        lấy người bán rẻ nhất."""
        league = self.pick_league()
        have = [c for c, _ in MAIN_CURRENCY[self.game] if c != tag]      # không đổi divine lấy chính divine
        body = {"engine": "new", "query": {"status": {"option": status}, "have": have, "want": [tag]},
                "sort": {"have": "asc"}}
        key = json.dumps(body, sort_keys=True)
        hit = self.cache.get(key)
        if hit and time.time() - hit[0] < CACHE_TTL:
            return {**hit[1], "cached": True}
        res = self._call("exchange", "POST", self._path("exchange", league), json=body)
        offers = []
        for r in (res.get("result") or {}).values():
            lst = (r or {}).get("listing") or {}
            if len(lst.get("offers") or []) != 1:
                continue
            o = lst["offers"][0]
            if not o["item"].get("amount"):
                continue
            offers.append({"each": o["exchange"]["amount"] / o["item"]["amount"], "currency": o["exchange"]["currency"],
                           "stock": o["item"].get("stock")})
        best = {}
        for o in offers:
            if o["currency"] not in best or o["each"] < best[o["currency"]]["each"]:
                best[o["currency"]] = o
        out = {"total": res.get("total", 0), "league": league, "best": best, "sellers": len(offers),
               "url": self._site("exchange", league, res.get("id")), "cached": False}
        self.cache[key] = (time.time(), out)
        return out


RATE_TTL = 1800          # tỉ giá nhớ 30 phút


def _rates_from(trade, small, big):
    r = {small: 1.0}
    b = (trade.exchange_any(big).get("best") or {}).get(small)
    if not b or not b.get("each"):
        return None
    r[big] = float(b["each"])
    return r


def get_rates(trade):
    """Giá các loại tiền tính bằng tiền nhỏ của game (PoE1: chaos, PoE2: exalted), lấy trên sàn trao đổi của league,
    nhớ 30 phút. Không lấy được thì trả None (ô giá quay về cách hiện cũ)."""
    hit = getattr(trade, "_rates", None)
    if hit and time.time() - hit[0] < RATE_TTL:
        return hit[1]
    (small, _), (big, _) = MAIN_CURRENCY[trade.game]
    r = _rates_from(trade, small, big)
    if r and trade.game == "poe2":
        try:                                   # PoE2 vẫn có người rao giá bằng chaos
            c = (trade.exchange_any("chaos").get("best") or {}).get(small)
            if c and c.get("each"):
                r["chaos"] = float(c["each"])
        except Exception:
            pass
    trade._rates = (time.time(), r)
    return r


DEFAULT_LEAGUE = "Covens"   # league 3.30; đổi khi sang league mới nếu không tự lấy được


def browser_url(query, realm="sony", league=None):
    """Link mở thẳng trang trade với bộ lọc đã điền sẵn (dùng khi API lỗi hoặc muốn xem kỹ)."""
    from urllib.parse import quote
    q = json.dumps({"query": query["query"], "sort": query.get("sort", {})}, separators=(",", ":"))
    return f"{BASE}/trade/search/{realm}/{quote(league or DEFAULT_LEAGUE)}?q={quote(q)}"


def summarize(result):
    """Tóm tắt giá: số món, giá rẻ nhất, mức giá phổ biến trong nhóm rẻ nhất."""
    ls = [l for l in result["listings"] if l["amount"] is not None]
    if not ls:
        return {"total": result["total"], "text": "Không tìm thấy món nào đang bán"}
    cheapest = ls[0]
    common = Counter(f"{l['amount']:g} {l['currency']}" for l in ls).most_common(1)[0]
    text = (f"{result['total']} món đang bán | rẻ nhất {cheapest['amount']:g} {cheapest['currency']}"
            f" | phổ biến {common[0]} ({common[1]}/{len(ls)} món rẻ nhất)")
    return {"total": result["total"], "cheapest": f"{cheapest['amount']:g} {cheapest['currency']}",
            "common": common[0], "text": text}
