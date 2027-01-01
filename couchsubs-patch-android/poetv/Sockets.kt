// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.poetv

/**
 * Đếm lỗ rune trống của món đang chọn (PoE2), bản Kotlin của poe_tv/sockets.py. Tooltip không ghi số lỗ; game chỉ vẽ lỗ
 * đè lên hình món trong ô đồ: mỗi lỗ là một vòng kim loại sáng quanh lòng tối.
 *
 * Cách nhận: món w×h ô chiếm một khung viền vàng nhạt, sáng, cao h ô; cụm lỗ luôn nằm giữa khung theo bố cục cố định
 * ([LAYOUT]). Phải thấy đủ hai cạnh đứng của khung VÀ mọi lỗ của một bố cục thì mới tính, nên đồ đang mặc, nút bấm, hoa
 * văn tròn quanh đó không bị đếm nhầm. Chỉ dùng độ sáng, tính bằng số nguyên trên ảnh thu nhỏ để hai bản ra y hệt.
 */
object Sockets {
    /** Cạnh một ô đồ / chiều cao màn hình (52,6 điểm ở 1080p; túi đồ và kho bằng nhau). */
    private const val CELL = 0.0487
    /** Thu nhỏ để một ô còn bấy nhiêu điểm ảnh. */
    private const val SMALL = 26
    /** Cửa sổ Remote Play có thể dư viền, nên thử ô lệch vài %. */
    private val SIZES = doubleArrayOf(26.0, 25.25, 26.75, 24.5, 27.5)
    /** Tâm các lỗ so với tâm món (ngang, dọc), tính bằng ô; khóa: (món rộng 1 ô?, số lỗ). */
    private val LAYOUT: Map<Pair<Boolean, Int>, List<Pair<Double, Double>>> = mapOf(
        (false to 1) to listOf(0.0 to 0.0), (false to 2) to listOf(-.5 to 0.0, .5 to 0.0),
        (false to 3) to listOf(-.5 to -.5, .5 to -.5, .5 to .5), (false to 4) to listOf(-.5 to -.5, .5 to -.5, .5 to .5, -.5 to .5),
        (true to 1) to listOf(0.0 to 0.0), (true to 2) to listOf(0.0 to -.5, 0.0 to .5),
        (true to 3) to listOf(0.0 to -1.0, 0.0 to 0.0, 0.0 to 1.0),
    )
    /** Loại đồ → (rộng, cao) tính bằng ô (Wand có 2 cỡ); loại không có ở đây thì không gắn rune được. */
    private val GRID: Map<String, List<Pair<Int, Int>>> = mapOf(
        "Crossbow" to listOf(2 to 4), "Bow" to listOf(2 to 4), "Warstaff" to listOf(2 to 4), "Staff" to listOf(1 to 4),
        "Spear" to listOf(1 to 4), "Two Hand Sword" to listOf(2 to 4), "Two Hand Axe" to listOf(2 to 4),
        "Two Hand Mace" to listOf(2 to 4), "Talisman" to listOf(2 to 2), "One Hand Sword" to listOf(2 to 3),
        "One Hand Axe" to listOf(2 to 3), "One Hand Mace" to listOf(2 to 3), "Flail" to listOf(2 to 3),
        "Dagger" to listOf(1 to 3), "Wand" to listOf(1 to 3, 2 to 3), "Sceptre" to listOf(2 to 3),
        "Body Armour" to listOf(2 to 3), "Helmet" to listOf(2 to 2), "Gloves" to listOf(2 to 2), "Boots" to listOf(2 to 2),
        "Shield" to listOf(2 to 4), "Targe" to listOf(2 to 3), "CrestShield" to listOf(2 to 3), "Buckler" to listOf(2 to 2),
        "Focus" to listOf(2 to 3),
    )
    /** Đồ trắng thường có tối đa 2 lỗ ở các loại này, 1 lỗ ở loại khác; "Exceptional" được thêm 1. */
    private val TWO = setOf("Crossbow", "Bow", "Warstaff", "Staff", "Two Hand Sword", "Two Hand Axe", "Two Hand Mace", "Talisman",
        "Body Armour")
    /** "Exceptional" mà quality không quá mức này thì chắc chắn là dư lỗ. */
    private const val NORMAL_QUALITY = 20
    /** Viền khung sáng hơn mức này; mỗi cạnh đứng phải sáng ít nhất [EDGE_PART] chiều cao. */
    private const val EDGE = 150
    private const val EDGE_PART = 0.8
    /** Lòng lỗ tối hơn [DARK]; vòng kim loại sáng hơn lòng lỗ ít nhất [RING]. */
    private const val DARK = 70
    private const val RING = 30
    /** Bán kính vòng kim loại, tính bằng ô. */
    private val RING_R = doubleArrayOf(0.31, 0.345, 0.38, 0.415)
    private const val SIDES = 16
    /** Bỏ qua bấy nhiêu hướng mờ nhất trong 16 hướng (hình món che). */
    private const val LOOSE = 3
    /** Tâm lỗ được lệch bấy nhiêu điểm ảnh nhỏ. */
    private const val NEAR = 3

    private fun r(v: Double) = Math.floor(v + 0.5).toInt()

    /** Vùng của ảnh độ sáng, thu nhỏ bằng trung bình từng ô. */
    private class Small(gray: ByteArray, W: Int, x0: Int, y0: Int, x1: Int, y1: Int, f: Double) {
        val w = ((x1 - x0) / f).toInt()
        val h = ((y1 - y0) / f).toInt()
        val px = IntArray(w * h)

