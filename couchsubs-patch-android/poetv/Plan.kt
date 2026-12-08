// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.poetv

import org.json.JSONObject

/**
 * Gợi ý giữ/bán tuần đầu PoE2 1.0 theo giá mùa 0.5.0 (Runes of Aldur, poe.ninja; Tuấn Anh chốt 08/12/2026, thử tới
 * 01/01/2027). Ngày tính theo đồng hồ điện thoại: league 1.0 mở 19:00 UTC 11/12/2026 (02:00 12/12 giờ VN) = ngày 1.
 * Ngoài ngày 1–21 thì tắt hẳn: đồ bán theo lô lại bỏ qua như cũ, ô giá không thêm dòng.
 *
 * Quy tắc (giá 0.5.0 nội suy theo ngày, so hôm nay với các ngày còn lại tới ngày 21):
 * tăng ≥30% → GIỮ n ngày (đang ở đáy và tăng ≥50% → MUA, giữ n ngày); giảm ≥30% rồi mới tăng ≥30% → BÁN, mua lại sau;
 * giảm ≥30% → BÁN NGAY; còn lại ĐI NGANG. Khối lượng ngày 7 dưới 10 div → "ít giao dịch".
 * Bản tham chiếu Python (tạo dữ liệu và ca kiểm thử): xem nguồn trong poe_tv/data/poe2/ke-hoach-0.5.0.json.
 */
object Plan {
    /** 2026-12-11T19:00:00Z */
    const val START_MS = 1_797_015_600_000L
    const val LAST_DAY = 21
    const val MIN_VOL = 10.0
    private const val DAY_MS = 86_400_000L
    /**
     * Giá 0.5.0 (Divine) ở các ngày [Table.days]; null = chưa có giá. [vol7]: khối lượng ngày 7 quy ra Divine.
     * [tradeTag]: mã trên sàn trao đổi (đồ bán theo lô; gem và vài món không có).
     */
    class Entry(val name: String, val prices: List<Double?>, val vol7: Double, val tradeTag: String?)

    class Table(val days: IntArray, val entries: Map<String, Entry>) {
        /** Món trong bảng: thử "tên (Level N)" khi tooltip có dòng Level (uncut gem, flux), rồi tên. */
        fun find(item: Item): Entry? {
            val n = item.title
            item.props["level"]?.firstOrNull()?.let { lv -> entries[key("$n (Level ${lv.toInt()})")]?.let { return it } }
            return entries[key(n)]
        }

        fun advice(e: Entry, day: Int) = advice(e, days, day)
    }

    /** Khóa tên: chữ thường và chữ số (khác PoeData.letters: giữ số để phân biệt level). */
    fun key(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s.lowercase()) if (c in 'a'..'z' || c in '0'..'9') sb.append(c)
        return sb.toString()
    }

    /** Đọc khối "plan" trong poe2.json: {"ngay": [...], "mon": [[khóa, tên, [giá...], khối lượng, mã sàn], ...]}. */
    fun parse(o: JSONObject?): Table? {
        if (o == null) return null
        val d = o.getJSONArray("ngay")
        val days = IntArray(d.length()) { d.getInt(it) }
        val rows = o.getJSONArray("mon")
        val map = HashMap<String, Entry>()
        for (i in 0 until rows.length()) {
            val r = rows.getJSONArray(i)
            val p = r.getJSONArray(2)
            map[r.getString(0)] = Entry(r.getString(1), (0 until p.length()).map { if (p.isNull(it)) null else p.getDouble(it) },
                r.getDouble(3), if (r.isNull(4)) null else r.getString(4))
        }
        return Table(days, map)
    }

    /** Ngày thứ mấy của league 1.0 (ngày 1 = 12/12 từ 02:00 giờ VN); trước khi mở là số ≤ 0. */
    fun day(nowMs: Long): Int = Math.floorDiv(nowMs - START_MS, DAY_MS).toInt() + 1

    fun active(day: Int) = day in 1..LAST_DAY

    /** Ngày [t] của league ra ngày tháng "d/m" (ngày 1 = 12/12/2026). */
    fun date(t: Int): String {
        val d = java.time.LocalDate.of(2026, 12, 11).plusDays(t.toLong())
        return "${d.dayOfMonth}/${d.monthValue}"
    }

    private fun rnd(x: Double) = Math.floor(x + 0.5).toLong()

    private fun priceAt(pts: List<Pair<Int, Double>>, d: Int): Double {
        if (d <= pts.first().first) return pts.first().second
        if (d >= pts.last().first) return pts.last().second
        for (i in 0 until pts.size - 1) {
            val (a, pa) = pts[i]
            val (b, pb) = pts[i + 1]
            if (d in a..b) return pa + (pb - pa) * (d - a) / (b - a)
        }
        return pts.last().second
    }

    /** 1–2 dòng gợi ý cho ngày [d] (mỗi dòng ≤ 30 ký tự). */
    fun advice(e: Entry, days: IntArray, d: Int): List<String> {
        val head = "Ngày $d/$LAST_DAY: "
        if (e.vol7 < MIN_VOL) return listOf(head + "0.5.0 ít giao dịch")
        if (d >= LAST_DAY) return listOf(head + "hết kế hoạch")
        val pts = days.indices.mapNotNull { i -> e.prices.getOrNull(i)?.takeIf { it > 0 }?.let { days[i] to it } }
        if (pts.isEmpty()) return listOf(head + "0.5.0 không có giá")
        val now = priceAt(pts, d)
        var bigT = d + 1
        var pT = priceAt(pts, bigT)
        var k = bigT
        var pk = pT
        for (t in d + 2..LAST_DAY) {
            val v = priceAt(pts, t)
            if (v > pT) { bigT = t; pT = v }
            if (v < pk) { k = t; pk = v }
        }
        val up = pT / now - 1
        val down = 1 - pk / now
        if (down >= 0.3 && k < bigT && up >= 0.3)
            return listOf(head + "BÁN, mua lại sau", "0.5.0: -${rnd(down * 100)}% tới ${date(k)}")
        if (up >= 0.3) {
            val allMin = (1..LAST_DAY).minOf { priceAt(pts, it) }
            val act = if (now <= 1.15 * allMin && up >= 0.5) "MUA, giữ" else "GIỮ"
            return listOf(head + "$act ${bigT - d} ngày", "0.5.0: bán ${date(bigT)} +${rnd(up * 100)}%")
        }
        if (down >= 0.3) return listOf(head + "BÁN NGAY", "0.5.0: -${rnd(down * 100)}% tới ${date(k)}")
        val ch = rnd((priceAt(pts, LAST_DAY) / now - 1) * 100)
        return listOf(head + "ĐI NGANG", "0.5.0: tới ${date(LAST_DAY)} ${if (ch >= 0) "+" else ""}$ch%")
    }
}
