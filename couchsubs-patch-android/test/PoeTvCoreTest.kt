// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.poetv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * So bản Kotlin với lõi Python: fixture.json (tools/android_fixture.py) ghi dòng OCR của 3 ảnh tooltip thật cùng kết quả
 * của poe_tv (tìm tooltip, phân tích, bộ lọc trade), và kết quả khớp tên món/mod (kể cả chữ OCR sai).
 */
class PoeTvCoreTest {
    private val fixture = JSONObject(javaClass.classLoader!!.getResource("poetv/fixture.json")!!.readText())
    private val data = HashMap<String, PoeData>()
    private fun data(game: String) = data.getOrPut(game) { PoeData(File("src/main/assets/poetv/$game.json").readText()) }

    private fun str(o: JSONObject, k: String): String? = if (o.isNull(k)) null else o.getString(k)

    @Test fun fuzzMatchesRapidfuzz() {
        assertEquals(100.0, Fuzz.ratio("abc", "abc"), 1e-9)
        assertEquals(200.0 * 8 / 17, Fuzz.ratio("heavybel", "heavybelt"), 1e-9)
        // chuỗi dài hơn 64 ký tự (nhiều khối bit)
        val a = "#toleveloflallcoldspellskillgemsandsomeverylongtextthatgoesbeyondsixtyfourcharacters"
        val b = a.replace("cold", "fire").drop(3)
        val lcs = naiveLcs(a, b)
        assertEquals(lcs, Fuzz.Pattern(a).lcs(b))
        assertEquals(lcs, Fuzz.Pattern(b).lcs(a))
    }

    private fun naiveLcs(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = if (a[i - 1] == b[j - 1]) d[i - 1][j - 1] + 1 else maxOf(d[i - 1][j], d[i][j - 1])
        return d[a.length][b.length]
    }

    @Test fun ritualWindowOpensGate() {
        // dòng OCR thật của cửa sổ Ritual (ảnh bản PC): đáy có dấu hiệu yếu, dải trên có tiêu đề "FAVOURS"
        for (bottom in listOf(listOf("OFFERTRIBUTETOTHEKING", "866"), listOf("CANCEL", "0 Rituals Remaining"))) {
            val l = bottom.map { Line(it, 0.0, 0.0, 10.0, 10.0) }
            assertTrue(TooltipFinder.inventoryMarks(l).isEmpty())
            assertTrue(TooltipFinder.weakHint(l))
        }
        assertEquals(listOf("FAVOURS"), TooltipFinder.titleMarks(listOf(Line("FAVOURS", 0.0, 0.0, 10.0, 10.0))))
    }

    @Test fun misreadHintsOpenGate() {
        for (t in listOf("lnspect Runes", "Inspect Runes", "Edit Scarch", "EditSearch"))
            assertEquals(listOf(t), TooltipFinder.inventoryMarks(listOf(Line(t, 100.0, 1000.0, 300.0, 1030.0))))
    }

    @Test fun unreadTooltipRetriesThenGivesUp() {
        val r = TooltipFinder.Retries()
        val hat = listOf("CORPSE BROW", "ANCESTRAL TIARA")
        assertTrue(r.again(hat, 1000))
        assertTrue(r.again(listOf("C0RPSE BRCW", "ANCESTRAL TIARA"), 2000))      // OCR sai vài chữ vẫn là món đó
        assertFalse(r.again(hat, 3000))
        assertTrue(r.again(hat, 4000))                                           // đã báo rồi thì đếm lại từ đầu
        assertTrue(r.again(listOf("DOOM LOOP", "RUBY RING"), 5000))              // món khác
        assertTrue(r.again(listOf("DOOM LOOP", "RUBY RING"), 40_000))            // lâu quá: đếm lại
        // 70% chiều cao kể từ tiêu đề, không ra ngoài khung hình
        assertEquals(listOf(633, 189, 1286, 945), TooltipFinder.wideCrop(intArrayOf(816, 189, 1104, 276), 1920, 1080).toList())
        assertEquals(listOf(1473, 600, 1920, 1080), TooltipFinder.wideCrop(intArrayOf(1700, 600, 1900, 700), 1920, 1080).toList())
    }

    @Test fun gameplayHintsDoNotOpenGate() {
        val l = listOf(Line("X Pick Up", 0.0, 0.0, 10.0, 10.0), Line("Toggle Chat", 0.0, 0.0, 10.0, 10.0))
        assertTrue(TooltipFinder.inventoryMarks(l).isEmpty())
    }