        init {
            for (y in 0 until h) {
                val ya = (y * f).toInt()
                val yb = maxOf(ya + 1, ((y + 1) * f).toInt())
                for (x in 0 until w) {
                    val xa = (x * f).toInt()
                    val xb = maxOf(xa + 1, ((x + 1) * f).toInt())
                    var s = 0
                    for (yy in ya until yb) {
                        val row = (y0 + yy) * W + x0
                        for (xx in xa until xb) s += gray[row + xx].toInt() and 0xff
                    }
                    px[y * w + x] = s / ((yb - ya) * (xb - xa))
                }
            }
        }
    }

    /** Tìm lỗ với ô cạnh [c] điểm ảnh nhỏ; chỉ xét những điểm được hỏi, nhớ lại kết quả. */
    private class Rings(private val s: Small, c: Double) {
        private val m = r(RING_R.last() * c) + 1
        private val inner: IntArray
        private val ring: Array<IntArray>
        private val seen = ByteArray(s.w * s.h)          // 0 chưa xét, 1 không phải, 2 là tâm lỗ

        init {
            fun at(rad: Double, k: Int): Int {
                val a = 2 * Math.PI * k / SIDES
                return r(rad * c * Math.sin(a)) * s.w + r(rad * c * Math.cos(a))
            }
            val inn = arrayListOf(0)
            for (rad in doubleArrayOf(0.1, 0.2)) for (k in 0 until SIDES step 2) inn.add(at(rad, k))
            inner = inn.toIntArray()
            ring = Array(SIDES) { k -> IntArray(RING_R.size) { i -> at(RING_R[i], k) } }
        }

        private fun hole(x: Int, y: Int): Boolean {
            if (x < m || y < m || x >= s.w - m || y >= s.h - m) return false
            val p = y * s.w + x
            if (seen[p] == 0.toByte()) seen[p] = if (test(p)) 2 else 1
            return seen[p] == 2.toByte()
        }

        private fun test(p: Int): Boolean {
            var dark = 0
            for (d in inner) dark = maxOf(dark, s.px[p + d])
            if (dark >= DARK) return false
            var dim = 0                                  // số hướng vòng không đủ sáng
            for (side in ring) if (side.maxOf { d -> s.px[p + d] } - dark < RING && ++dim > LOOSE) return false
            return true
        }

        /** Có lỗ nào tâm cách (x, y) không quá [NEAR] không. */
        fun near(x: Int, y: Int): Boolean {
            if (x >= s.w || y >= s.h) return false
            for (yy in y - NEAR..y + NEAR) for (xx in x - NEAR..x + NEAR) if (hole(xx, yy)) return true
            return false
        }
    }

    /** Số lỗ trống của món [w]×[h] ô đang chọn, tìm quanh tooltip [box]; null = không thấy. */
    fun count(gray: ByteArray, W: Int, H: Int, box: IntArray, w: Int, h: Int): Int? {
        val f = H * CELL / SMALL
        if (f < 0.5 || w > 2) return null
        val px = ((w + 1) * H * CELL).toInt()
        val py = ((h + 1) * H * CELL).toInt()
        val s = Small(gray, W, maxOf(0, box[0] - px), maxOf(0, box[1] - py), minOf(W, box[2] + px), minOf(H, box[3] + py), f)
        // cum[y, x]: số điểm sáng từ dòng 0 tới trước dòng y ở cột x (cạnh khung lệch 1 điểm vẫn tính)
        val cum = IntArray((s.h + 1) * s.w)
        for (y in 0 until s.h) for (x in 0 until s.w) {
            val p = y * s.w + x
            val lit = s.px[p] >= EDGE || (x > 0 && x < s.w - 1 && (s.px[p - 1] >= EDGE || s.px[p + 1] >= EDGE))
            cum[p + s.w] = cum[p] + if (lit) 1 else 0
        }
        for (c in SIZES) {
            val fw = r(w * c)
            val fh = r(h * c)
            if (fw >= s.w || fh > s.h) continue
            val need = Math.ceil(EDGE_PART * fh).toInt()
            val at = ArrayList<Pair<Int, Int>>()         // góc trên trái của các khung có đủ hai cạnh đứng
            for (y in 0..s.h - fh) for (x in 0 until s.w - fw) {
                val a = y * s.w + x
                val b = a + fh * s.w
                if (cum[b] - cum[a] >= need && cum[b + fw] - cum[a + fw] >= need) at.add(x to y)
            }
            if (at.isEmpty()) continue
            val rings = Rings(s, c)
            for (n in 4 downTo 1) {
                val lay = LAYOUT[(w == 1) to n] ?: continue
                if (at.any { (x, y) -> lay.all { (dx, dy) -> rings.near(x + r(fw / 2.0 + dx * c), y + r(fh / 2.0 + dy * c)) } }) return n
            }
        }
        return null
    }

    /** Số lỗ rune của đồ trắng [it]: đếm trên hình; không thấy thì suy từ chữ "Exceptional"; null = không biết. */
    fun of(it: Item, gray: ByteArray, W: Int, H: Int, box: IntArray): Int? {
        val grid = GRID[it.category] ?: return null
        if (!it.white) return null
        val n = grid.firstNotNullOfOrNull { (w, h) -> count(gray, W, H, box, w, h) }
        if (it.exceptional && (it.props["quality"]?.firstOrNull() ?: 0.0) <= NORMAL_QUALITY)
            return maxOf(n ?: 0, if (it.category in TWO) 3 else 2)
        return n
    }
}
