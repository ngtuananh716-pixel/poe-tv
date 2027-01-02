// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.poetv

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.couchsubs.mobile.core.CropRegion
import com.couchsubs.mobile.core.TextBox
import com.couchsubs.mobile.ocr.RegionPixels
import com.couchsubs.mobile.ocr.SubtitleReader
import com.couchsubs.mobile.remoteplay.VideoFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Tra giá món đồ PoE ngay trên điện thoại (bản Kotlin của Watcher trong poe_tv/serve.py, thay cho laptop):
 * nhận khung hình Remote Play, chỉ khi đang mở túi đồ/stash/cửa sổ mua bán mới tìm tooltip, đọc món, tra trade rồi đặt
 * ô giá cạnh tooltip trên TV (qua máy chủ phụ đề của CouchSubs, như ô "poe-price" của bản laptop).
 *
 * Luồng: [offer] chạy trên luồng giải mã hình (phải nhanh): theo dõi vùng tooltip đang hiện giá, hoặc chép khung hình
 * để luồng nền tìm tooltip. Đồ dưới đất và đồ chưa giám định được bỏ qua; PoE1 bỏ qua cả đồ bán theo lô.
 * PoE2: đồ bán theo lô và lineage gem lấy giá poe.ninja ([Ninja]); bảng "Runeshape Combinations" hiện giá từng dòng ([Board]).
 * Từ 12/12/2026 đến 01/01/2027 (Plan): món có trong bảng giá 0.5.0 thêm 2 dòng gợi ý giữ/bán; poe.ninja không có giá
 * thì hiện giá sàn trao đổi.
 */
object PoeTv {
    private const val TAG = "PoeTv"
    const val DETECT_GAP_MS = 250L       // chưa có ô giá: nghỉ bấy nhiêu giữa 2 lần tìm tooltip
    const val UI_IDLE_GAP_MS = 600L      // không mở túi đồ (đang chơi): nghỉ lâu hơn, đỡ tốn pin
    const val CHECK_MS = 300L            // đang hiện ô giá: so vùng tooltip mỗi bấy nhiêu ms
    const val TT_CHANGED = 0.5           // bản đồ chữ vùng tooltip khác quá tỉ lệ này = đã đóng hoặc sang món khác
    const val KEEP_MS = 5000L            // app TV tự xóa ô không được gửi lại trong 15 giây: gửi lại ô đang hiện mỗi 5 giây
    const val BOARD_SCAN_MS = 1000L      // đang hiện giá bảng Runeshape: đọc lại bảng mỗi bấy nhiêu (bảng cuộn, đổi nội dung)
    const val DWELL_MS = 700L            // dừng ở món bấy nhiêu ms mới gọi trang trade; lướt qua thì khỏi tốn lượt tra
    const val RECENT_MS = 600_000L       // mở lại đúng món đã tra trong 10 phút thì hiện giá cũ ngay
    const val RELAX_MIN = 5              // Dòng: TẤT CẢ ra ít hơn bấy nhiêu món thì tự nới (bớt 1 dòng, rồi 2 dòng)
    private const val SIG = 96
    private const val TEXT_LEVEL = 110
    private const val NO_NINJA = "chưa tải được giá poe.ninja, vài phút nữa thử lại"
    private val UNREAD_LINES = listOf("Chưa đọc được dòng nào", "Trỏ ra rồi trỏ lại để đọc lại")
    val GAME_NAME = mapOf("poe1" to "PoE1", "poe2" to "PoE2")
    private val FULL = CropRegion(top = 0.0, bottom = 1.0, left = 0.0, right = 1.0)

