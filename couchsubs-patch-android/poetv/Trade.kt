// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.poetv

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Gọi trade API của pathofexile.com (bản Kotlin của poe_tv/trade.py): giới hạn tốc độ theo header X-Rate-Limit-*,
 * nhớ tạm 10 phút. PoE1: /api/trade/…/sony/{league}; PoE2: /api/trade2/…/{league}. User-Agent ghi rõ tên công cụ,
 * không giả dạng trình duyệt, không cố vượt qua khi bị từ chối.
 */
class Trade(val game: String, private val http: OkHttpClient = DEFAULT_CLIENT) {
    class RateLimited(val waitSeconds: Double) : Exception("Đang bị giới hạn tốc độ, thử lại sau ${waitSeconds.toInt()} giây")

    /** Người chơi đã sang món khác trong lúc đang chờ tới lượt gọi: thôi, khỏi tốn lượt. */
    class Cancelled : Exception("Đã sang món khác")

    class Result(val total: Int, val league: String, val listings: List<PriceBox.Listing>, val url: String)

    /** Kết quả tìm đang nhớ: [todo] = mã các món chưa lấy giá (rỗng khi đã có [listings]). */
    private class Found(val total: Int, val league: String, val url: String, val qid: String,
                        var todo: List<String>, var listings: List<PriceBox.Listing> = emptyList())

    /**
     * Giới hạn tốc độ của một loại lệnh, theo header X-Rate-Limit-* của trang trade. Trang trade đếm lượt theo mạng nhà
     * (IP): PC, điện thoại, laptop cùng tra thì cộng chung, nên ngoài lượt của mình còn tính lượt của máy khác, lấy từ
     * số lượt đã dùng ghi trong phản hồi gần nhất (X-Rate-Limit-Ip-State). Chừa lại vài lượt, vì chạm trần là bị khóa
     * 1–60 phút. Mốc thời gian tính bằng giây.
     */
    class Limiter {
        private class Rule(val max: Int, val window: Int, val other: Int)       // other: lượt máy khác đã dùng

        private var rules: List<Rule> = emptyList()
        private var at = 0.0                            // lúc đọc phản hồi gần nhất
        private val sent = ArrayDeque<Double>()         // thời điểm các lần mình gọi
        private var blockedUntil = 0.0

        /** Số lượt được dùng: chừa lại 1 (trần 5), 2 (trần 12–16) hoặc 3 (trần từ 20). */
        private fun room(max: Int) = maxOf(1, max - 1 - minOf(2, max / 10))

        /** Còn phải chờ bao nhiêu giây mới được gọi (0 = gọi được ngay). */
        @Synchronized fun wait(now: Double): Double {
            var need = maxOf(0.0, blockedUntil - now)
            val old = now - at
            // máy khác đang tra thì từ lúc đọc phản hồi tới giờ coi như vẫn tra tiếp với nhịp đó
            val pace = rules.filter { it.window >= 60 }.maxOfOrNull { it.other.toDouble() / it.window } ?: 0.0
            for (r in rules) {
                val mine = sent.filter { now - it < r.window }
                val other = if (r.other > 0 && old < r.window) r.other + (pace * old).toInt() else 0
                val over = mine.size + other - room(r.max) + 1
                if (over > 0)            // phải có bấy nhiêu lượt hết hạn thì mới gọi tiếp được
                    need = maxOf(need, (if (over <= mine.size) mine[over - 1] + r.window - now else r.window - old) + 0.2)
            }
            return need
        }

        @Synchronized fun add(now: Double) {
            sent.addLast(now)
            while (sent.size > KEEP) sent.removeFirst()
        }

