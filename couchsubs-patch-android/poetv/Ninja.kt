// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.poetv

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Giá đồ bán theo lô PoE2 (currency, rune, xương Abyss, omen, essence, soul core, lineage gem…) lấy từ poe.ninja
 * (bản Kotlin của poe_tv/ninja.py). Trang trade không tra được từng món loại này; poe.ninja tính giá theo giao dịch đã
 * khớp trên sàn trao đổi trong game và trả cả nhóm trong một lần gọi: 14 nhóm ≈ 680 món. Tải một lượt, nhớ 30 phút;
 * lỗi mạng thì giữ bảng cũ, thử lại sau 2 phút.
 *
 * [league]: tên league theo trade2 (poe.ninja dùng cùng tên). [known]: tên mọi đồ theo lô và gem trong dữ liệu có sẵn.
 */
class Ninja(private val league: () -> String, private val known: Collection<String>,
            private val http: OkHttpClient = Trade.DEFAULT_CLIENT) {
    /** Giá 1 món và tổng giá trị đã khớp, đều tính bằng Divine. */
    class Entry(val name: String, val div: Double, val volume: Double) {
        /** Ít giao dịch: giá dễ sai. */
        val low get() = volume < LOW_DIV && volume < LOW_UNITS * div
    }

    /**
     * Bảng giá một lần tải. [known]: kể cả món poe.ninja chưa có giá, để tên OCR sai không bị khớp sang món na ná có giá.
     */
    class Table(responses: List<JSONObject>, known: Collection<String>, val at: Long = System.currentTimeMillis()) {
        /** 1 Divine = bấy nhiêu Exalted. */
        val ex: Double
        val entries = HashMap<Pair<String, Int?>, Entry>()
        private val names: Array<String>

        init {
            var rate = 0.0
            for (o in responses) {
                val core = o.optJSONObject("core") ?: JSONObject()
                if (core.optString("primary") != "divine") throw IllegalStateException("poe.ninja đổi đơn vị giá")
                core.optJSONObject("rates")?.optDouble("exalted", 0.0)?.takeIf { it > 0 }?.let { rate = it }
                val byId = HashMap<String, String>()
                o.optJSONArray("items")?.let { a ->
                    for (i in 0 until a.length()) a.getJSONObject(i).let { x ->
                        if (!x.isNull("name")) byId[x.getString("id")] = x.getString("name")
                    }
                }
                val ls = o.optJSONArray("lines") ?: continue
                for (i in 0 until ls.length()) {
                    val l = ls.getJSONObject(i)
                    val name = byId[l.optString("id")] ?: continue
                    val v = l.optDouble("primaryValue", 0.0)
                    if (v.isNaN() || v <= 0) continue
                    val vol = l.optDouble("volumePrimaryValue", 0.0).let { if (it.isNaN()) 0.0 else it }
                    val k = split(name)
                    if (k !in entries) entries[k] = Entry(name, v, vol)
                }
            }
            ex = rate
            names = (entries.keys.map { it.first } + known).toSortedSet().toTypedArray()
        }

        /** Tên (chữ cái thường) đã biết khớp với chữ OCR, null nếu không phải tên đồ theo lô. */
        fun resolve(text: String): String? {
            val n = split(text).first
            if (n.length < 4) return null
            return Fuzz.extractOne(n, names, CUTOFF)?.first
        }

        /** Giá của món tên [text]; [level]: cấp độ đọc ở dòng "Level: N" của tooltip khi tên không ghi. */
        fun find(text: String, level: Int? = null): Entry? {
            val n = resolve(text) ?: return null
            return entries[n to (split(text).second ?: level)] ?: entries[n to null]
        }

        /** Giá ngắn gọn: "2.4 div" / "4.6 ex" / "<0.01 ex". */
        fun money(div: Double): String {
            if (div >= DIV_FROM || ex <= 0) return "${PriceBox.fmtEach(div)} div"
            val v = div * ex
            return if (v >= 0.01) "${PriceBox.fmtEach(v)} ex" else "<0.01 ex"
        }

        /** Nội dung ô giá cạnh tooltip. */
        fun lines(e: Entry): List<String> {
            val each = money(e.div) + "/món"
            val out = arrayListOf(e.name.take(PriceBox.MAX_CHARS), if (each.startsWith("<")) each else "≈ $each")
            if (e.div >= DIV_FROM && e.div < EX_TO && ex > 0) out.add("Hoặc: ${PriceBox.fmtEach(e.div * ex)} ex/món")
            if (e.low) out.add("! Ít giao dịch, giá dễ sai")
            out.add("poe.ninja " + SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(at)))
            return out
        }
    }

    /** Bảng giá mới nhất đang có (null = chưa tải được lần nào). */
    @Volatile var cur: Table? = null
        private set
    @Volatile private var nextTry = 0L
    @Volatile private var loading = false

    private fun due() = System.currentTimeMillis() >= nextTry

    /** Tải lại nếu tới hạn (chờ mạng, gọi ở luồng nền). Trả bảng mới nhất đang có, null nếu chưa tải được lần nào. */
    @Synchronized fun load(): Table? {
        if (!due()) return cur
        val got = ArrayList<JSONObject>()
        var failed = 0
        try {
            val lg = URLEncoder.encode(league(), "UTF-8").replace("+", "%20")
            for (t in TYPES) {
                try {
                    val req = Request.Builder().url("$URL?league=$lg&type=$t").header("User-Agent", Trade.USER_AGENT)
                        .header("Accept", "application/json").build()
                    http.newCall(req).execute().use { r ->
                        if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
                        got.add(JSONObject(r.body?.string() ?: "{}"))
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "$t: ${e.message}")
                    if (++failed >= 2) break           // mạng hỏng: thôi, khỏi chờ hết 14 nhóm
                }
            }
            // thiếu nhóm mà đang có bảng cũ đủ hơn thì giữ bảng cũ
            if (got.isNotEmpty() && (failed == 0 || cur == null)) {
                val t = Table(got, known)
                if (t.entries.isNotEmpty() && t.ex > 0) cur = t else failed++
            }
        } catch (e: Exception) {
            Log.w(TAG, "load", e)
            failed++
        }
        nextTry = System.currentTimeMillis() + if (failed > 0 || got.isEmpty()) RETRY_MS else TTL_MS
        return cur
    }

    /** Nạp trước ở luồng riêng khi vừa mở túi đồ, để lúc rê vào món là có giá ngay. */
    fun prefetch() {
        if (loading || !due()) return
        loading = true
        Thread({ try { load() } finally { loading = false } }, "poetv-ninja").apply { isDaemon = true }.start()
    }

    /** Bảng giá để dùng ngay: có bảng (dù quá hạn, đang tải lại ở nền) thì dùng luôn, chưa có thì chờ tải. */
    fun table(): Table? = cur ?: load()

    companion object {
        private const val TAG = "PoeTvNinja"
        const val URL = "https://poe.ninja/poe2/api/economy/exchange/current/overview"
        val TYPES = listOf("Currency", "Fragments", "Abyss", "UncutGems", "LineageSupportGems", "Essences", "SoulCores",
            "Idols", "Runes", "Ritual", "Expedition", "Delirium", "Breach", "Verisium")
        const val TTL_MS = 1_800_000L        // nhớ bảng giá 30 phút
        const val RETRY_MS = 120_000L        // tải lỗi (hoặc thiếu nhóm): 2 phút sau mới thử lại
        const val CUTOFF = 88.0              // điểm khớp tên khi OCR sai vài chữ
        const val DIV_FROM = 0.1             // từ 0,1 Divine trở lên ghi bằng div, dưới mức đó ghi bằng ex
        const val EX_TO = 10.0               // dưới 10 Divine thì ghi thêm giá quy ra ex
        const val LOW_DIV = 10.0             // khớp dưới 10 div VÀ dưới 20 món: "ít giao dịch"
        const val LOW_UNITS = 20.0

        /** Đuôi "(Level 18)" của uncut gem, Thaumaturgic Flux; OCR hay đọc l/1/i lẫn nhau, mất dấu cách và dấu ngoặc. */
        private val LEVEL = Regex("[(\\[{]?\\s*[l1i|]eve[l1i|]\\s*:?\\s*([0-9lio|]{1,2})\\s*[)\\]}]?\\s*$", RegexOption.IGNORE_CASE)

        /** Chữ số bị OCR đọc thành chữ: l, i, | là 1; o là 0. */
        fun digits(s: String): Int? = s.lowercase().map { c -> when (c) { 'l', 'i', '|', '!' -> '1'; 'o' -> '0'; else -> c } }
            .joinToString("").toIntOrNull()

        /** Tên món → (chữ cái thường của tên, cấp độ nếu có): "Thaumaturgic Flux (Level 18)" → ("thaumaturgicflux", 18). */
        fun split(text: String): Pair<String, Int?> {
            val m = LEVEL.find(text) ?: return PoeData.letters(text) to null
            return PoeData.letters(text.substring(0, m.range.first)) to digits(m.groupValues[1])
        }
    }
}