    @Test fun names() {
        val d = data("poe1")
        val names = fixture.getJSONArray("names")
        for (i in 0 until names.length()) {
            val n = names.getJSONObject(i)
            val t = n.getString("text")
            assertEquals(t, str(n, "base_in"), d.findBaseIn(t)?.name)
            if (n.optBoolean("only_in")) continue
            assertEquals(t, str(n, "base"), d.findBase(t)?.name)
            assertEquals(t, str(n, "unique"), d.findUnique(t)?.name)
            assertEquals(t, str(n, "other"), d.findOther(t)?.name)
            assertEquals(t, str(n, "gem"), d.findGem(t))
        }
    }

    @Test fun mods() {
        val mods = fixture.getJSONArray("mods")
        for (i in 0 until mods.length()) {
            val m = mods.getJSONObject(i)
            val line = m.getString("line")
            assertEquals(line, m.getString("clean"), Parse.cleanNumbers(line))
            if (m.has("sure")) assertEquals(line, m.getBoolean("sure"), Parse.readNumbers(line).second)
            val (sm, score) = data(m.getString("game")).matchMod(m.getString("clean"), str(m, "cat"))
            assertEquals(line, str(m, "ref"), sm?.ref)
            assertEquals(line, m.getDouble("score"), score, 1e-6)
            if (sm != null) {
                assertEquals(line, m.getInt("n"), sm.nValues)
                assertEquals(line, str(m, "eid"), sm.explicitId)
            }
        }
    }

    private fun labelsOf(o: JSONObject) = FilterLabels(
        o.getJSONArray("req").toList().map { it as String }, o.getJSONArray("count").toList().map { it as String },
        o.getInt("need"), o.getInt("of"),
    )

    private fun numOrNull(o: JSONObject, k: String): Double? = if (o.isNull(k)) null else o.getDouble(k)

    /** Bảng chọn dòng và bộ lọc dựng từ lựa chọn: so với pick.py. */
    private fun checkPicks(name: String, game: String, it: Item, picks: JSONArray) {
        for (pi in 0 until picks.length()) {
            val pc = picks.getJSONObject(pi)
            val md = pc.getJSONObject("mode")
            val strict = md.getBoolean("strict")
            val byBase = md.getBoolean("by_base")
            val allLines = md.getBoolean("all_lines")
            val (qa, _) = Query.build(it, "securable", game, strict, byBase, allLines)
            val pn = Pick.panel(it, game, strict, byBase, allLines, qa)
            assertNotNull("$name pick $pi", pn)
            pn!!
            val rows = pc.getJSONArray("rows")
            assertEquals("$name pick $pi rows", rows.length(), pn.rows.size)
            for (j in 0 until rows.length()) {
                val r = rows.getJSONObject(j)
                val k = pn.rows[j]
                val at = "$name pick $pi row $j"
                assertEquals(at, r.getString("key"), k.key)
                assertEquals(at, r.getString("section"), k.section)
                assertEquals(at, r.getString("text"), k.text)
                assertEquals(at, r.getBoolean("on"), k.on)
                assertEquals(at, r.getBoolean("enabled"), k.enabled)
                assertEquals(at, str(r, "tag"), k.tag)
                assertEquals(at, numOrNull(r, "show_min"), Pick.showMin(pn, k)?.toDouble())
            }
            assertEquals("$name pick $pi slots", pc.getInt("slots"), pn.slots)
            assertEquals("$name pick $pi n", pc.getInt("n_explicit"), pn.nExplicit)
            assertEquals("$name pick $pi need", pc.getInt("need"), pn.need)
            assertEquals("$name pick $pi m0", pc.getInt("m0"), pn.m0)
            val builds = pc.getJSONArray("builds")
            for (bi in 0 until builds.length()) {
                val b = builds.getJSONObject(bi)
                val s = b.getJSONObject("sel")
                val on = s.getJSONObject("on").let { o -> o.keySet().associateWith { k -> o.getBoolean(k) } }
                val ed = s.getJSONObject("edit").let { o -> o.keySet().associateWith { k -> o.getDouble(k) } }
                val sel = PickSel(on, ed, if (s.isNull("need")) null else s.getInt("need"))
                val (q, summ) = Pick.build(it, pn, sel)
                val at = "$name pick $pi build $bi"
                assertTrue("$at\n${b.getJSONObject("query")}\n$q", b.getJSONObject("query").similar(q))
                val es = b.getJSONObject("summary")
                assertEquals(at, es.getJSONArray("req").toList(), summ.req)
                assertEquals(at, es.getJSONArray("stats").toList(), summ.stats)
                assertEquals(at, es.getInt("need"), summ.need)
                assertEquals(at, es.getInt("of"), summ.of)
            }
        }
    }

