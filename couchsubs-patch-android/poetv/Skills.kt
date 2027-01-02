// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.poetv

import android.util.Log
import org.json.JSONObject

/**
 * Giá skill gem ở bảng "Runeshape Combinations" (dòng "Skill Level 20: Rain of Blades"), bản Kotlin của poe_tv/skills.py.
 * poe.ninja không có giá các skill này nên phải tra trang trade: mỗi skill 1 lượt tìm + 1 lượt lấy giá, trong khi lượt tra
 * tính chung cho cả mạng nhà. Vì vậy tra lần lượt từng skill, nhớ giá [TTL] giây (chỉ khoảng 12 skill loại này).
 *
 * [name]: chữ cái của tên gem → tên trên trang trade, null = không phải gem; [search]: gọi [Trade.search].
 */
class Skills(
    private val name: (String) -> String?,
    private val search: (JSONObject, () -> Boolean) -> Trade.Result,
    private val clock: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {
    /** [ex]: giá tính bằng Exalted, null = chưa có; [low]: ít người bán; [note]: chữ hiện khi chưa có giá. */
    class Look(val ex: Double?, val low: Boolean, val note: String)

    private class Got(val at: Double, val ex: Double?, val low: Boolean)

    private val got = HashMap<Pair<String, Int>, Got>()
    private var until = 0.0             // chưa tra tiếp được tới lúc nào, chữ hiện trong lúc đó
    private var why = ""

    /** Giá đang nhớ của skill. [Look.note] là [Board.WAIT] thì cần gọi [load]. */
    @Synchronized fun look(key: String, level: Int): Look {
        if (name(key) == null) return Look(null, false, "")
        val now = clock()
        val hit = got[key to level]
        if (hit != null && now - hit.at < (if (hit.ex != null) TTL else TTL_NONE))
            return Look(hit.ex, hit.low, if (hit.ex != null) "" else Board.NONE)
        return Look(null, false, if (now < until) why else Board.WAIT)
    }

    @Synchronized private fun block(seconds: Double, text: String) { until = clock() + seconds; why = text }
    @Synchronized private fun keep(key: String, level: Int, g: Got) { got[key to level] = g }

    /** Tra giá một skill (chờ mạng, gọi ở luồng nền); [alive]: bảng còn đang mở không, đóng rồi thì thôi chờ. */
    fun load(key: String, level: Int, rates: Map<String, Double>, alive: () -> Boolean) {
        val n = name(key) ?: return
        val res = try {
            search(Query.skill(n, level), alive)
        } catch (e: Trade.Cancelled) {
            return
        } catch (e: Trade.RateLimited) {
            block(e.waitSeconds, "khóa ${Trade.openAt(e.waitSeconds, clock())}")
            return
        } catch (e: Exception) {
            Log.w("PoeTv", "giá skill $n", e)
            block(RETRY, ERROR)
            return
        }
        keep(key, level, Got(clock(), PriceBox.middle(res.listings, rates).first, res.total < FEW))
    }

    companion object {
        const val TTL = 3 * 3600.0      // giây: nhớ giá một skill
        const val TTL_NONE = 600.0      // chưa ai bán: nhớ ngắn hơn
        const val RETRY = 60.0          // lỗi mạng, trang trade từ chối: bấy nhiêu giây sau mới tra tiếp
        const val FEW = 5               // dưới bấy nhiêu món đang bán: giá dễ sai
        const val ERROR = "lỗi trade"
    }
}