    /**
     * [strict]: Lọc CHẶT (chỉ số từ 100%) hay RỘNG (từ 90%); [byBase]: ĐÚNG BASE hay MỌI BASE;
     * [allLines]: Dòng TẤT CẢ (mọi dòng explicit, tự nới khi ít món) hay CHÍNH (tổng máu/kháng + mod quan trọng).
     */
    data class Status(
        val price: Boolean = true, val game: String = "poe1", val note: String = "", val last: String = "",
        val strict: Boolean = false, val byBase: Boolean = false, val allLines: Boolean = false,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    /** Món vừa tra (đồ không phải unique) cho màn "Chọn dòng để tra": bảng dòng, giá tự tra, link trang trade. */
    class PickRecord(
        val id: Int, val at: String, val item: Item, val panel: PickPanel, val auto: List<String>, val autoUrl: String?,
    )

    /** Kết quả TRA LẠI của món [id]: chỉ hiện trên điện thoại, không lên TV, không ghi vào giá đã nhớ của TV. */
    class PickResult(val id: Int, val busy: Boolean, val lines: List<String>, val url: String?)

    private val _pick = MutableStateFlow<PickRecord?>(null)
    val pick: StateFlow<PickRecord?> = _pick
    private val _pickResult = MutableStateFlow<PickResult?>(null)
    val pickResult: StateFlow<PickResult?> = _pickResult
    private var pickSeq = 0
    private var pickWorker: ExecutorService? = null

    /** Bản gọn: không tải quảng cáo, không hiện chữ ký/logo của nhà phát triển. */
    val NO_PROMO = true
    /** Bản gọn: không gom và gửi câu phụ đề đọc được lên máy chủ chung của nhà phát triển. */
    val NO_POOL = true

    /** Đọc phụ đề tiếng Thổ của CouchSubs: tắt khi tra giá (đỡ tốn pin; dịch tiếng Việt trên điện thoại làm sau). */
    @Volatile var translateOn = false
        private set

    /** [board]: đọc lại bảng Runeshape đang hiện giá (null = tìm món như thường). */
    private class Job(val game: String, val strict: Boolean, val byBase: Boolean, val allLines: Boolean,
                      val board: Shown? = null) {
        @Volatile var stale = false
    }

    /** Một ô chữ trên TV: [box] = trái, trên, phải, dưới (0–1). */
    private class Out(val id: String, val text: String, val box: DoubleArray) {
        fun same(o: Out) = id == o.id && text == o.text && box.contentEquals(o.box)
    }

    private class Shown(
        val ttBox: IntArray, val box: IntArray, val sig: BooleanArray, val key: String, val silent: Boolean,
        val game: String, val width: Int, val height: Int,
    ) {
        var verified = false      // đã thấy tooltip vẫn mở ở khung kế tiếp (OCR mất 1–2 giây)
        var outs: List<Out> = emptyList()       // các ô cần hiện
        var sent: List<Out> = emptyList()       // các ô đang có trên TV
        var sentAt = 0L
        // bảng Runeshape: các dòng đang hiện giá, vùng để đọc lại, số lần liền đọc lại không thấy bảng
        var rows: List<Board.Row>? = null
        var area: IntArray? = null
        var missed = 0

        /** Ô giá cạnh tooltip. */
        fun price(lines: List<String>) {
            outs = listOf(Out(PriceBox.REGION_ID, lines.joinToString("\n"), PriceBox.place(ttBox, width, height, lines.size)))
        }
    }

    private val lock = Any()
    private var appContext: Context? = null
    private var send: ((String, String, TextBox?) -> Unit)? = null
    private var worker: ExecutorService? = null
    private var ocr: PoeOcr? = null
    private val games = HashMap<String, Pair<PoeData, Trade>>()
    private var ninja: Ninja? = null
    private var skills: Skills? = null               // giá skill ở bảng Runeshape (tra trang trade từng skill)
    private var filling = false                      // đang có luồng tra giá skill
    private var learned: Ninja.Table? = null         // bảng giá đã thêm tên món mới vào dữ liệu (chỉ luồng nền dùng)
    private var job: Job? = null
    private var shown: Shown? = null
    private var lastDone = 0L
    private var lastCheck = 0L
    private var gap = DETECT_GAP_MS
    private var changedFrames = 0
    private val retries = TooltipFinder.Retries()    // chỉ luồng nền dùng
    private val recent = HashMap<String, Pair<Long, List<String>>>()
    private var loaded = false

    /** Nạp lựa chọn đã lưu (Tra giá bật/tắt, PoE1/PoE2). Gọi được nhiều lần. */
    fun init(context: Context) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            appContext = context.applicationContext
        }
        val p = context.getSharedPreferences("poetv", Context.MODE_PRIVATE)
        val game = p.getString("game", "poe1").takeIf { it in GAME_NAME } ?: "poe1"
        _status.value = _status.value.copy(price = p.getBoolean("price", true), game = game,
            strict = p.getBoolean("strict", false), byBase = p.getBoolean("by_base", false),
            allLines = p.getBoolean("all_lines", false))
    }

    private fun save(context: Context?) {
        val s = _status.value
        context?.getSharedPreferences("poetv", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("price", s.price)?.putString("game", s.game)?.putBoolean("strict", s.strict)
            ?.putBoolean("by_base", s.byBase)?.putBoolean("all_lines", s.allLines)?.apply()
    }

    private fun note(text: String) { _status.value = _status.value.copy(note = text) }

    /** Phiên Remote Play bắt đầu: [sender] (tên ô, chữ, vị trí) gửi ô giá lên TV (chữ rỗng + null = xóa ô). */
    fun attach(context: Context, sender: (String, String, TextBox?) -> Unit) {
        init(context)
        synchronized(lock) {
            send = sender
            if (worker == null) worker = Executors.newSingleThreadExecutor { r -> Thread(r, "poetv").apply { isDaemon = true } }
            shown = null; job = null; changedFrames = 0; lastDone = 0L
        }
        note(if (_status.value.price) "Chờ mở túi đồ / stash" else "Tra giá đang TẮT")
    }

    fun detach() {
        val w: ExecutorService?
        val o: PoeOcr?
        synchronized(lock) {
            job?.stale = true
            send = null
            shown = null
            w = worker
            worker = null
            o = ocr
            ocr = null
        }
        // đóng sau việc đang chạy trên cùng luồng nền (luồng đơn), không đóng giữa chừng
        try { w?.execute { o?.close() } } catch (e: Exception) { o?.close() }
        w?.shutdown()
        note("")
    }

    fun setPrice(context: Context, on: Boolean) {
        init(context)
        synchronized(lock) {
            if (!on) {
                shown?.let { clear(it) }
                job?.stale = true
            }
        }
        _status.value = _status.value.copy(price = on)
        save(context)
        note(if (on) "Chờ mở túi đồ / stash" else "Tra giá đang TẮT")
    }

    /** Đổi PoE1 ⇄ PoE2: xóa ô giá đang hiện, quên giá đã nhớ, lưu lựa chọn. Dữ liệu game mới nạp ở lần tra đầu. */
    fun setGame(context: Context, game: String) {
        if (game !in GAME_NAME) return
        init(context)
        synchronized(lock) {
            shown?.let { clear(it) }
            job?.stale = true
            recent.clear()
            _status.value = _status.value.copy(game = game)
        }
        save(context)
    }

    /**
     * Đổi chế độ lọc (Lọc RỘNG/CHẶT, Base MỌI/ĐÚNG, Dòng CHÍNH/TẤT CẢ): quên giá đã nhớ (là của chế độ cũ), xóa ô đang
     * hiện để món đang mở được tra lại ngay theo chế độ mới, lưu lựa chọn.
     */
    fun setFilter(context: Context, strict: Boolean? = null, byBase: Boolean? = null, allLines: Boolean? = null) {
        init(context)
        val s = _status.value
        val ns = strict ?: s.strict
        val nb = byBase ?: s.byBase
        val nl = allLines ?: s.allLines
        if (ns == s.strict && nb == s.byBase && nl == s.allLines) return
        synchronized(lock) {
            shown?.let { clear(it) }
            job?.stale = true
            recent.clear()
            _status.value = _status.value.copy(strict = ns, byBase = nb, allLines = nl)
        }
        save(context)
    }

    /**
     * TRA LẠI theo các dòng đã chọn trên màn "Chọn dòng để tra" (luồng riêng, chạy được cả khi chưa kết nối PS5).
     * Kết quả chỉ ở [pickResult]: không gửi lên TV, không ghi vào giá đã nhớ.
     */
    fun retry(rec: PickRecord, sel: PickSel) {
        val ex = synchronized(lock) {
            pickWorker ?: Executors.newSingleThreadExecutor { r -> Thread(r, "poetv-pick").apply { isDaemon = true } }
                .also { pickWorker = it }
        }
        _pickResult.value = PickResult(rec.id, true, listOf("Đang tra…"), null)
        ex.execute {
            val game = rec.panel.game
            val out = try {
                val (data, trade) = synchronized(lock) { games[game] } ?: throw IllegalStateException("Chưa nạp dữ liệu ${GAME_NAME[game]}")
                val (q, _) = Pick.build(rec.item, rec.panel, sel)
                val res = trade.search(q)
                val rates = if (res.listings.isEmpty()) null else try {
                    trade.rates(ninjaFor(game, data, trade))
                } catch (e: Exception) { null }
                PickResult(rec.id, false,
                    PriceBox.priceLines(rec.item.title, res.total, res.listings, emptyList(), null, rates, game).drop(1), res.url)
            } catch (e: Trade.RateLimited) {
                PickResult(rec.id, false, listOf("Trade khóa tới ${Trade.openAt(e.waitSeconds)}, lúc đó bấm lại"), null)
            } catch (e: Exception) {
                Log.w(TAG, "retry", e)
                PickResult(rec.id, false, listOf("Lỗi tra giá", (e.message ?: e.javaClass.simpleName).take(120)), null)
            }
            _pickResult.value = out
        }
    }

    // ---------------- khung hình (luồng giải mã) ----------------
    fun offer(frame: VideoFrame) {
        val st = _status.value
        var start: Job? = null
        synchronized(lock) {
            if (send == null) return
            if (!st.price) return
            val now = SystemClock.elapsedRealtime()
            val s = shown
            if (s != null) {
                if (now - lastCheck < CHECK_MS) return
                lastCheck = now
                if (Math.abs(frame.width - s.width) > 1 || Math.abs(frame.height - s.height) > 1) {     // đổi độ phân giải
                    clear(s); return
                }
                val changed = sigChange(frameSig(frame, s.box), s.sig) > TT_CHANGED
                if (!s.verified) {
                    if (changed) { shown = null; job?.stale = true }      // đóng trong lúc đang đọc: không hiện gì
                    else { s.verified = true; flush(s) }
                } else {
                    changedFrames = if (changed) changedFrames + 1 else 0
                    if (changedFrames >= 2) clear(s)                      // 2 lần liền mới xóa, đỡ nháy
                    else if (s.sent.isNotEmpty() && now - s.sentAt >= KEEP_MS) {
                        for (o in s.sent) push(o)
                        s.sentAt = now
                    }
                }
                if (shown !== s || !s.verified || s.rows == null || job != null || now - lastDone < BOARD_SCAN_MS || worker == null) return
                start = Job(st.game, st.strict, st.byBase, st.allLines, s).also { job = it }
            } else {
                if (job != null || now - lastDone < gap || worker == null) return
                start = Job(st.game, st.strict, st.byBase, st.allLines).also { job = it }
            }
        }
        val j = start ?: return
        val pixels = SubtitleReader.copyRegion(frame, FULL)
        if (pixels == null) {
            synchronized(lock) { if (job === j) job = null }
            return
        }
        try {
            worker!!.execute { run(pixels, j) }
        } catch (e: Exception) {
            synchronized(lock) { if (job === j) job = null }
        }
    }

    /** Gọi khi đang giữ [lock]. */
    private fun clear(s: Shown) {
        for (o in s.sent) send?.invoke(o.id, "", null)
        s.sent = emptyList()
        shown = null
        changedFrames = 0
        job?.stale = true
    }

    private fun push(o: Out) { send?.invoke(o.id, o.text, TextBox(o.box[0], o.box[1], o.box[2], o.box[3])) }

    /** Gửi nội dung mới nhất: xóa ô thừa, gửi ô mới hoặc ô đổi nội dung (gọi khi đang giữ [lock]). */
    private fun flush(s: Shown) {
        if (s.silent || !s.verified) return
        for (o in s.sent) if (s.outs.none { it.id == o.id }) send?.invoke(o.id, "", null)
        for (o in s.outs) if (s.sent.none { it.same(o) }) push(o)
        // còn ô giữ nguyên (không gửi lại) thì giữ mốc gửi cũ, để ô đó vẫn được gửi lại đúng hạn KEEP_MS
        if (s.outs.none { o -> s.sent.any { it.same(o) } }) s.sentAt = SystemClock.elapsedRealtime()
        s.sent = s.outs
    }

    // ---------------- tìm tooltip, tra giá (luồng nền) ----------------
    private fun dataFor(game: String): Pair<PoeData, Trade> {
        synchronized(lock) { games[game]?.let { return it } }
        note("Đang nạp dữ liệu ${GAME_NAME[game]}…")
        val ctx = appContext ?: throw IllegalStateException("chưa gắn app")
        val json = ctx.assets.open("poetv/$game.json").bufferedReader().use { it.readText() }
        val pair = PoeData(json) to Trade(game)
        synchronized(lock) { games[game] = pair }
        return pair
    }

    /** Giá đồ bán theo lô (chỉ PoE2). */
    private fun ninjaFor(game: String, data: PoeData, trade: Trade): Ninja? = if (game != "poe2") null else
        synchronized(lock) { ninja ?: Ninja({ trade.pickLeague() }, data.bulkNames).also { ninja = it } }

    /** Giá skill ở bảng Runeshape (chỉ PoE2). */
    private fun skillsFor(data: PoeData, trade: Trade): Skills = synchronized(lock) {
        skills ?: Skills(data::gemName, { q, alive -> trade.search(q, alive = alive) }).also { skills = it }
    }

    /** Hiện nội dung mới cho ô [s] nếu tooltip đó vẫn đang mở. */
    private fun put(j: Job, s: Shown, lines: List<String>) = synchronized(lock) {
        if (!j.stale && shown === s && j.game == _status.value.game) {
            s.price(lines)
            flush(s)
        }
    }

    /** Tooltip của ô [s] còn đang mở không. */
    private fun watching(j: Job, s: Shown) = synchronized(lock) { !j.stale && shown === s }

    /**
     * Chờ tới khi món đã nằm yên trên màn hình [DWELL_MS] (kể từ khung hình đầu tiên thấy món, [t0]) rồi mới cho gọi
     * trang trade. false = người chơi đã lướt sang món khác.
     */
    private fun settled(j: Job, s: Shown, t0: Long): Boolean {
        while (true) {
            val dt = SystemClock.elapsedRealtime() - t0
            synchronized(lock) {
                if (j.stale || shown !== s) return false
                if (s.verified && changedFrames == 0 && dt >= DWELL_MS) return true
                if (dt > 10_000 + DWELL_MS) { clear(s); return false }       // không còn nhận được khung hình mới
            }
            Thread.sleep(50)
        }
    }

    /** Ô giá lúc trang trade hết lượt: giờ mở lại; unique PoE2 thì kèm giá chung của poe.ninja. */
    private fun locked(title: String, item: Item, nj: Ninja?, wait: Double, show: (List<String>) -> Unit): List<String> {
        val line = Trade.lockedLine(wait)
        if (nj == null || item.rarity != "Unique" || item.foulborn) return listOf(title, line)
        show(listOf(title, line))               // tải giá poe.ninja mất vài giây: hiện giờ mở khóa trước
        val t = nj.uniques() ?: return listOf(title, line)
        val e = t.find(item.name, item.base) ?: return listOf(title, line)
        return t.lines(title, e) + line
    }

    private fun run(px: RegionPixels, j: Job) {
        var uiClosed = false
        val t0 = SystemClock.elapsedRealtime()
        try {
            val (data, trade) = dataFor(j.game)
            val o = synchronized(lock) { ocr ?: PoeOcr().also { ocr = it } }
            val W = px.width
            val H = px.height
            val nj = ninjaFor(j.game, data, trade)
            if (j.board != null) {
                nj?.table()?.let { rescan(px, o, j, j.board, it, skillsFor(data, trade)) }
                return
            }
            // 1) Cổng túi đồ: đọc riêng dải đáy, tìm dòng gợi ý nút "Navigate / Compare / Reorder Tabs".
            val y0 = (H * TooltipFinder.UI_STRIP).toInt() and 1.inv()
            val strip = px.nv21.copyOfRange(y0 * W, H * W)
            val stripLines = o.read(strip, W, H - y0, 0, y0)
            var marks = TooltipFinder.inventoryMarks(stripLines)
            if (marks.isEmpty() && TooltipFinder.weakHint(stripLines)) {
                // PoE2, đồ đang mặc không có sockets: chỉ có "Pick Up" → xem nhãn "INVENTORY" ở dải trên cùng
                val th = (H * TooltipFinder.TITLE_STRIP).toInt() and 1.inv()
                marks = TooltipFinder.titleMarks(o.read(px.nv21.copyOfRange(0, th * W), W, th))
            }
            if (marks.isEmpty()) {
                uiClosed = true
                note("Chưa mở túi đồ / stash (đang chơi)")
                return
            }
            // 2) Đọc cả khung hình: bảng Runeshape thì hiện giá từng dòng, không phải thì tìm tooltip.
            nj?.prefetch()
            nj?.cur?.let { t ->
                if (t !== learned) { learned = t; data.learn(t.entries.values.map { it.name }) }
            }
            val all = o.read(px.nv21, W, H)
            val board = nj != null && Board.maybe(all)
            if (board && showBoard(px, all, j, nj!!, skillsFor(data, trade))) return
            val tt0 = TooltipFinder.find(all, W, H, data)
            if (tt0 == null) {
                note(if (board && nj?.cur == null) "Bảng Runeshape · $NO_NINJA" else "Đã mở túi đồ · chưa thấy tooltip món")
                return
            }
            // 3) Rare/magic: đọc lại vùng tooltip phóng to 2 lần cho đúng từng dòng mod.
            var read = if (!TooltipFinder.needsFine(tt0.header, data)) tt0 else {
                val c = TooltipFinder.fineCrop(tt0.box, W)
                val factor = minOf(2.0, 2400.0 / maxOf(c[2] - c[0], c[3] - c[1]).coerceAtLeast(1))
                val (img, w, h) = PoeOcr.cropScaled(px.nv21, W, c[0], c[1], c[2], c[3], factor)
                Tooltip(tt0.box, tt0.header, o.read(img, w, h, c[0], c[1], factor))
            }
            fun parsed(t: Tooltip) = if (TooltipFinder.unidentified(t)) null else Parse.parse(t.header, t.lines, data)
            var got = parsed(read)
            if (got?.unread == true) {
                // chỉ đọc được phần đầu tooltip: đọc kỹ cả vùng bên dưới, vẫn thiếu thì chờ khung hình sau
                val c = TooltipFinder.wideCrop(read.box, W, H)
                val factor = minOf(2.0, 2400.0 / maxOf(c[2] - c[0], c[3] - c[1]).coerceAtLeast(1))
                val (img, w, h) = PoeOcr.cropScaled(px.nv21, W, c[0], c[1], c[2], c[3], factor)
                val full = TooltipFinder.find(o.read(img, w, h, c[0], c[1], factor), W, H, data)
                if (full != null && TooltipFinder.sameHeader(full.header, read.header)) {
                    read = full
                    got = parsed(full)
                }
                if (got?.unread == true && retries.again(read.header, SystemClock.elapsedRealtime())) {
                    note("${got?.title} → mới đọc được phần đầu, đang đọc lại")
                    return
                }
            }
            val tt = read
            val item = got
            val inner = innerBox(tt.box, W, H)
            val sig = bytesSig(px.nv21, W, inner)
            val skip = if (item == null) "chưa giám định" else null
            // gợi ý giữ/bán PoE2 1.0 (ngày 1–21 theo đồng hồ điện thoại) cho món có trong bảng giá 0.5.0
            val planDay = Plan.day(System.currentTimeMillis())
            val planTable = if (j.game == "poe2" && Plan.active(planDay)) data.plan else null
            val planEntry = if (item != null && (item.rarity == "Other" || item.rarity == "Gem")) planTable?.find(item) else null
            // giá poe.ninja cho đồ bán theo lô và lineage gem (PoE2); món không có ở đó thì như cũ
            val table = if (item != null && (item.rarity == "Other" || item.rarity == "Gem")) nj?.table() else null
            val entry = table?.find(tt.header[0], item?.props?.get("level")?.firstOrNull()?.toInt())
            val skipWhy = skip ?: if (item?.rarity == "Other" && planEntry == null && entry == null) when {
                nj == null -> "đồ bán theo lô"                   // PoE1: người dùng bỏ
                table == null -> NO_NINJA
                else -> "poe.ninja chưa có giá món này"
            } else null
            if (skipWhy != null) {
                // theo dõi im lặng vùng này (không hiện ô): khỏi đọc lại liên tục khi món vẫn đang mở
                synchronized(lock) {
                    if (!j.stale) { shown = Shown(tt.box, inner, sig, "", true, j.game, W, H); changedFrames = 0 }
                }
                note("${item?.name?.ifEmpty { null } ?: tt.header.joinToString(" ")} → bỏ qua ($skipWhy)")
                return
            }
            item!!
            if (entry != null) {
                val lines = table!!.lines(entry) + if (planEntry != null) planTable!!.advice(planEntry, planDay) else emptyList()
                synchronized(lock) {
                    if (j.stale) return
                    shown = Shown(tt.box, inner, sig, PriceBox.key(tt), false, j.game, W, H).apply { price(lines) }
                    changedFrames = 0
                }
                note(lines.joinToString(" · "))
                _status.value = _status.value.copy(last = lines.joinToString(" · "))
                return
            }
            if (item.rarity == "Other") {
                showAdvice(tt, inner, sig, W, H, planTable!!, planEntry!!, planDay, j)
                return
            }
            val planLines = if (planEntry != null) planTable!!.advice(planEntry, planDay) else emptyList()
            if (item.foulborn) px.color?.let { rgb -> Parse.addMutated(item, TooltipFinder.pinkRows(tt, rgb, W, H), data) }
            if (item.white) item.sockets = Sockets.of(item, px.nv21, W, H, tt.box)
            val (q, notes0) = Query.build(item, "securable", j.game, j.strict, j.byBase, j.allLines)
            var notes: List<String> = notes0
            // hai món cùng base, khác số lỗ: giá khác nhau
            val key = PriceBox.key(tt) + (item.sockets?.let { n -> "|$n" } ?: "")
            val title = PriceBox.head(item.title, j.game)
            val s = Shown(tt.box, inner, sig, key, false, j.game, W, H)
            if (item.unread) {          // chưa biết món có gì: không tra, không nhớ
                synchronized(lock) {
                    if (j.stale) return
                    shown = s
                    changedFrames = 0
                    s.price(listOf(title) + UNREAD_LINES)
                }
                note("${item.title} → ${UNREAD_LINES.joinToString(". ")}")
                return
            }
            synchronized(lock) {
                if (j.stale) return
                shown = s
                changedFrames = 0
                val cached = recent[key]
                if (cached != null && SystemClock.elapsedRealtime() - cached.first < RECENT_MS) {
                    s.price(cached.second)
                    note("${item.title} → ${cached.second.drop(1).joinToString(" · ")} (đã tra)")
                    return
                }
                s.price(listOf(title, "Đang tra giá…"))
            }
            note("${item.title} → đang tra giá…")
            if (!settled(j, s, t0)) {
                note("${item.title} → lướt qua, không tra")
                return
            }
            val alive = { watching(j, s) }
            val lines: List<String> = try {
                // Dòng: TẤT CẢ ra quá ít món thì nới nhóm đếm, bớt 1 dòng rồi 2 dòng; lần tra bị bỏ không lấy giá
                val groups = q.getJSONObject("query").getJSONArray("stats")
                val cg = (0 until groups.length()).map { i -> groups.getJSONObject(i) }.firstOrNull { g -> g.getString("type") == "count" }
                val nAll = if (j.allLines && cg != null) cg.getJSONArray("filters").length() else 0
                val steps = listOf(nAll - 1, nAll - 2).filter { it >= 1 }
                val least = if (steps.isEmpty()) 0 else RELAX_MIN
                var res = trade.search(q, minTotal = least, alive = alive)
                if (res.total < least) {
                    for (need in steps) {
                        cg!!.getJSONObject("value").put("min", need)
                        res = trade.search(q, minTotal = if (need == steps.last()) 0 else least, alive = alive)
                        if (res.total >= RELAX_MIN) break
                    }
                    notes = listOf("Ít món khớp đủ $nAll/$nAll → tự nới") + notes
                }
                if (item.foulborn && item.mutated.isNotEmpty() && res.total == 0) {
                    // chưa ai bán đúng dòng đột biến: tra lại món Foulborn cùng tên
                    q.getJSONObject("query").put("stats", org.json.JSONArray().put(
                        org.json.JSONObject().put("type", "and").put("filters", org.json.JSONArray())))
                    res = trade.search(q, alive = alive)
                    notes = notes.filter { n -> !n.startsWith("Foulborn") } + "Foulborn: chưa ai bán đúng dòng đột biến"
                }
                val rates = if (res.listings.isEmpty()) null else try { trade.rates(nj) } catch (e: Exception) {
                    null        // không có tỉ giá: ô giá hiện giá phổ biến như cũ
                }
                try {
                    Pick.panel(item, j.game, j.strict, j.byBase, j.allLines, q)?.let { pn ->
                        val auto = PriceBox.priceLines(item.title, res.total, res.listings, emptyList(), null, rates, j.game).drop(1)
                        val at = java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date())
                        val id = synchronized(lock) { ++pickSeq }
                        _pick.value = PickRecord(id, at, item, pn, auto, res.url)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "pick", e)       // bảng chọn dòng lỗi không được làm hỏng ô giá trên TV
                }
                PriceBox.priceLines(title, res.total, res.listings, notes, Query.labels(q, item), rates, j.game)
                    .apply { addAll(planLines) }.also { l ->
                    // đã đổi chế độ lọc / game trong lúc tra: giá này của chế độ cũ, không nhớ
                    synchronized(lock) {
                        val st = _status.value
                        if (j.game == st.game && j.strict == st.strict && j.byBase == st.byBase && j.allLines == st.allLines)
                            recent[key] = SystemClock.elapsedRealtime() to l
                    }
                }
            } catch (e: Trade.Cancelled) {
                note("${item.title} → lướt qua, không tra")
                return
            } catch (e: Trade.RateLimited) {
                locked(title, item, nj, e.waitSeconds) { put(j, s, it) }
            } catch (e: Exception) {
                Log.w(TAG, "trade", e)
                listOf(title, "Lỗi tra giá", (e.message ?: e.javaClass.simpleName).take(PriceBox.MAX_CHARS))
            }
            put(j, s, lines)
            val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
            note("${item.title} → ${lines.drop(1).joinToString(" · ")} (${"%.1f".format(secs)} giây)")
            _status.value = _status.value.copy(last = lines.joinToString(" · "))
        } catch (e: Throwable) {
            Log.w(TAG, "run", e)
            note("Lỗi: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            synchronized(lock) {
                if (job === j) job = null
                lastDone = SystemClock.elapsedRealtime()
                gap = if (uiClosed) UI_IDLE_GAP_MS else DETECT_GAP_MS
            }
        }
    }

    /** Đồ bán theo lô poe.ninja chưa có giá nhưng có trong bảng giá 0.5.0 (Plan): chỉ hiện 2 dòng gợi ý giữ/bán. */
    private fun showAdvice(tt: Tooltip, inner: IntArray, sig: BooleanArray, W: Int, H: Int, table: Plan.Table,
                           e: Plan.Entry, day: Int, j: Job) {
        val lines = listOf(PriceBox.head(e.name, j.game), "! poe.ninja chưa có giá") + table.advice(e, day)
        synchronized(lock) {
            if (j.stale) return
            shown = Shown(tt.box, inner, sig, PriceBox.key(tt), false, j.game, W, H).apply { price(lines) }
            changedFrames = 0
        }
        note(lines.joinToString(" · "))
        _status.value = _status.value.copy(last = lines.joinToString(" · "))
    }

    // ---------------- bảng "Runeshape Combinations" ----------------
    private fun boardOuts(rows: List<Board.Row>, table: Ninja.Table, W: Int, H: Int): List<Out> {
        val text = Board.texts(rows, table)
        val box = Board.place(rows, text, W, H)
        return rows.indices.mapNotNull { i -> text[i]?.let { Out("${PriceBox.REGION_ID}-${i + 1}", it, box[i]!!) } }
    }

    private fun boardNote(outs: List<Out>) = note("Bảng Runeshape → " + outs.joinToString(" · ") { it.text })

    /** Hiện giá từng dòng của bảng. Trả false nếu không phải bảng (tìm tooltip như thường). */
    private fun showBoard(px: RegionPixels, all: List<Line>, j: Job, nj: Ninja, skills: Skills): Boolean {
        val W = px.width
        val H = px.height
        val table = nj.table() ?: return false
        val rows = Board.find(all, W, table)
        Board.fill(rows, skills::look, table)
        if (!Board.priced(rows)) return false
        val text = intArrayOf(rows.minOf { it.line.x0 }.toInt(), rows.first().line.y0.toInt(),
            rows.maxOf { it.line.x1 }.toInt().coerceAtMost(W), rows.last().line.y1.toInt().coerceAtMost(H))
        val s = Shown(text, text, bytesSig(px.nv21, W, text), "", false, j.game, W, H).apply {
            outs = boardOuts(rows, table, W, H)
            this.rows = rows
            area = Board.area(rows, all, W, H)
        }
        synchronized(lock) {
            if (j.stale) return true
            shown = s
            changedFrames = 0
        }
        boardNote(s.outs)
        fill(table, skills)
        return true
    }

    /** Dòng skill trên cùng đang chờ giá của bảng đang hiện, null nếu không có (gọi khi đang giữ [lock]). */
    private fun waiting(): Board.Row? = shown?.rows?.firstOrNull { it.note == Board.WAIT }

    /** Bảng đang hiện còn skill chờ giá: mở luồng nền tra lần lượt từ trên xuống, có giá skill nào hiện ngay skill đó. */
    private fun fill(table: Ninja.Table, skills: Skills) {
        synchronized(lock) {
            if (filling || waiting() == null) return
            filling = true
        }
        Thread({
            try {
                fillRun(table, skills)
            } catch (e: Exception) {
                Log.w(TAG, "fill", e)
                synchronized(lock) { filling = false }
            }
        }, "poetv-skill").apply { isDaemon = true }.start()
    }

    private fun fillRun(table: Ninja.Table, skills: Skills) {
        while (true) {
            val (s, r) = synchronized(lock) {
                val r = waiting()
                if (r == null) { filling = false; return }
                shown!! to r
            }
            skills.load(r.key, r.level, table.rates() ?: emptyMap()) { synchronized(lock) { shown === s } }
            synchronized(lock) {
                if (shown === s) {
                    val rows = s.rows!!
                    Board.fill(rows, skills::look, table)
                    s.outs = boardOuts(rows, table, s.width, s.height)
                    flush(s)
                    boardNote(s.outs)
                }
            }
        }
    }

    /** Đọc lại riêng vùng bảng đang hiện giá: bảng cuộn hoặc đổi nội dung thì đổi giá theo, hết bảng thì xóa ô. */
    private fun rescan(px: RegionPixels, o: PoeOcr, j: Job, s: Shown, table: Ninja.Table, skills: Skills) {
        val a = s.area ?: return
        if (px.width != s.width || px.height != s.height) return
        val (img, w, h) = PoeOcr.cropScaled(px.nv21, px.width, a[0], a[1], a[2], a[3], 1.0)
        val rows = Board.find(o.read(img, w, h, a[0], a[1]), px.width, table)
        Board.fill(rows, skills::look, table)
        synchronized(lock) {
            if (j.stale || shown !== s) return
            if (!Board.priced(rows)) {
                if (++s.missed >= 2) clear(s)
                return
            }
            s.missed = 0
            // bảng đứng yên: giữ vị trí ô cũ, chỉ cập nhật giá skill (hết khóa, giá hết hạn)
            if (Board.same(rows, s.rows!!, px.height)) Board.fill(s.rows!!, skills::look, table) else s.rows = rows
            s.outs = boardOuts(s.rows!!, table, px.width, px.height)
            flush(s)
        }
        boardNote(s.outs)
        fill(table, skills)
    }

    // ---------------- bản đồ chữ vùng tooltip ----------------
    /** Bỏ phần lề tooltip được thêm (2% rộng, 1% cao): chỉ so phần chữ. */
    fun innerBox(box: IntArray, W: Int, H: Int): IntArray {
        val mx = (0.02 * W).toInt()
        val my = (0.01 * H).toInt()
        return if (box[2] - box[0] > 3 * mx && box[3] - box[1] > 3 * my)
            intArrayOf(box[0] + mx, box[1] + my, box[2] - mx, box[3] - my) else box
    }

    /**
     * Bản đồ chữ SIG×SIG ô: ô nào có đủ điểm sáng (chữ). Nền tooltip trong suốt một phần nên game động phía sau chỉ lờ
     * mờ, không vượt ngưỡng chữ sáng → quái/pet cử động không làm nhiễu. Lấy mẫu cách 1 điểm ảnh cho nhẹ.
     */
    private fun sigOf(box: IntArray, row: (Int, ByteArray) -> Unit): BooleanArray {
        val bw = box[2] - box[0]
        val bh = box[3] - box[1]
        val out = BooleanArray(SIG * SIG)
        if (bw <= 0 || bh <= 0) return out
        val total = IntArray(SIG * SIG)
        val bright = IntArray(SIG * SIG)
        val buf = ByteArray(bw)
        var y = 0
        while (y < bh) {
            row(box[1] + y, buf)
            val cy = y * SIG / bh
            var x = 0
            while (x < bw) {
                val c = cy * SIG + x * SIG / bw
                total[c]++
                if ((buf[x].toInt() and 0xff) > TEXT_LEVEL) bright[c]++
                x += 2
            }
            y += 2
        }
        for (i in out.indices) out[i] = total[i] > 0 && bright[i] * 255 > 25 * total[i]
        return out
    }

    private fun bytesSig(y: ByteArray, width: Int, box: IntArray) =
        sigOf(box) { r, buf -> System.arraycopy(y, r * width + box[0], buf, 0, buf.size) }

    private fun frameSig(frame: VideoFrame, box: IntArray): BooleanArray {
        val b = frame.buffer.duplicate()
        val stride = frame.rowStride
        return sigOf(box) { r, buf ->
            val at = r * stride + box[0]
            if (at + buf.size <= b.capacity()) { b.position(at); b.get(buf, 0, buf.size) } else java.util.Arrays.fill(buf, 0.toByte())
        }
    }

    private fun sigChange(a: BooleanArray, b: BooleanArray): Double {
        var diff = 0
        var na = 0
        var nb = 0
        for (i in a.indices) {
            if (a[i] != b[i]) diff++
            if (a[i]) na++
            if (b[i]) nb++
        }
        return diff.toDouble() / maxOf(na, nb, 50)
    }
}
