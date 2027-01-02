"""Giá skill gem ở bảng "Runeshape Combinations" (dòng "Skill Level 20: Rain of Blades").

poe.ninja không có giá các skill này nên phải tra trang trade: mỗi skill 1 lượt tìm + 1 lượt lấy giá, trong khi lượt tra
tính chung cho cả mạng nhà. Vì vậy tra lần lượt từng skill, nhớ giá TTL giây (chỉ khoảng 12 skill loại này).
Bản Kotlin: poetv/Skills.kt (sửa ở đây thì sửa cả bên đó)."""
from __future__ import annotations

import time

from . import query
from .board import NONE, WAIT
from .trade import Cancelled, RateLimited, open_at

TTL = 3 * 3600          # giây: nhớ giá một skill
TTL_NONE = 600          # chưa ai bán: nhớ ngắn hơn
RETRY = 60              # lỗi mạng, trang trade từ chối: bấy nhiêu giây sau mới tra tiếp
FEW = 5                 # dưới bấy nhiêu món đang bán: giá dễ sai
ERROR = "lỗi trade"


def middle(listings, rates) -> tuple[float | None, list[float]]:
    """Trung vị giá (tính bằng tiền nhỏ của game) của các món rẻ nhất, kèm các giá đã quy đổi, xếp tăng dần; món rao bằng
    tiền chưa biết tỉ giá thì bỏ."""
    vals = sorted(l["amount"] * rates[l["currency"]] for l in listings
                  if l.get("amount") and l.get("currency") in rates)
    if not vals:
        return None, []
    n = len(vals)
    return (vals[n // 2] if n % 2 else (vals[n // 2 - 1] + vals[n // 2]) / 2), vals


class Skills:
    def __init__(self, trade, names, status="securable", clock=time.time):
        self.trade, self.names = trade, names       # names: chữ cái của tên gem → tên trên trang trade
        self.status, self.clock = status, clock
        self.got: dict[tuple[str, int], tuple[float, float | None, bool]] = {}     # → (lúc tra, giá ex, ít người bán)
        self.until, self.why = 0.0, ""              # chưa tra tiếp được tới lúc nào, chữ hiện trong lúc đó

    def look(self, key: str, level: int) -> tuple[float | None, bool, str]:
        """(giá tính bằng Exalted hoặc None, ít người bán, chữ hiện khi chưa có giá). Chữ là WAIT thì cần gọi load."""
        if key not in self.names:
            return None, False, ""
        now, hit = self.clock(), self.got.get((key, level))
        if hit and now - hit[0] < (TTL if hit[1] else TTL_NONE):
            return hit[1], hit[2], "" if hit[1] else NONE
        return None, False, self.why if now < self.until else WAIT

    def load(self, key: str, level: int, rates: dict, alive=None) -> None:
        """Tra giá một skill (chờ mạng, gọi ở luồng nền); alive: bảng còn đang mở không, đóng rồi thì thôi chờ."""
        try:
            res = self.trade.search(query.skill(self.names[key], level, self.status), alive=alive)
        except Cancelled:
            return
        except RateLimited as e:
            self.until, self.why = self.clock() + e.wait, f"khóa {open_at(e.wait, self.clock())}"
            return
        except Exception as e:
            self.until, self.why = self.clock() + RETRY, ERROR
            print(f"Giá skill {self.names[key]}: {e}", flush=True)
            return
        ex, vals = middle(res["listings"], rates)
        self.got[(key, level)] = (self.clock(), ex, res["total"] < FEW)
