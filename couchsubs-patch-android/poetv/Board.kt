// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.poetv

/**
 * Bảng "Runeshape Combinations" (PoE2 1.0, bàn rune Kalguur): mỗi dòng "1x <phần thưởng>" hoặc "Skill Level 20:
 * <skill>" → giá từng dòng (bản Kotlin của poe_tv/board.py). Đồ theo lô lấy giá poe.ninja; skill thì poe.ninja không có giá,
 * phải tra trang trade ([Skills]). Bảng không phải tooltip: tên món căn phải, có số lượng "1x" phía trước, phía trên là hàng ký hiệu
 * rune và một dải trống. Tooltip gem Kalguur cũng có nhãn này nhưng tên món căn giữa, số lượng ghi phía sau ("x3") → không nhận.
 */
object Board {
    const val LABEL = "runeshapecombinations"
    const val LABEL_MIN = 80.0       // điểm khớp nhãn (chữ viết tay, OCR hay sai 1–2 chữ)
    const val ALIGN = 0.015          // mép phải các dòng lệch nhau tối đa bấy nhiêu bề ngang màn hình
    const val MIN_NO_LABEL = 3       // không đọc được nhãn: cần ít nhất bấy nhiêu dòng "1x <tên đồ theo lô>" thẳng mép phải
    /** Ô giá một dòng chữ vừa khít dải trống (đo trên app TV 0.9.150: app TV tự nới thêm 0,004 mỗi phía). */
    const val BOX_H = 0.026
    const val BOX_CHAR = 0.0058
    /** Số lượng đứng trước tên: "1x", OCR hay ra "ix", "lx", "x". */
    private val COUNT = Regex("^\\s*([0-9il|!o]{0,3})\\s*[x×]\\s*(?=\\S)", RegexOption.IGNORE_CASE)

    /**
     * Dòng skill: "Skill Level 20: Rain of Blades"; OCR hay ra "2o", "20o", mất chữ đầu ("evel 2o:Explosive…"). Có dấu
     * ngoặc phía trước ("1x Thaumaturgic Flux (Level 18)") thì không phải.
     */
    private val SKILL = Regex("^[^()]{0,12}eve[l1i|]\\s*([0-9il|!o]{1,3})\\s*[:;.,]?\\s*(?=[a-z])", RegexOption.IGNORE_CASE)
    const val WAIT = "…"             // ô giá của skill đang chờ tra
    const val NONE = "0 tin"         // skill chưa ai bán

    /**
     * [name]: tên đã bỏ số lượng; [entry]: giá, null = không có. Dòng skill: [level] = cấp (0 = đồ theo lô), [key] = chữ
     * cái của tên (đã sửa lỗi OCR), [note] = chữ hiện thay giá khi chưa có giá ("…", "khóa 20:39").
     */
    class Row(val line: Line, val count: Int, val name: String, var entry: Ninja.Entry?,
              val level: Int = 0, val key: String = "", var note: String = "")

    /** Tên trong bảng viết hoa đầu từ. Tooltip và lịch sử bán của NPC ("FOR: 1X CHAOS ORB") viết hoa hết → không phải bảng. */
    fun mixedCase(name: String): Boolean = name.count { it.isLowerCase() } > name.count { it.isUpperCase() }

    /** "1x Rune of the Hunt" → (1, "Rune of the Hunt"); không có số lượng phía trước → null. */
    fun countOf(text: String): Pair<Int, String>? {
        val m = COUNT.find(text) ?: return null
        val name = text.substring(m.range.last + 1)
        return if (mixedCase(name)) maxOf(1, Ninja.digits(m.groupValues[1]) ?: 1) to name else null
    }

    /** "Skill Level 20: Rain of Blades" → (20, "Rain of Blades"); không phải dòng skill → null. */
    fun skillOf(text: String): Pair<Int, String>? {
        val m = SKILL.find(text) ?: return null
        val name = text.substring(m.range.last + 1)
        if (!mixedCase(name)) return null
        val lv = Ninja.digits(m.groupValues[1].take(2)) ?: 0        // "20o" → 20
        return if (lv > 0) lv to name else null
    }

    /** Dòng nhãn "Runeshape Combinations" (tiêu đề bảng), null nếu không thấy. */
    fun label(lines: List<Line>): Line? {
        var best: Line? = null
        var bestScore = 0.0
        val p = Fuzz.Pattern(LABEL)
        for (l in lines) {
            val s = p.ratio(PoeData.letters(l.text))
            if (s >= LABEL_MIN && (best == null || s > bestScore)) { best = l; bestScore = s }
        }
        return best
    }

    /** Có thể đang mở bảng không (chưa cần bảng giá): có dòng "1x …" hoặc dòng skill kèm nhãn, hoặc đủ nhiều dòng như vậy. */
    fun maybe(lines: List<Line>): Boolean {
        val n = lines.count { countOf(it.text) != null || skillOf(it.text) != null }
        return n >= MIN_NO_LABEL || (n >= 1 && label(lines) != null)
    }