        /**
         * Đọc giới hạn và số lượt đã dùng trong phản hồi; [header]: tên → giá trị hoặc null. Bị khóa (429) thì trả số
         * giây phải chờ.
         */
        @Synchronized fun learn(header: (String) -> String?, status: Int, now: Double): Double? {
            val list = ArrayList<Rule>()
            var locked = 0.0
            for (kind in listOf("Ip", "Account")) {
                val limits = (header("X-Rate-Limit-$kind") ?: "").split(",")
                val state = (header("X-Rate-Limit-$kind-State") ?: "").split(",")
                for ((i, part) in limits.withIndex()) {
                    val p = numbers(part)
                    if (p.size != 3) continue
                    val u = numbers(state.getOrElse(i) { "" })
                    val used = if (u.size == 3) u[0] else 0
                    list.add(Rule(p[0], p[1], maxOf(0, used - sent.count { now - it < p[1] })))
                    if (u.size == 3) locked = maxOf(locked, u[2].toDouble())
                }
            }
            if (list.isNotEmpty()) { rules = list; at = now }
            if (status == 429) locked = maxOf(locked, header("Retry-After")?.trim()?.toDoubleOrNull() ?: 60.0)
            if (locked > 0) blockedUntil = maxOf(blockedUntil, now + locked + 1)     // trang trade ghi giây chẵn: đợi dư 1 giây
            return if (status == 429) locked else null
        }

        private fun numbers(s: String) = s.split(":").mapNotNull { it.trim().toIntOrNull() }

        private companion object { const val KEEP = 1000 }
    }

    private val realm = if (game == "poe1") "sony" else "poe2"
    private val api = if (game == "poe1") "trade" else "trade2"
    @Volatile var league: String? = null
        private set
    private val limits = HashMap<String, Limiter>()          // mỗi loại lệnh (search, fetch, exchange) một giới hạn riêng
    private val cache = HashMap<String, Pair<Double, Found>>()
    private val xcache = HashMap<String, Pair<Double, Pair<Map<String, Double>, Int>>>()
    private var ratesAt = 0.0
    private var ratesVal: Map<String, Double>? = null

    private fun now() = System.currentTimeMillis() / 1000.0

    @Synchronized private fun limiter(policy: String) = limits.getOrPut(policy) { Limiter() }

    /** Tra tự động (luồng nền) và TRA LẠI (màn chọn dòng) gọi lần lượt, đúng giới hạn tốc độ. */
    private val callLock = Any()

    /** [alive]: người chơi còn xem món đó không; hết xem trong lúc chờ tới lượt thì thôi ([Cancelled]). */
    private fun call(policy: String, request: Request, alive: (() -> Boolean)? = null): JSONObject =
        synchronized(callLock) { callLocked(policy, request, alive) }

    private fun callLocked(policy: String, request: Request, alive: (() -> Boolean)?): JSONObject {
        val lim = limiter(policy)
        val w = lim.wait(now())
        if (w > MAX_WAIT) throw RateLimited(w)
        val end = now() + w
        while (true) {
            val left = end - now()
            if (left <= 0) break
            if (alive != null && !alive()) throw Cancelled()
            Thread.sleep((minOf(left, 0.2) * 1000).toLong() + 1)
        }
        lim.add(now())
        http.newCall(request).execute().use { resp ->
            lim.learn({ resp.header(it) }, resp.code, now())?.let { throw RateLimited(it) }
            if (resp.code == 403) throw RuntimeException("Trade từ chối (403)")
            if (!resp.isSuccessful) throw RuntimeException("Trade lỗi HTTP ${resp.code}")
            return JSONObject(resp.body?.string() ?: "{}")
        }
    }

    private fun get(url: String) = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        .header("Accept", "application/json").build()

    private fun post(url: String, body: JSONObject) = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        .header("Accept", "application/json").post(body.toString().toRequestBody(JSON)).build()

    /** League đang chơi: league trade đầu tiên của realm, bỏ Hardcore/Ruthless/Standard/SSF. */
    fun pickLeague(): String {
        league?.let { return it }
        val data = call("data", get("$BASE/api/$api/data/leagues"))
        val all = data.getJSONArray("result")
        val cands = (0 until all.length()).map { all.getJSONObject(it) }
            .filter { it.optString("realm", realm) == realm }.map { it.getString("id") }
        val bad = listOf("Hardcore", "HC ", "HC)", "Ruthless", "Standard", "SSF", "Solo")
        val chosen = cands.firstOrNull { id -> bad.none { it in id } } ?: cands.firstOrNull()
            ?: throw RuntimeException("Không lấy được league")
        league = chosen
        return chosen
    }