    /** Món dựng sẵn dòng: cluster jewel (enchant, notable, dòng phụ), jewel không có dòng chính (lọc mọi dòng có số). */
    @Test fun parseCasesMatchPython() {
        val cases = fixture.getJSONArray("parse_cases")
        assertTrue(cases.length() >= 2)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val game = c.getString("game")
            val header = c.getJSONArray("header").toList().map { it as String }
            val ls = c.getJSONArray("lines")
            val lines = (0 until ls.length()).map { j ->
                val l = ls.getJSONObject(j)
                Line(l.getString("text"), l.getDouble("x0"), l.getDouble("y0"), l.getDouble("x1"), l.getDouble("y1"))
            }
            val it = Parse.parse(header, lines, data(game))
            val e = c.getJSONObject("expect")
            assertEquals("$name rarity", e.getString("rarity"), it.rarity)
            assertEquals("$name base", e.getString("base"), it.base)
            assertEquals("$name category", str(e, "category"), it.category)
            val mods = e.getJSONArray("mods")
            assertEquals("$name mods", mods.length(), it.mods.size)
            for (j in 0 until mods.length()) {
                val m = mods.getJSONObject(j)
                assertEquals("$name mod $j", m.getString("ref"), it.mods[j].ref)
                assertEquals("$name mod $j kind", m.getString("kind"), it.mods[j].kind)
                assertEquals("$name mod $j values", m.getJSONArray("values").toList().map { (it as Number).toDouble() }, it.mods[j].values)
            }
            val (q, notes) = Query.build(it, "securable", game)
            assertTrue("$name query\n${e.getJSONObject("query")}\n$q", e.getJSONObject("query").similar(q))
            assertEquals("$name notes", e.getJSONArray("notes").toList(), notes)
            assertEquals("$name note lines", e.getJSONArray("note_lines").toList(), PriceBox.noteLines(notes))
            val labels = Query.labels(q, it)
            assertEquals("$name labels", labelsOf(e.getJSONObject("labels")), labels)
            assertEquals("$name filter lines", e.getJSONArray("filter_lines").toList(), PriceBox.filterLines(labels))
            val (qa, _) = Query.build(it, "securable", game, allLines = true)
            assertTrue("$name query all\n${e.getJSONObject("query_all")}\n$qa", e.getJSONObject("query_all").similar(qa))
            assertEquals("$name filter lines all", e.getJSONArray("filter_lines_all").toList(), PriceBox.filterLines(Query.labels(qa, it)))
            checkPicks(name, game, it, e.getJSONArray("picks"))
        }
    }

    /** Ô giá: Min, giá ước tính (khoảng), độ tin cậy, số món, các dòng lọc, lưu ý — so với bản Python. */
    @Test fun priceBoxMatchesPython() {
        val cases = fixture.getJSONArray("price_cases")
        assertTrue(cases.length() >= 5)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val ls = c.getJSONArray("listings")
            val listings = (0 until ls.length()).map { j ->
                val l = ls.getJSONObject(j)
                PriceBox.Listing(l.getDouble("amount"), l.getString("currency"))
            }
            val notes = c.getJSONArray("notes").toList().map { it as String }
            val lab = if (c.isNull("labels")) null else labelsOf(c.getJSONObject("labels"))
            val rates = if (c.isNull("rates")) null else c.getJSONObject("rates").let { r ->
                r.keySet().associateWith { k -> r.getDouble(k) }
            }
            val title = c.getString("title")
            assertEquals("price case $i $title", c.getJSONArray("lines").toList(),
                PriceBox.priceLines(title, c.getInt("total"), listings, notes, lab, rates, c.getString("game")))
        }
        assertEquals("12", PriceBox.fmtEach(12.5))
        assertEquals("14", PriceBox.fmtEach(13.5))
        assertEquals("2.5", PriceBox.fmtEach(2.5))
        assertEquals("0.5", PriceBox.fmtEach(0.5))
    }

    @Test fun tooltipsParseAndQuery() {
        val cases = fixture.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val game = c.optString("game", "poe1")
            val d = data(game)
            val ls = c.getJSONArray("lines")
            val lines = (0 until ls.length()).map { j ->
                val l = ls.getJSONObject(j)
                Line(l.getString("text"), l.getDouble("x0"), l.getDouble("y0"), l.getDouble("x1"), l.getDouble("y1"))
            }
            // cổng túi đồ: chữ gợi ý nút trong dải đáy màn hình (PoE1 và PoE2)
            val strip = lines.filter { it.y0 >= TooltipFinder.UI_STRIP * c.getInt("height") }
            assertEquals("$name marks", c.getJSONArray("marks").toList(), TooltipFinder.inventoryMarks(strip))
            assertEquals("$name weak", c.getBoolean("weak"), TooltipFinder.weakHint(strip))
            val top = lines.filter { it.y1 <= TooltipFinder.TITLE_STRIP * c.getInt("height") }
            assertEquals("$name titles", c.getJSONArray("titles").toList(), TooltipFinder.titleMarks(top))
            assertTrue("$name gate", TooltipFinder.inventoryMarks(strip).isNotEmpty() ||
                (TooltipFinder.weakHint(strip) && TooltipFinder.titleMarks(top).isNotEmpty()))
            val tt = TooltipFinder.find(lines, c.getInt("width"), c.getInt("height"), d)
            val e = c.optJSONObject("expect")
            if (e == null) { assertEquals(name, null, tt); continue }
            assertNotNull(name, tt)
            tt!!
            assertEquals(name, e.getJSONArray("box").toString(), JSONArray(tt.box.toList()).toString())
            assertEquals(name, e.getJSONArray("header").toString(), JSONArray(tt.header).toString())
            val it = Parse.parse(tt.header, tt.lines, d)
            assertEquals(name, e.getString("rarity"), it.rarity)
            assertEquals(name, e.getString("name"), it.name)
            assertEquals(name, e.getString("base"), it.base)
            assertEquals(name, str(e, "category"), it.category)
            assertEquals(name, e.getString("title"), it.title)
            val em = e.getJSONArray("mods")
            assertEquals(name, em.length(), it.mods.size)
            for (j in 0 until em.length()) {
                val m = em.getJSONObject(j)
                assertEquals("$name mod $j", m.getString("ref"), it.mods[j].ref)
                assertEquals("$name mod $j", m.getString("kind"), it.mods[j].kind)
                assertEquals("$name mod $j", m.getJSONArray("values").toList().map { (it as Number).toDouble() }, it.mods[j].values)
            }
            assertEquals("$name unread", e.getBoolean("unread"), it.unread)
            val props = e.getJSONObject("props")
            assertEquals(name, props.keySet(), it.props.keys)
            for (k in props.keySet())
                assertEquals("$name $k", props.getJSONArray(k).toList().map { (it as Number).toDouble() }, it.props[k])
            val (w, h) = c.getInt("width") to c.getInt("height")
            it.sockets = Sockets.of(it, ByteArray(w * h), w, h, tt.box)
            assertEquals("$name sockets", if (e.isNull("sockets")) null else e.getInt("sockets"), it.sockets)
            val (q, notes) = Query.build(it, "securable", game)
            assertTrue("$name query\n${e.getJSONObject("query")}\n$q", e.getJSONObject("query").similar(q))
            assertEquals(name, e.getJSONArray("notes").toList(), notes)
            val labels = Query.labels(q, it)
            assertEquals("$name labels", labelsOf(e.getJSONObject("labels")), labels)
            assertEquals("$name filter lines", e.getJSONArray("filter_lines").toList(), PriceBox.filterLines(labels))
            // Dòng: TẤT CẢ (nhóm đếm cần đủ hết) và Lọc CHẶT + ĐÚNG BASE
            val (qa, _) = Query.build(it, "securable", game, allLines = true)
            assertTrue("$name query all\n${e.getJSONObject("query_all")}\n$qa", e.getJSONObject("query_all").similar(qa))
            val la = Query.labels(qa, it)
            assertEquals("$name labels all", labelsOf(e.getJSONObject("labels_all")), la)
            assertEquals("$name filter lines all", e.getJSONArray("filter_lines_all").toList(), PriceBox.filterLines(la))
            val (qs, _) = Query.build(it, "securable", game, strict = true, byBase = true)
            assertTrue("$name query strict base\n${e.getJSONObject("query_strict_base")}\n$qs",
                e.getJSONObject("query_strict_base").similar(qs))
            checkPicks(name, game, it, e.optJSONArray("picks") ?: JSONArray())
            val box = PriceBox.place(tt.box, c.getInt("width"), c.getInt("height"), 3)
            assertTrue(name, box[2] <= 1.0 && box[0] >= 0.0)
        }
    }

    private fun linesOf(c: JSONObject): List<Line> = c.getJSONArray("lines").let { ls ->
        (0 until ls.length()).map { j ->
            val l = ls.getJSONObject(j)
            Line(l.getString("text"), l.getDouble("x0"), l.getDouble("y0"), l.getDouble("x1"), l.getDouble("y1"))
        }
    }

    private val ninjaTable by lazy {
        val r = fixture.getJSONObject("ninja").getJSONArray("responses")
        Ninja.Table((0 until r.length()).map { r.getJSONObject(it) }, data("poe2").bulkNames, 0L)
    }

    private fun ints(a: JSONArray) = IntArray(a.length()) { a.getInt(it) }

    /** Đếm lỗ rune trên hình dựng sẵn (vẽ lại y như paint của tools/android_fixture.py). */
    @Test fun socketsMatchPython() {
        val cases = fixture.getJSONArray("socket_cases")
        assertTrue(cases.length() >= 12)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val w = c.getInt("W")
            val h = c.getInt("H")
            val g = ByteArray(w * h)
            for (y in 0 until h) for (x in 0 until w) g[y * w + x] = ((x * 7 + y * 13 + (x * y) % 31) % 40 + 10).toByte()
            for (f in c.getJSONArray("frames")) {
                val (fx, fy, fw, fh) = ints(f as JSONArray).toList()
                for (x0 in listOf(fx - 1, fx + fw - 1)) for (y in fy until fy + fh) for (x in x0 until x0 + 3) g[y * w + x] = 230.toByte()
            }
            for (o in c.getJSONArray("rings")) {
                val (cx, cy, rIn, rOut, fill) = ints(o as JSONArray).toList()
                for (y in cy - rOut..cy + rOut) for (x in cx - rOut..cx + rOut) {
                    val d = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                    if (d < rOut * rOut) g[y * w + x] = (if (d < rIn * rIn) fill else 170).toByte()
                }
            }
            assertEquals(c.getString("name"), if (c.isNull("expect")) null else c.getInt("expect"),
                Sockets.count(g, w, h, ints(c.getJSONArray("box")), c.getInt("w"), c.getInt("h")))
        }
    }

    /** Tỉ giá PoE2 lấy từ bảng poe.ninja. */
    @Test fun ratesComeFromNinja() {
        val r = fixture.getJSONObject("ninja").getJSONObject("rates")
        val got = ninjaTable.rates()!!
        assertEquals(r.keySet(), got.keys)
        for (k in r.keySet()) assertEquals(k, r.getDouble(k), got.getValue(k), 1e-9)
    }

    /** Giá poe.ninja cho đồ bán theo lô: tìm đúng món (kể cả OCR sai chữ, có cấp độ), không lấy nhầm món na ná. */
    @Test fun ninjaPricesMatchPython() {
        val finds = fixture.getJSONObject("ninja").getJSONArray("finds")
        assertTrue(finds.length() >= 15)
        for (i in 0 until finds.length()) {
            val f = finds.getJSONObject(i)
            val at = "${f.getString("text")} ${f.opt("level")}"
            assertEquals(at, str(f, "resolve"), ninjaTable.resolve(f.getString("text")))
            val e = ninjaTable.find(f.getString("text"), if (f.isNull("level")) null else f.getInt("level"))
            assertEquals(at, str(f, "name"), e?.name)
            if (e != null) {
                val lines = ninjaTable.lines(e)
                assertEquals(at, f.getJSONArray("lines").toList(), lines.dropLast(1))
                assertTrue(at, lines.last().startsWith("poe.ninja "))
                assertTrue(at, lines.all { it.length <= PriceBox.MAX_CHARS })
            }
        }
    }

    /** Giá unique lúc trade hết lượt: đúng base (bản Runeforged/Runemastered khác giá), không rõ base thì không đoán. */
    @Test fun uniquePricesMatchPython() {
        val r = fixture.getJSONObject("ninja").getJSONArray("uniques")
        val t = Ninja.UniqueTable((0 until r.length()).map { r.getJSONObject(it) }, 0L)
        val finds = fixture.getJSONObject("ninja").getJSONArray("unique_finds")
        assertTrue(finds.length() >= 12)
        for (i in 0 until finds.length()) {
            val f = finds.getJSONObject(i)
            val at = "${f.getString("name")} / ${str(f, "base")}"
            val e = t.find(f.getString("name"), str(f, "base"))
            assertEquals(at, str(f, "found"), e?.base)
            if (e != null) {
                val lines = t.lines(f.getString("name"), e)
                assertEquals(at, f.getJSONArray("lines").toList(), lines.dropLast(1))
                assertTrue(at, lines.last().startsWith("poe.ninja "))
                assertTrue(at, lines.all { it.length <= PriceBox.MAX_CHARS })
            }
        }
    }

    /** Giới hạn tốc độ: chờ đúng như bản Python, kể cả khi máy khác trong nhà cùng tra và khi bị khóa (429). */
    @Test fun rateLimitMatchesPython() {
        val cases = fixture.getJSONArray("limit_cases")
        assertTrue(cases.length() >= 4)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val lim = Trade.Limiter()
            val steps = c.getJSONArray("steps")
            for (k in 0 until steps.length()) {
                val st = steps.getJSONObject(k)
                val at = "${c.getString("name")} $k"
                assertEquals(at, st.getDouble("wait"), lim.wait(st.getDouble("t")), 1e-5)
                if (!st.has("sent")) continue
                val h = st.getJSONObject("headers")
                lim.add(st.getDouble("sent"))
                val locked = lim.learn({ n -> if (h.has(n)) h.getString(n) else null }, st.getInt("code"), st.getDouble("sent"))
                assertEquals(at, if (st.isNull("locked")) null else st.getDouble("locked"), locked)
            }
        }
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
        try {
            val lines = fixture.getJSONArray("lock_lines")
            for (i in 0 until lines.length()) {
                val l = lines.getJSONObject(i)
                assertEquals(l.getString("line"), Trade.lockedLine(l.getDouble("wait"), l.getDouble("now")))
            }
        } finally { java.util.TimeZone.setDefault(zone) }
    }

    /** Món mới có trên poe.ninja mà dữ liệu có sẵn chưa có: học thêm tên thì nhận ra tooltip, tên cũ giữ nguyên. */
    @Test fun learnsNewBulkNames() {
        val d = PoeData(File("src/main/assets/poetv/poe2.json").readText())
        assertEquals(null, d.findOther("Rune of Testing Things"))
        d.learn(listOf("Rune of Testing Things", "Preserved Collarbone"))
        assertEquals("Rune of Testing Things", d.findOther("RUNE OF TESTING THNGS")?.name)
        assertEquals("Preserved Collarbone", d.findOther("PRESERVED COLLARBONE")?.name)
    }

    /** Bảng "Runeshape Combinations": dòng OCR của 2 ảnh TV thật và ca dựng sẵn; tooltip gem Kalguur không phải bảng. */
    @Test fun runeshapeBoardMatchesPython() {
        val cases = fixture.getJSONArray("board_cases")
        assertTrue(cases.length() >= 6)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val W = c.getInt("width")
            val H = c.getInt("height")
            val lines = linesOf(c)
            assertEquals("$name maybe", c.getBoolean("maybe"), Board.maybe(lines))
            val rows = Board.find(lines, W, ninjaTable)
            val er = c.getJSONArray("rows")
            assertEquals("$name rows", er.length(), rows.size)
            for (j in rows.indices) {
                val r = er.getJSONObject(j)
                assertEquals("$name $j", r.getString("name"), rows[j].name)
                assertEquals("$name $j", r.getInt("count"), rows[j].count)
                assertEquals("$name $j", r.getInt("level"), rows[j].level)
                assertEquals("$name $j", r.getString("key"), rows[j].key)
            }
            // giá skill ở vài thời điểm (đang tra, hết lượt, tra xong); bước cuối là lúc tính các giá trị bên dưới
            val steps = c.getJSONArray("steps")
            for (k in 0 until steps.length()) {
                val st = steps.getJSONObject(k)
                val look = st.getJSONObject("look")
                Board.fill(rows, { key, _ ->
                    val a = look.getJSONArray(if (look.has(key)) key else "*")
                    Skills.Look(if (a.isNull(0)) null else a.getDouble(0), a.getBoolean(1), a.getString(2))
                }, ninjaTable)
                assertEquals("$name step $k", st.getBoolean("priced"), Board.priced(rows))
                val t = st.getJSONArray("texts")
                assertEquals("$name step $k", (0 until t.length()).map { if (t.isNull(it)) null else t.getString(it) }, Board.texts(rows, ninjaTable))
            }
            for (j in rows.indices) assertEquals("$name $j", str(er.getJSONObject(j), "price"), rows[j].entry?.name)
            val texts = Board.texts(rows, ninjaTable)
            val et = c.getJSONArray("texts")
            assertEquals("$name texts", (0 until et.length()).map { if (et.isNull(it)) null else et.getString(it) }, texts)
            val boxes = Board.place(rows, texts, W, H)
            val eb = c.getJSONArray("boxes")
            for (j in boxes.indices) {
                assertEquals("$name box $j", eb.isNull(j), boxes[j] == null)
                boxes[j]?.let { b -> for (k in 0..3) assertEquals("$name box $j", eb.getJSONArray(j).getDouble(k), b[k], 1.01e-4) }
            }
            if (rows.isNotEmpty()) {
                assertEquals("$name area", c.getJSONArray("area").toString(), JSONArray(Board.area(rows, lines, W, H).toList()).toString())
                assertTrue(name, Board.same(rows, rows, H))
                assertFalse(name, Board.same(rows, rows.drop(1), H))
            }
        }
    }

    /** Tra giá skill ở bảng Runeshape: bộ lọc như bản Python; nhớ giá, hết lượt, lỗi mạng, chưa ai bán, đóng bảng giữa chừng. */
    @Test fun skillPrices() {
        assertTrue(fixture.getJSONObject("skill_query").similar(Query.skill("Rain of Blades", 20)))
        var now = 1798885728.0
        var calls = 0
        var answer: () -> Trade.Result = { throw Trade.Cancelled() }
        fun sold(total: Int, vararg p: Pair<Double, String>) =
            { Trade.Result(total, "L", p.map { PriceBox.Listing(it.first, it.second) }, "u") }
        val s = Skills({ k -> if (k == "rainofblades") "Rain of Blades" else null }, { q, alive ->
            calls++
            assertEquals("Rain of Blades", q.getJSONObject("query").getString("type"))
            assertTrue(alive())
            answer()
        }, { now })
        val rates = mapOf("exalted" to 1.0, "chaos" to 18.0, "divine" to 330.0)
        fun look() = s.look("rainofblades", 20)
        fun load() = s.load("rainofblades", 20, rates) { true }
        assertEquals("", s.look("khongphaigem", 20).note)
        assertEquals(Board.WAIT, look().note)
        load()                                          // đóng bảng lúc đang chờ: vẫn là chưa tra
        assertEquals(Board.WAIT, look().note)
        answer = { throw Trade.RateLimited(120.0) }
        load()
        assertEquals("khóa ${Trade.openAt(120.0, now)}", look().note)
        now += 121
        assertEquals(Board.WAIT, look().note)
        answer = { throw RuntimeException("403") }
        load()
        assertEquals("lỗi trade", look().note)
        now += 61
        answer = sold(3, 1.0 to "regal", 1.0 to "chaos", 2.0 to "exalted", 4.0 to "exalted")
        load()
        assertEquals(4.0, look().ex!!, 1e-9)            // trung vị của 2, 4, 18 ex; regal chưa biết tỉ giá thì bỏ
        assertTrue(look().low)
        assertEquals("", look().note)
        assertEquals(Board.WAIT, s.look("rainofblades", 19).note)
        now += Skills.TTL + 1
        assertEquals(Board.WAIT, look().note)
        answer = sold(0)
        load()
        assertEquals("0 tin", look().note)
        now += Skills.TTL_NONE + 1
        assertEquals(Board.WAIT, look().note)
        assertEquals(5, calls)
    }

    /**
     * Gợi ý giữ/bán PoE2 1.0 theo giá 0.5.0 (Plan): so với bản tham chiếu Python (cùng quy tắc, cùng dữ liệu
     * poe_tv/data/poe2/ke-hoach-0.5.0.json); ngày theo đồng hồ (ngày 1 = 12/12 từ 02:00 giờ VN); ô đồ bán theo lô.
     */
    @Test fun planAdviceMatchesPython() {
        val plan = data("poe2").plan
        assertNotNull(plan)
        plan!!
        assertTrue(plan.entries.size >= 470)
        assertEquals(null, data("poe1").plan)
        val cases = listOf(
            Triple("Omen of Whittling", 1, listOf("Ngày 1/21: BÁN, mua lại sau", "0.5.0: -52% tới 14/12")),
            Triple("Omen of Whittling", 3, listOf("Ngày 3/21: MUA, giữ 18 ngày", "0.5.0: bán 1/1 +190%")),
            Triple("Omen of Whittling", 8, listOf("Ngày 8/21: GIỮ 13 ngày", "0.5.0: bán 1/1 +112%")),
            Triple("Omen of Whittling", 20, listOf("Ngày 20/21: ĐI NGANG", "0.5.0: tới 1/1 +4%")),
            Triple("Omen of Whittling", 21, listOf("Ngày 21/21: hết kế hoạch")),
            Triple("Omen of Light", 1, listOf("Ngày 1/21: MUA, giữ 20 ngày", "0.5.0: bán 1/1 +255%")),
            Triple("Omen of Light", 8, listOf("Ngày 8/21: GIỮ 13 ngày", "0.5.0: bán 1/1 +65%")),
            Triple("Vorana's Siege", 2, listOf("Ngày 2/21: GIỮ 3 ngày", "0.5.0: bán 16/12 +61%")),
            Triple("Vorana's Siege", 3, listOf("Ngày 3/21: BÁN NGAY", "0.5.0: -53% tới 1/1")),
            Triple("Vorana's Siege", 12, listOf("Ngày 12/21: ĐI NGANG", "0.5.0: tới 1/1 -28%")),
            Triple("Chaos Orb", 1, listOf("Ngày 1/21: BÁN, mua lại sau", "0.5.0: -61% tới 13/12")),
            Triple("Chaos Orb", 2, listOf("Ngày 2/21: MUA, giữ 19 ngày", "0.5.0: bán 1/1 +605%")),
            Triple("Uncut Skill Gem (Level 20)", 3, listOf("Ngày 3/21: GIỮ 4 ngày", "0.5.0: bán 18/12 +58%")),
            Triple("Uncut Skill Gem (Level 20)", 8, listOf("Ngày 8/21: ĐI NGANG", "0.5.0: tới 1/1 -12%")),
            Triple("The Runebinder's Alloy", 8, listOf("Ngày 8/21: BÁN NGAY", "0.5.0: -98% tới 1/1")),
            Triple("Exalted Orb", 1, listOf("Ngày 1/21: BÁN NGAY", "0.5.0: -78% tới 1/1")),
            Triple("Aldur's Legacy", 1, listOf("Ngày 1/21: GIỮ 20 ngày", "0.5.0: bán 1/1 +360%")),
            Triple("Ancient Collarbone", 12, listOf("Ngày 12/21: BÁN NGAY", "0.5.0: -85% tới 1/1")),
            Triple("Rune of Acrobatics", 5, listOf("Ngày 5/21: 0.5.0 ít giao dịch")),
            Triple("Hinekora's Lock", 21, listOf("Ngày 21/21: hết kế hoạch"))
        )
        for ((name, day, lines) in cases) {
            val e = plan.entries[Plan.key(name)]
            assertNotNull(name, e)
            assertEquals("$name ngày $day", lines, plan.advice(e!!, day))
        }
        // mọi món, mọi ngày: không lỗi, mỗi dòng vừa ô giá
        for (e in plan.entries.values) for (d in 1..Plan.LAST_DAY) for (l in plan.advice(e, d))
            assertTrue("${e.name} ngày $d: $l", l.length <= PriceBox.MAX_CHARS)
        // ngày theo đồng hồ: trước 02:00 12/12 giờ VN chưa bật; hết ngày 21 (1/1) thì tắt
        assertEquals(0, Plan.day(Plan.START_MS - 60_000))
        assertEquals(1, Plan.day(Plan.START_MS))
        assertEquals(21, Plan.day(Plan.START_MS + 20 * 86_400_000L + 3_600_000L))
        assertFalse(Plan.active(Plan.day(Plan.START_MS - 1)))
        assertTrue(Plan.active(Plan.day(Plan.START_MS + 20 * 86_400_000L)))
        assertFalse(Plan.active(Plan.day(Plan.START_MS + 21 * 86_400_000L)))
        assertEquals("12/12", Plan.date(1))
        assertEquals("1/1", Plan.date(21))
        // uncut gem: tooltip "Uncut Skill Gem" có dòng Level 20; không đọc được level thì không có gợi ý
        val uncut = Item().apply { rarity = "Other"; name = "Uncut Skill Gem"; base = "Uncut Skill Gem"; props["level"] = mutableListOf(20.0) }
        assertEquals("Uncut Skill Gem (Level 20)", plan.find(uncut)?.name)
        assertEquals("uncut-skill-gem-20", plan.find(uncut)?.tradeTag)
        assertEquals(null, plan.find(Item().apply { rarity = "Other"; name = "Uncut Skill Gem"; base = "Uncut Skill Gem" }))
        assertEquals("Omen of Light", plan.find(Item().apply { rarity = "Other"; name = "Omen of Light"; base = "Omen of Light" })?.name)
        assertEquals("omen-of-light", plan.entries[Plan.key("Omen of Light")]?.tradeTag)
    }
}
