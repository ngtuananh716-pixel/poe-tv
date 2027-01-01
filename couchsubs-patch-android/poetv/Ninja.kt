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
 * lỗi mạng thì giữ bảng cũ, thử lại sau 2 phút. Trang trade hết lượt tra thì unique cũng lấy tạm giá ở đây ([UniqueTable],
 * chỉ tải khi cần).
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
        /** 1 Divine = bấy nhiêu Chaos. */
        val chaos: Double
        val entries = HashMap<Pair<String, Int?>, Entry>()
        private val names: Array<String>

        init {
            var rate = 0.0
            var rateChaos = 0.0
            for (o in responses) {
                rate(o, "exalted").takeIf { it > 0 }?.let { rate = it }
                rate(o, "chaos").takeIf { it > 0 }?.let { rateChaos = it }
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
            chaos = rateChaos
            names = (entries.keys.map { it.first } + known).toSortedSet().toTypedArray()
        }

        /** Giá 1 Exalted, Divine, Chaos tính bằng Exalted (để quy giá trên trang trade về một loại tiền). */
        fun rates(): Map<String, Double>? {
            if (ex <= 0) return null
            val r = linkedMapOf("exalted" to 1.0, "divine" to ex)
            if (chaos > 0) r["chaos"] = ex / chaos
            return r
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

        fun money(div: Double) = money(div, ex)

        /** Nội dung ô giá cạnh tooltip. */
        fun lines(e: Entry): List<String> {
            val out = arrayListOf(e.name.take(PriceBox.MAX_CHARS), about(money(e.div) + "/món"))
            if (e.div >= DIV_FROM && e.div < EX_TO && ex > 0) out.add("Hoặc: ${PriceBox.fmtEach(e.div * ex)} ex/món")
            if (e.low) out.add("! Ít giao dịch, giá dễ sai")
            out.add(stamp(at))
            return out
        }
    }

    /** Giá chung 1 unique tính bằng Divine; [listed]: số món đang bán. */
    class Unique(val name: String, val base: String, val div: Double, val listed: Int)

    /**
     * Giá unique PoE2: giá chung của món, không xét chỉ số roll. Cùng tên có thể có nhiều dòng theo base (bản
     * Runeforged / Runemastered, Grand Spectrum theo màu ngọc).
     */
    class UniqueTable(responses: List<JSONObject>, val at: Long = System.currentTimeMillis()) {
        val ex: Double
        val rows = HashMap<String, HashMap<String, Unique>>()       // chữ cái của tên → chữ cái của base → giá

        init {
            var rate = 0.0
            for (o in responses) {
                rate(o, "exalted").takeIf { it > 0 }?.let { rate = it }
                val ls = o.optJSONArray("lines") ?: continue
                for (i in 0 until ls.length()) {
                    val l = ls.getJSONObject(i)
                    if (l.isNull("name")) continue
                    val name = l.getString("name")
                    val base = if (l.isNull("baseType")) "" else l.getString("baseType")
                    val v = l.optDouble("primaryValue", 0.0)
                    if (name.isEmpty() || v.isNaN() || v <= 0) continue
                    val byBase = rows.getOrPut(PoeData.letters(name)) { HashMap() }
                    val b = PoeData.letters(base)
                    if (b !in byBase) byBase[b] = Unique(name, base, v, l.optInt("listingCount", 0))
                }
            }
            ex = rate
        }

        fun find(name: String, base: String?): Unique? {
            val byBase = rows[PoeData.letters(name)] ?: return null
            val b = PoeData.letters(base ?: "")
            byBase[b]?.let { return it }
            if (FORGED.containsMatchIn(b)) return null      // bản nâng bằng rune chưa ai bán: không lấy giá bản thường
            return byBase.filterKeys { !FORGED.containsMatchIn(it) }.values.singleOrNull()
        }

        /** Nội dung ô giá (chưa có dòng giờ mở khóa). */
        fun lines(title: String, e: Unique): List<String> {
            val out = arrayListOf(title, about(money(e.div, ex)))
            if (e.div >= DIV_FROM && e.div < EX_TO && ex > 0) out.add("Hoặc: ${PriceBox.fmtEach(e.div * ex)} ex")
            out.add("${e.listed}${if (e.listed >= MAX_LISTED) "+" else ""} món đang bán")
            if (e.listed < FEW_LISTED) out.add("! Ít món bán, giá dễ sai")
            out.add("! Giá chung, chưa xét chỉ số")
            out.add(stamp(at))
            return out
        }
    }

    /** Bảng giá mới nhất đang có (null = chưa tải được lần nào). */
    @Volatile var cur: Table? = null
        private set
    @Volatile private var nextTry = 0L
    @Volatile private var loading = false

    private fun due() = System.currentTimeMillis() >= nextTry

    /** Tải từng nhóm giá vào [got]. Trả số nhóm lỗi; 2 nhóm lỗi thì dừng, khỏi chờ hết các nhóm còn lại. */
    private fun fetch(url: String, types: List<String>, got: MutableList<JSONObject>): Int {
        val lg = URLEncoder.encode(league(), "UTF-8").replace("+", "%20")
        var failed = 0
        for (t in types) {
            try {
                val req = Request.Builder().url("$url?league=$lg&type=$t").header("User-Agent", Trade.USER_AGENT)
                    .header("Accept", "application/json").build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
                    got.add(JSONObject(r.body?.string() ?: "{}"))
                }
            } catch (e: Exception) {
                Log.w(TAG, "$t: ${e.message}")
                if (++failed >= 2) break
            }
        }
        return failed
    }

    /** Tải lại nếu tới hạn (chờ mạng, gọi ở luồng nền). Trả bảng mới nhất đang có, null nếu chưa tải được lần nào. */
    @Synchronized fun load(): Table? {
        if (!due()) return cur
        val got = ArrayList<JSONObject>()
        var failed = 0
        try {
            failed = fetch(URL, TYPES, got)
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

    private val uniqueLock = Any()
    private var uniqueCur: UniqueTable? = null
    private var uniqueNext = 0L

    /** Bảng giá unique, chỉ tải khi trade hết lượt (6 nhóm ≈ 800 món), nhớ 30 phút. null nếu chưa tải được lần nào. */
    fun uniques(): UniqueTable? = synchronized(uniqueLock) {
        if (System.currentTimeMillis() < uniqueNext) return uniqueCur
        val got = ArrayList<JSONObject>()
        var failed = 0
        try {
            failed = fetch(UNIQUE_URL, UNIQUE_TYPES, got)
            if (got.isNotEmpty() && (failed == 0 || uniqueCur == null)) {
                val t = UniqueTable(got)
                if (t.rows.isNotEmpty() && t.ex > 0) uniqueCur = t else failed++
            }
        } catch (e: Exception) {
            Log.w(TAG, "uniques", e)
            failed++
        }
        uniqueNext = System.currentTimeMillis() + if (failed > 0 || got.isEmpty()) RETRY_MS else TTL_MS
        uniqueCur
    }

    companion object {
        private const val TAG = "PoeTvNinja"
        const val URL = "https://poe.ninja/poe2/api/economy/exchange/current/overview"
        val TYPES = listOf("Currency", "Fragments", "Abyss", "UncutGems", "LineageSupportGems", "Essences", "SoulCores",
            "Idols", "Runes", "Ritual", "Expedition", "Delirium", "Breach", "Verisium")
        const val UNIQUE_URL = "https://poe.ninja/poe2/api/economy/stash/current/item/overview"
        val UNIQUE_TYPES = listOf("UniqueWeapons", "UniqueArmours", "UniqueAccessories", "UniqueFlasks", "UniqueCharms",
            "UniqueJewels")
        const val TTL_MS = 1_800_000L        // nhớ bảng giá 30 phút
        const val RETRY_MS = 120_000L        // tải lỗi (hoặc thiếu nhóm): 2 phút sau mới thử lại
        const val CUTOFF = 88.0              // điểm khớp tên khi OCR sai vài chữ
        const val DIV_FROM = 0.1             // từ 0,1 Divine trở lên ghi bằng div, dưới mức đó ghi bằng ex
        const val EX_TO = 10.0               // dưới 10 Divine thì ghi thêm giá quy ra ex
        const val LOW_DIV = 10.0             // khớp dưới 10 div VÀ dưới 20 món: "ít giao dịch"
        const val LOW_UNITS = 20.0
        const val FEW_LISTED = 10            // unique có dưới bấy nhiêu món đang bán: giá dễ sai
        const val MAX_LISTED = 10_000        // poe.ninja chỉ đếm tới đây

        /** Base đã nâng bằng rune (chữ cái thường): giá khác hẳn base thường. */
        private val FORGED = Regex("^rune(forged|mastered)")

        /** 1 Divine = bấy nhiêu Exalted hoặc Chaos (0 = không ghi) trong một phản hồi của poe.ninja. */
        private fun rate(o: JSONObject, currency: String): Double {
            val core = o.optJSONObject("core") ?: JSONObject()
            if (core.optString("primary") != "divine") throw IllegalStateException("poe.ninja đổi đơn vị giá")
            return core.optJSONObject("rates")?.optDouble(currency, 0.0)?.takeIf { !it.isNaN() } ?: 0.0
        }

        /** Giá ngắn gọn: "2.4 div" / "4.6 ex" / "<0.01 ex"; [ex]: 1 Divine = bấy nhiêu Exalted. */
        fun money(div: Double, ex: Double): String {
            if (div >= DIV_FROM || ex <= 0) return "${PriceBox.fmtEach(div)} div"
            val v = div * ex
            return if (v >= 0.01) "${PriceBox.fmtEach(v)} ex" else "<0.01 ex"
        }

        private fun about(price: String) = if (price.startsWith("<")) price else "≈ $price"

        private fun stamp(at: Long) = "poe.ninja " + SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(at))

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