    private fun quote(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun path(kind: String, league: String) =
        if (game == "poe1") "$BASE/api/trade/$kind/$realm/${quote(league)}" else "$BASE/api/trade2/$kind/${quote(league)}"

    /**
     * Tra món: 1 lượt tìm + 1 lượt lấy giá. [minTotal]: ra ít món hơn bấy nhiêu thì khỏi lấy giá (listings rỗng); cần
     * thì gọi lại với minTotal = 0, chỉ tốn thêm lượt lấy giá.
     */
    fun search(query: JSONObject, fetch: Int = 10, minTotal: Int = 0, alive: (() -> Boolean)? = null): Result {
        val lg = pickLeague()
        val key = query.toString()
        var out = synchronized(this) { cache[key]?.takeIf { now() - it.first < CACHE_TTL }?.second }
        if (out == null) {
            val w = limiter("fetch").wait(now())
            if (w > MAX_WAIT) throw RateLimited(w)          // chưa lấy giá được thì tìm cũng vô ích, để dành lượt tìm
            val res = call("search", post(path("search", lg), query), alive)
            val ids = res.optJSONArray("result")
            val qid = res.optString("id")
            out = Found(res.optInt("total", 0), lg, "$BASE/$api/search/$realm/${quote(lg)}/$qid", qid,
                (0 until minOf(fetch, ids?.length() ?: 0)).map { ids!!.getString(it) })
            synchronized(this) { cache[key] = now() to out }
        }
        if (out.todo.isNotEmpty() && out.total >= minTotal) {
            try {
                out.listings = listings(out.todo, out.qid, alive)
                out.todo = emptyList()
            } catch (e: Exception) {
                // hết lượt hoặc đã sang món khác: giữ kết quả tìm, lần sau chỉ cần lấy giá; lỗi khác thì tra lại từ đầu
                if (e !is RateLimited && e !is Cancelled) synchronized(this) { cache.remove(key) }
                throw e
            }
        }
        return Result(out.total, out.league, out.listings, out.url)
    }

    private fun listings(ids: List<String>, qid: String, alive: (() -> Boolean)?): List<PriceBox.Listing> {
        val extra = if (game == "poe1") "&realm=$realm" else ""
        val arr = call("fetch", get("$BASE/api/$api/fetch/${ids.joinToString(",")}?query=$qid$extra"), alive).optJSONArray("result")
        val out = ArrayList<PriceBox.Listing>()
        if (arr != null) for (i in 0 until arr.length()) {
            val x = arr.optJSONObject(i) ?: continue
            val p = x.optJSONObject("listing")?.optJSONObject("price")
            val amount = p?.takeIf { it.has("amount") && !it.isNull("amount") }?.getDouble("amount")
            out.add(PriceBox.Listing(amount, p?.optString("currency")?.takeIf { it.isNotEmpty() }))
        }
        return out
    }

    /**
     * Sàn trao đổi (như exchange của bản Python): giá rẻ nhất mỗi món [tag], tính bằng từng loại tiền chính của game
     * (PoE1 chaos/divine, PoE2 exalted/divine). 1 lần gọi là có giá, không cần bước fetch.
     */
    fun exchangeBest(tag: String, status: String = "online"): Map<String, Double> = exchangeOffers(tag, status).first

    /** Đồ bán theo lô trên sàn trao đổi: giá rẻ nhất mỗi loại tiền, số người bán, có phải tính cả người offline. */
    class Bulk(val best: Map<String, Double>, val sellers: Int, val offline: Boolean)

    /** Như exchange_any của bản Python: không ai online bán thì tính cả người offline. */
    fun exchangeBulk(tag: String): Bulk {
        val on = exchangeOffers(tag, "online")
        if (on.first.isNotEmpty()) return Bulk(on.first, on.second, false)
        val any = exchangeOffers(tag, "any")
        return Bulk(any.first, any.second, true)
    }

    /** (giá rẻ nhất mỗi loại tiền, số lời rao hợp lệ), nhớ [CACHE_TTL] giây. */
    private fun exchangeOffers(tag: String, status: String): Pair<Map<String, Double>, Int> {
        val lg = pickLeague()
        val have = JSONArray()
        for (c in MAIN_CURRENCY.getValue(game)) if (c != tag) have.put(c)          // không đổi divine lấy chính divine
        val body = JSONObject().put("engine", "new")
            .put("query", JSONObject().put("status", JSONObject().put("option", status)).put("have", have)
                .put("want", JSONArray().put(tag)))
            .put("sort", JSONObject().put("have", "asc"))
        val key = body.toString()
        synchronized(this) { xcache[key]?.let { (at, r) -> if (now() - at < CACHE_TTL) return r } }
        val res = call("exchange", post(path("exchange", lg), body))
        val best = HashMap<String, Double>()
        var n = 0
        val result = res.optJSONObject("result")
        if (result != null) for (k in result.keys()) {
            val offers = result.optJSONObject(k)?.optJSONObject("listing")?.optJSONArray("offers") ?: continue
            if (offers.length() != 1) continue
            val o = offers.optJSONObject(0) ?: continue
            val itemAmount = o.optJSONObject("item")?.optDouble("amount", 0.0) ?: 0.0
            if (itemAmount == 0.0 || itemAmount.isNaN()) continue
            val ex = o.optJSONObject("exchange") ?: continue
            val each = ex.optDouble("amount", Double.NaN) / itemAmount
            val cur = ex.optString("currency")
            if (each.isNaN() || cur.isEmpty()) continue
            n++
            val was = best[cur]
            if (was == null || each < was) best[cur] = each
        }
        val out = best to n
        synchronized(this) { xcache[key] = now() to out }
        return out
    }

    /** Như [exchangeBest]; không ai online bán thì tính cả người offline. */
    fun exchangeAnyBest(tag: String): Map<String, Double> = exchangeBest(tag, "online").ifEmpty { exchangeBest(tag, "any") }

    /**
     * Giá các loại tiền tính bằng tiền nhỏ của game (PoE1: chaos, PoE2: exalted), lấy trên sàn trao đổi của league,
     * nhớ 30 phút (như get_rates của bản Python). Không lấy được thì null (ô giá hiện giá phổ biến như cũ).
     */
    fun rates(): Map<String, Double>? {
        synchronized(this) { if (ratesAt > 0 && now() - ratesAt < RATE_TTL) return ratesVal }
        val (small, big) = MAIN_CURRENCY.getValue(game)
        var out: Map<String, Double>? = null
        val b = exchangeAnyBest(big)[small]
        if (b != null && b > 0) {
            val r = linkedMapOf(small to 1.0, big to b)
            if (game == "poe2") {
                try {                                     // PoE2 vẫn có người rao giá bằng chaos
                    exchangeAnyBest("chaos")[small]?.takeIf { it > 0 }?.let { r["chaos"] = it }
                } catch (e: Exception) { }
            }
            out = r
        }
        synchronized(this) { ratesAt = now(); ratesVal = out }
        return out
    }

    companion object {
        /** Tiền nhỏ, tiền lớn của mỗi game (để quy giá). */
        val MAIN_CURRENCY = mapOf("poe1" to listOf("chaos", "divine"), "poe2" to listOf("exalted", "divine"))
        const val RATE_TTL = 1800.0
        const val BASE = "https://www.pathofexile.com"
        const val USER_AGENT = "poe-tv-pricecheck/0.1 (personal console price check)"
        const val CACHE_TTL = 600.0
        const val MAX_WAIT = 15.0
        private val JSON = "application/json".toMediaType()

        /** Giờ trade mở lại (còn [wait] giây nữa), làm tròn lên phút: "20:39". */
        fun openAt(wait: Double, now: Double = System.currentTimeMillis() / 1000.0): String =
            SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(Math.ceil((now + wait) / 60).toLong() * 60_000L))

        /** Dòng ghi trong ô giá khi hết lượt tra. */
        fun lockedLine(wait: Double, now: Double = System.currentTimeMillis() / 1000.0) = "Trade khóa tới ${openAt(wait, now)}"

        val DEFAULT_CLIENT: OkHttpClient by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        }
    }
}