    /** Các dòng phần thưởng của bảng, từ trên xuống; rỗng = không phải bảng. */
    fun find(lines: List<Line>, width: Int, table: Ninja.Table): List<Row> {
        val lb = label(lines)
        var counted = ArrayList<Row>()
        val plain = ArrayList<Row>()
        for (l in lines) {
            if (lb != null && (l.y0 <= lb.y0 || l.x1 <= lb.x1)) continue
            val sk = skillOf(l.text)
            if (sk != null) {
                // căn giữa dưới nhãn là danh sách trong tooltip gem, không phải bảng (bảng căn phải)
                val centred = lb != null && Math.abs(l.x0 + l.x1 - lb.x0 - lb.x1) / 2 <= ALIGN * width
                val key = if (centred) null else table.resolve(sk.second)
                if (key != null) counted.add(Row(l, 1, sk.second, null, sk.first, key))
                continue
            }
            val c = countOf(l.text)
            val (n, name) = c ?: (1 to l.text)
            if (!mixedCase(name) || table.resolve(name) == null) continue
            (if (c != null) counted else plain).add(Row(l, n, name, table.find(name)))
        }
        val need = if (lb != null) 1 else MIN_NO_LABEL
        if (counted.size < need) return emptyList()
        val right = TooltipFinder.median(counted.map { it.line.x1 })
        fun near(r: Row) = Math.abs(r.line.x1 - right) <= ALIGN * width
        counted = ArrayList(counted.filter { near(it) })
        if (counted.size < need) return emptyList()
        // dòng thẳng mép phải với bảng mà OCR mất chữ "1x" vẫn là một dòng phần thưởng
        return (counted + plain.filter { near(it) }).sortedBy { it.line.y0 }
    }

    /** Điền giá cho các dòng skill; [look]: xem [Skills.look]. */
    fun fill(rows: List<Row>, look: (String, Int) -> Skills.Look, table: Ninja.Table) {
        for (r in rows) if (r.level > 0) {
            val s = look(r.key, r.level)
            r.note = s.note
            r.entry = if (s.ex != null && s.ex > 0 && table.ex > 0)
                Ninja.Entry(r.name, s.ex / table.ex, if (s.low) 0.0 else Double.POSITIVE_INFINITY) else null
        }
    }

    /** Có dòng nào có giá hoặc đang chờ giá không (không có thì không coi là bảng cần hiện). */
    fun priced(rows: List<Row>) = rows.any { it.entry != null || it.note.isNotEmpty() }

    /**
     * Chữ ô giá từng dòng (null = không có giá, không vẽ): giá × số lượng, ★ dòng đắt nhất khi có từ 2 dòng có giá và không
     * còn skill nào chưa tra được giá, "?" khi món ít giao dịch (giá dễ sai).
     */
    fun texts(rows: List<Row>, table: Ninja.Table): List<String?> {
        val v = rows.map { r -> r.entry?.let { it.div * r.count } }
        val have = v.filterNotNull()
        val top = if (have.size >= 2 && rows.all { it.note.isEmpty() || it.note == NONE }) v.indexOf(have.maxOrNull()) else -1
        return v.mapIndexed { i, x ->
            if (x == null) rows[i].note.ifEmpty { null } else (if (i == top) "★ " else "") + table.money(x) + if (rows[i].entry!!.low) " ?" else ""
        }
    }

    /** Ô giá mỗi dòng nằm ở dải trống ngay trên tên món, thẳng mép phải với tên: [trái, trên, phải, dưới] 0–1. */
    fun place(rows: List<Row>, out: List<String?>, width: Int, height: Int): List<DoubleArray?> {
        if (rows.isEmpty()) return emptyList()
        val h = TooltipFinder.median(rows.map { it.line.h }) / height
        return rows.zip(out).map { (r, t) ->
            if (t == null) return@map null
            val w = t.length * BOX_CHAR + 0.004
            val right = r.line.x1 / width
            val cy = r.line.y0 / height - 1.15 * h
            doubleArrayOf(PriceBox.r4(maxOf(0.0, right - w)), PriceBox.r4(maxOf(0.0, cy - BOX_H / 2)), PriceBox.r4(right), PriceBox.r4(cy + BOX_H / 2))
        }
    }

    /** Vùng bảng để đọc lại khi đang hiện giá: từ nhãn (hoặc dòng đầu) xuống gần đáy màn hình, vì bảng có thể cuộn. */
    fun area(rows: List<Row>, lines: List<Line>, width: Int, height: Int): IntArray {
        val lb = label(lines)
        val x0 = minOf(rows.minOf { it.line.x0 }, lb?.x0 ?: Double.MAX_VALUE)
        val x1 = rows.maxOf { it.line.x1 }
        val h = TooltipFinder.median(rows.map { it.line.h })
        val y0 = lb?.y0 ?: (rows[0].line.y0 - 3 * h)
        return intArrayOf(maxOf(0, (x0 - 0.06 * width).toInt()), maxOf(0, (y0 - h).toInt()),
            minOf(width, (x1 + 0.02 * width).toInt()), (0.95 * height).toInt())
    }

    /** Hai lần đọc có phải cùng một bảng không (tên, số lượng, vị trí từng dòng; OCR lệch vài điểm ảnh thì vẫn là một). */
    fun same(a: List<Row>, b: List<Row>, height: Int): Boolean = a.size == b.size && a.zip(b).all { (p, q) ->
        p.key.ifEmpty { PoeData.letters(p.name) } == q.key.ifEmpty { PoeData.letters(q.name) } && p.count == q.count &&
            p.level == q.level && Math.abs(p.line.y0 - q.line.y0) < 0.008 * height
    }
}
