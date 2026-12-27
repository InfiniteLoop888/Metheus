package dev.kroma.open

import android.content.Context
import android.content.Intent
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 本地 HTTP 接口：酒馆/脚本通过 http://127.0.0.1:<port> 出图（默认 8081，可在设置里改）。
 *
 * 生成复用 MainActivity.generate()：请求到达时 App 进程必须活着（ApiService 常驻 + 前台服务保活），
 * 且 MainActivity 实例存在（App 至少打开过一次）。参数继承规则：请求没给的字段用 App 当前设置；
 * 只给 prompt 就是「极简」。
 */
object ApiServer {
    const val DEFAULT_PORT = 8081
    /** largest request body accepted (reference/start pictures travel as base64 in the JSON body) */
    private const val MAX_BODY_BYTES = 32 * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
    private const val MAX_REF_IMAGES = 3
    private var server: ServerSocket? = null
    private var runner: Thread? = null

    @Volatile var port = DEFAULT_PORT
    @Volatile var running = false
    @Volatile private var doneAt = 0L      // 图片写盘完成的时刻：generation_time_ms 计到这里（不含收尾/传输）
    @Volatile private var genInfo: String? = null   // 本张的阶段耗时（GenStats：text/refiner/ref/dit/vae），complete 事件带给脚本

    /** 当前接口任务（null = 空闲）。只允许一个，和界面生成共用同一把锁（activity.running） */
    @Volatile private var active: MainActivity.Job? = null
    @Volatile private var lastFile: File? = null
    @Volatile private var lastError: String? = null
    private var latch: CountDownLatch? = null

    /** 同时到达的 /generate 请求先来先到排队（小手机正文生图一轮会同时发多张）：最多 [MAX_QUEUE] 个在等，最多等 [QUEUE_WAIT_MS] */
    private const val MAX_QUEUE = 16
    private const val QUEUE_WAIT_MS = 30 * 60 * 1000L
    private val queue = ApiFifo(MAX_QUEUE)
    /** 超时断开后生成还在用媒体文件的目录：那次生成收尾调 [finish] 时再删 */
    private val pendingDirs = java.util.Collections.synchronizedList(ArrayList<File>())

    /** 局域网开放：监听 0.0.0.0（同一 Wi-Fi 下别的设备也能连）；默认只监听 127.0.0.1 */
    @Volatile var lan = false
        private set

    fun start(ctx: Context) {
        if (running) return
        val pr = ctx.getSharedPreferences("kroma", Context.MODE_PRIVATE)
        val p = pr.getInt("api_port", DEFAULT_PORT)
        port = if (p in 1024..65535) p else DEFAULT_PORT
        lan = pr.getBoolean("api_lan", false)
        try {
            server = ServerSocket(port, 16, InetAddress.getByName(if (lan) "0.0.0.0" else "127.0.0.1"))
        } catch (e: Exception) {
            Logs.add("api: port $port is busy (${e.message})")
            return
        }
        running = true
        runner = Thread {
            while (running) {
                val s = try { server!!.accept() } catch (e: Exception) {
                    // 循环退出以前是静默的：事后无法分辨“没收到请求”和“服务器死了”（hex.40）
                    if (running) Logs.add("api: accept loop ended (${e.message}) — API 已停止接收，重启 App 恢复")
                    break
                }
                Thread { runCatching { handle(ctx, s) }.onFailure { Logs.add("api: handler error: ${it.message}") } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }
        Logs.add("api: listening on ${if (lan) "0.0.0.0" else "127.0.0.1"}:$port")
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
    }

    /** keep() 存下文件后调用：接口任务拿它作为结果 */
    fun noteFile(f: File) { if (active != null) { lastFile = f; doneAt = System.currentTimeMillis() } }
    /** deliver 打包元数据时把 GenStats 的阶段耗时带给接口（complete 事件） */
    fun noteGen(gen: String?) { genInfo = gen }

    /** 当前是否由 8081 触发的生成（历史里标成 api） */
    fun isApi(): Boolean = active != null

    /** 由 generate() 的 finally 调用 */
    fun finish(ok: Boolean, err: String?) {
        synchronized(pendingDirs) { pendingDirs.forEach { runCatching { it.deleteRecursively() } }; pendingDirs.clear() }
        if (active == null) return
        Logs.add("api: job finished (${if (ok) "ok" else "failed: ${err ?: "no picture"}"})")
        lastError = err
        if (!ok && err == null) lastError = "generation failed"
        active = null
        latch?.countDown()
    }

    // ───────────────────────── HTTP ─────────────────────────

    private fun handle(ctx: Context, sock: Socket) {
        sock.use { s ->
            s.soTimeout = 10 * 60 * 1000
            val input = BufferedInputStream(s.getInputStream())
            val out = BufferedOutputStream(s.getOutputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            var contentLength = 0
            while (true) {
                val h = readLine(input) ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Content-Length:", ignoreCase = true)) contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
            }
            var body: ByteArray? = if (contentLength > 0) {
                if (contentLength > MAX_BODY_BYTES) {
                    val b = "{\"type\":\"error\",\"message\":\"request too large\"}".toByteArray()
                    out.write(("HTTP/1.1 413 Payload Too Large\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray())
                    out.write(b)
                    out.flush()
                    return
                }
                readN(input, contentLength)
            } else ByteArray(0)
            when {
                method == "GET" && (path == "/" || path == "/health" || path == "/status") -> sendJson(out, statusJson())
                method == "GET" && path == "/props" -> sendJson(out, propsJson())
                method == "OPTIONS" -> {
                    out.write("HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\nAccess-Control-Allow-Methods: GET,POST,OPTIONS\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    out.flush()
                }
                method == "GET" && path == "/last.png" -> {
                    val f = lastFile
                    if (f != null && f.isFile) {
                        val b = f.readBytes()
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(b); out.flush()
                    } else {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush()
                    }
                }
                method == "POST" && path == "/generate" -> {
                    Logs.add("api: /generate received")
                    val ref = arrayOf(body); body = null      // hand the bytes over so this frame no longer holds them while queued
                    generate(ctx, out, ref)
                }
                else -> {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nContent-Length: 22\r\n\r\n{\"error\":\"not found\"}".toByteArray())
                    out.flush()
                }
            }
        }
    }

    private fun statusJson(): String {
        val act = MainActivity.instance
        return "{\"status\":\"ok\",\"app\":\"Metheus-Qing\",\"version\":\"${BuildConfig.VERSION_NAME}\",\"port\":$port,\"lan\":$lan" +
            ",\"activity\":${act != null},\"busy\":${act?.running == true},\"generating\":${active != null}}" 
    }

    private fun propsJson(): String {
        val act = MainActivity.instance ?: return "{\"error\":\"Metheus-Qing is not running\"}"
        val model = act.prefs.getString("model", "") ?: ""
        val st = act.stepsUi.takeIf { it > 0 } ?: act.prefs.getInt("steps", 8)
        return "{\"model\":\"$model\",\"steps\":$st,\"width\":${act.sizeW},\"height\":${act.sizeH}}" 
    }

    private fun generate(ctx: Context, out: BufferedOutputStream, bodyRef: Array<ByteArray?>) {
        var got = MainActivity.instance
        if (got == null) {
            // 系统会回收后台的 Activity（进程和前台服务都还在）——以前这里直接拒绝且不留日志，
            // 脚本侧表现就是“画完一张就不画了”。hex.40 起：先把 Activity 拉回来再出图
            // （有悬浮窗权限时后台启动不受 Android 10+ 限制；没权限则明确报错）。
            Logs.add("api: no UI instance — relaunching the activity (system recycled it)")
            runCatching { ctx.startActivity(Intent(ctx, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                .onFailure { Logs.add("api: relaunch failed: ${it.message}") }
            val t0 = System.currentTimeMillis()
            while (MainActivity.instance == null && System.currentTimeMillis() - t0 < 6000) Thread.sleep(100)
            got = MainActivity.instance
            if (got == null) {
                Logs.add("api: relaunch did not produce a UI instance in 6 s — refusing")
                sseError(out, "Metheus-Qing is not running and could not start itself. Open the app once (and allow Display-over-other-apps in its settings).")
                return
            }
            Logs.add("api: UI instance back in ${System.currentTimeMillis() - t0} ms")
        }
        var act: MainActivity = got ?: return
        // 本次请求自己的媒体目录（起始图/参考图/蒙版）：同时排队/生成的请求互不覆盖，结束时删掉
        val mediaDir = File(File(act.cacheDir, "api_media"), "q" + java.lang.Long.toString(System.nanoTime(), 36) + "-" + Thread.currentThread().id)
        // 先解析请求：坏请求立刻报错，不占排队位置；请求体可能带多张大图，解析完就放掉，排队期间不留在堆里
        val job = try { buildJob(act, JSONObject(String(bodyRef[0] ?: ByteArray(0), Charsets.UTF_8)), mediaDir) }
        catch (e: Exception) { mediaDir.deleteRecursively(); Logs.add("api: bad request: ${e.message}"); sseError(out, "bad request: ${e.message}"); return }
        finally { bodyRef[0] = null }
        if (job.prompt.isBlank()) { mediaDir.deleteRecursively(); Logs.add("api: rejected empty prompt"); sseError(out, "empty prompt"); return }

        // 同时到达的请求（小手机正文生图一轮会同时发多张）先来先到排队，一次只画一张；界面正在画也等它画完
        val ticket = queue.enqueue()
        if (ticket == null) { mediaDir.deleteRecursively(); Logs.add("api: rejected, queue full"); sseError(out, "busy: $MAX_QUEUE requests are already waiting"); return }
        var head = false; var held = false; var started = false; var done = false
        val tQueued = System.currentTimeMillis()
        try {
            var beat = 0L
            // 轮到：队首、没有接口任务在画（active）、界面也没在画（读当前的界面实例：排队期间它可能被系统重建成另一个）；这几个条件随时在变，所以轮询
            while (!queue.tryAcquire(ticket) { val live = MainActivity.instance ?: act; active == null && !live.running }) {
                if (!running) { fail(out, head, "server stopped"); return }
                val now = System.currentTimeMillis()
                if (now - tQueued > QUEUE_WAIT_MS) { Logs.add("api: queue wait timed out after ${(now - tQueued) / 1000}s"); fail(out, head, "timed out waiting in queue"); return }
                if (!head) { writeHead(out, "text/event-stream; charset=utf-8"); head = true; beat = 0L }
                if (now - beat >= 1000L) {
                    beat = now
                    // 排队中：与正式进度同一形状（另带 queued / queue_position），保活连接，客户端不会当成超时或断线
                    val msg = """{"type":"progress","step":0,"total_steps":${job.steps},"percent":0,"queued":true,"queue_position":${queue.position(ticket)}}"""
                    if (!runCatching { sse(out, msg); out.flush(); true }.getOrDefault(false)) return   // 客户端已断开：让出位置
                }
                Thread.sleep(100)
            }
            held = true
            // 排队期间界面实例可能被系统重建：重新取一次
            act = MainActivity.instance ?: act
            active = job; lastFile = null; lastError = null; doneAt = 0; genInfo = null
            latch = CountDownLatch(1)
            val t0 = System.currentTimeMillis()
            if (!head) { writeHead(out, "text/event-stream; charset=utf-8"); head = true }
            sse(out, """{"type":"progress","step":0,"total_steps":${job.steps},"percent":0}""")
            out.flush()
            act.runOnUiThread { act.generate(listOf(job)) }
            started = true
            if (beat > 0) Logs.add("api: queued request started after ${(System.currentTimeMillis() - tQueued) / 1000}s")
            Logs.add("api: job started (model=${job.model}, ${job.w}×${job.h}, ${job.steps} steps, sampler=${job.sampler ?: "(app)"}, scheduler=${job.scheduler ?: "(app)"}, cfg=${job.cfg ?: "(app)"}, ref=${job.media?.let { (it.mossRefs.isNotEmpty() || it.refFile != null || it.refFiles.isNotEmpty()) } ?: false}${job.media?.mossRefs?.takeIf { it.isNotEmpty() }?.let { "x${it.size}/${job.media?.mossMode ?: "char"}" } ?: ""}, init=${job.media?.initFile != null})")

            val deadline = System.currentTimeMillis() + 30 * 60 * 1000L
            while (System.currentTimeMillis() < deadline) {
                if (latch?.await(200, TimeUnit.MILLISECONDS) == true) break
                val total = act.stepsNow.coerceAtLeast(job.steps)
                val step = act.stepNow.coerceAtLeast(0)
                val pct = if (total > 0) (step * 100 / total).coerceIn(0, 99) else 0
                runCatching { sse(out, """{"type":"progress","step":$step,"total_steps":$total,"percent":$pct}"""); out.flush() }
            }
            if (latch?.count == 1L) {   // 超时：生成还在跑，媒体文件留给它，等那次生成收尾（finish）再删
                Logs.add("api: generation timed out")
                pendingDirs.add(mediaDir)
                runCatching { sse(out, """{"type":"error","message":"timeout after 30 minutes"}"""); out.flush() }
                active = null
                return
            }
            done = true
            // 结果字段先抄到局部：响应编码期间界面若又开始一张，也不会串
            val f = lastFile; val err = lastError; val gi = genInfo; val doneT = doneAt
            if (f != null && f.isFile) {
                val jpeg = job.format == "jpeg"
                val bmp = android.graphics.BitmapFactory.decodeFile(f.path)
                if (bmp != null) {
                    val bw = bmp.width; val bh = bmp.height
                    val imgFmt = if (jpeg) ",\"img\":\"jpeg\"" else ""
                    // jpeg：App 直接编码（体积约为 RGB 的 1/10，脚本免逐像素转换）；默认仍是裸 RGB base64（兼容旧脚本）
                    val b64 = if (jpeg) {
                        val bo = java.io.ByteArrayOutputStream()
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, bo)
                        bmp.recycle()
                        Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
                    } else {
                        val px = IntArray(bw * bh)
                        bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
                        val rgb = ByteArray(bw * bh * 3)
                        var o = 0
                        for (c in px) { rgb[o++] = (c shr 16).toByte(); rgb[o++] = (c shr 8).toByte(); rgb[o++] = c.toByte() }
                        bmp.recycle()
                        Base64.encodeToString(rgb, Base64.NO_WRAP)
                    }
                    // 计时到图片写盘完成（noteFile）为止：不含收尾清理、轮询间隔与本次编码传输
                    val tGen = if (doneT > 0) doneT - t0 else System.currentTimeMillis() - t0
                    // 阶段耗时（与 App 图片信息面板同口径）：纯模型阶段，供脚本展示
                    val stages = gi?.let { g -> runCatching { JSONObject(g) }.getOrNull() }?.let { g ->
                        buildString {
                            g.optDouble("seconds", -1.0).takeIf { it >= 0 }?.let { append(",\"app_seconds\":$it") }
                            g.optDouble("text_encoder_s", -1.0).takeIf { it >= 0 }?.let { append(",\"text_encoder_s\":$it") }
                            g.optDouble("refiner_s", -1.0).takeIf { it >= 0 }?.let { append(",\"refiner_s\":$it") }
                            g.optDouble("ref_s", -1.0).takeIf { it >= 0 }?.let { append(",\"reference_s\":$it") }
                            g.optDouble("dit_s", -1.0).takeIf { it >= 0 }?.let { append(",\"dit_s\":$it") }
                            g.optDouble("vae_s", -1.0).takeIf { it >= 0 }?.let { append(",\"vae_s\":$it") }
                            g.optInt("prompt_tokens", 0).takeIf { it > 0 }?.let { append(",\"prompt_tokens\":$it") }
                        }
                    } ?: ""
                    sse(out, """{"type":"complete","image":"$b64","width":$bw,"height":$bh,"seed":${job.seed ?: 0},"generation_time_ms":$tGen$imgFmt$stages}""")
                } else sse(out, """{"type":"error","message":"could not decode the picture"}""")
            } else {
                sse(out, """{"type":"error","message":"${(err ?: "no picture").replace("\"", "'")}"}""")
            }
            runCatching { out.flush() }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            fail(out, head, "stopped")
        } catch (e: Throwable) {
            Logs.add("api: handler error: ${e.message}")
            fail(out, head, e.message ?: "generation failed")
        } finally {
            // 还没开画就失败（例如客户端在发响应头时已断开）：active 不能留着，否则后面的请求会一直以为有一张在画
            if (!started && active === job) { active = null; latch?.countDown() }
            // 位置一直占到响应读完：下一个请求开始清 lastFile 等结果字段时，这个请求已经用完了它们
            if (held) queue.release() else queue.cancel(ticket)
            if (!started || done) mediaDir.deleteRecursively()      // 超时/中断时生成还在用媒体文件，由 finish 或 6 小时过期清理
        }
    }

    /** 失败时回给客户端：已发过 HTTP 头就只发 error 事件，否则发完整的头 + error */
    private fun fail(out: BufferedOutputStream, head: Boolean, msg: String) {
        val m = msg.replace("\"", "'")
        runCatching { if (head) { sse(out, """{"type":"error","message":"$m"}"""); out.flush() } else sseError(out, msg) }
    }

    /** 请求里的字段优先；没给 / 0 就用 App 当前设置（只给 prompt 就是极简） */
    private fun buildJob(act: MainActivity, req: JSONObject, mediaDir: File): MainActivity.Job {
        val model = req.optString("model", "").ifEmpty { act.prefs.getString("model", "") ?: "krea" }
        // 极简模式读界面滑块的实时值（滞后会导致端口一直用上一次点生成时的旧配置）
        val steps = req.optInt("steps", 0).takeIf { it > 0 } ?: act.stepsUi.takeIf { it > 0 } ?: act.prefs.getInt("steps", 8)
        val w0 = req.optInt("width", 0)
        val h0 = req.optInt("height", 0)
        val size = req.optInt("size", 0)
        // 提示词比例识别开着、提示词（原文）里有白名单比例时：它 > 接口的 aspect_ratio > 原有比例设置
        val rawPrompt = req.optString("prompt", "")
        val promptSize = act.apiPromptRatio(model, rawPrompt, req)
        val (dw, dh) = when {
            promptSize != null -> promptSize
            size > 0 -> size to size
            w0 > 0 && h0 > 0 -> w0 to h0
            else -> {
                val ar = req.optString("aspect_ratio", "").trim()
                if (ar.isNotEmpty()) aspectSize(act, model, ar)
                else if (act.sizeW > 0 && act.sizeH > 0) act.sizeW to act.sizeH
                else act.sizeOf(model, act.prefs.getInt("ratio", 0))
            }
        }
        val w = if (w0 > 0) w0 else dw
        val h = if (h0 > 0) h0 else dh
        val seed = if (req.has("seed") && !req.isNull("seed")) req.optLong("seed") else null
        // LoRA：请求给 loras 就用请求的（["名"] 或 [{"name":..,"pct":..}]）；没给就继承 App 当前加载的（与界面点生成一致）
        val reqLoras = req.optJSONArray("loras")
        val loras: List<Pair<String, Int>> = if (reqLoras != null) (0 until reqLoras.length()).mapNotNull { i ->
            when (val o = reqLoras.opt(i)) {
                is String -> o to 100
                is org.json.JSONObject -> o.optString("name", "").takeIf { it.isNotEmpty() }?.let { it to o.optInt("pct", 100) }
                else -> null
            }
        } else act.loraList(model)
        // 采样器/调度器/CFG/负面（可选）：只对这一张生效（不改 App 里的设置）；turbo8/turbo4 仅 MOSS 有效（其余模型会被校验拒绝）
        val reqSampler = req.optString("sampler", "").trim().takeIf { it.isNotEmpty() }
        val reqSched = req.optString("scheduler", "").trim().takeIf { it.isNotEmpty() }
        val reqCfg = if (req.has("cfg") && !req.isNull("cfg")) {
            val v = req.optDouble("cfg", 0.0)
            if (v.isFinite() && v > 0) v.coerceIn(0.1, 50.0).toFloat() else null
        } else null
        val reqNegative = if (req.has("negative_prompt") && !req.isNull("negative_prompt")) req.optString("negative_prompt", "") else null
        // 关键词自动展开与界面共用同一套函数（对当前模型系列的全部模板生效）；不设长度上限
        val raw = rawPrompt
        val expanded = act.expandPromptFor(model, raw)
        // 参考图 / 起始图（base64 JSON 字段）：每张图的媒体按请求自包含，不读写界面缓存里的参考图/起始图
        val media = parseMedia(act, req, model, mediaDir)
        // MOSS 参考图需要 App 里已装好 SnapRef 适配器与 VAE 编码器（否则生成时会静默退回纯文生图，这里明确报错）；
        // 缺所选模式的 bank 不报错，与界面生成一致：交给 refMode()/SnapRef.bankFor 降级到 char 权重并记日志
        if (model == "moss" && media.mossRefs.isNotEmpty()) {
            val root = act.models.root
            if (!SnapRef.present(root)) throw IllegalArgumentException("moss reference (SnapRef) files are not installed: open the app's MOSS reference box once to download them")
            if (MossGen.encoderDir(root) == null) throw IllegalArgumentException("moss VAE encoder (moss_bundle/vae/fvenc.w) is missing: cannot read the reference picture")
            val mode = media.mossMode ?: "char"
            if (mode == "style" && !SnapRef.has(root, SnapRef.Bank.STYLE)) Logs.add("api: reference_mode=$mode bank missing, read as one character instead")
            if (mode == "multi" && media.mossRefs.size > 1 && !SnapRef.has(root, SnapRef.Bank.MULTI)) Logs.add("api: reference_mode=$mode bank missing, read as one character instead")
        }
        return MainActivity.Job(expanded, steps, seed, w, h, model, loras, raw = raw,
            format = req.optString("format", "rgb").trim().lowercase(), sampler = reqSampler, scheduler = reqSched,
            cfg = reqCfg, negative = reqNegative, media = media)
    }

    /**
     * 本次请求的图片媒体。字段：
     *  init_image / mask / denoise(0..100) 或 denoise_strength(0..1 或 0..100) / fit → 起始图 img2img / 局部重绘 / 扩图
     *  reference_image / reference_mask / reference_strength(0..2 或 0..200%) → MOSS 角色参考（SnapRef），其它模型为编辑参考
     *  reference_images[] → 编辑模型（Klein / Mage-Flow 等）的 1~3 张参考图（MOSS 取第一张作角色参考）
     */
    private fun parseMedia(act: MainActivity, req: JSONObject, model: String, dir: File): JobMedia {
        // 每个请求自己的目录（generate() 建好传进来）：排队的请求之间互不覆盖；半途失败留下的旧目录按 6 小时过期清掉
        runCatching { dir.mkdirs(); dir.parentFile?.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 6 * 3600_000L }?.forEach { it.deleteRecursively() } }
        val init = decodeImage(act, req.opt("init_image"), dir, "init.img")
        val mask = if (init != null) decodeImage(act, req.opt("mask"), dir, "mask.png") else null
        val denoise = when {
            req.has("denoise") && !req.isNull("denoise") -> req.optInt("denoise", 60).coerceIn(0, 100)
            req.has("denoise_strength") && !req.isNull("denoise_strength") -> Math.round(strengthValue(req.opt("denoise_strength"), 60.0, 100.0)).toInt().coerceIn(0, 100)
            else -> null
        }
        val fit = if (req.has("fit")) req.optBoolean("fit", false) else null
        val refStrength: Int? = if (req.has("reference_strength") && !req.isNull("reference_strength")) {
            Math.round(strengthValue(req.opt("reference_strength"), 100.0, 200.0)).toInt().coerceIn(0, 200)
        } else null
        val refs = ArrayList<File>()
        val arr = req.optJSONArray("reference_images")
        val limit = if (model == "moss") SnapRef.MAX_REFS else MAX_REF_IMAGES
        if (arr != null) {
            for (i in 0 until minOf(arr.length(), limit)) {
                decodeImage(act, arr.opt(i), dir, "ref${i + 1}.img")?.let { refs.add(it) }
            }
        }
        val single = decodeImage(act, req.opt("reference_image"), dir, if (model == "moss" || refs.isEmpty()) "ref_single.img" else "ref_extra.img")
        var refFile: File? = null
        var refMaskFile: File? = null
        var refFiles: List<File> = refs
        var mossRefs: List<File> = emptyList()
        var mossMasks: List<File?> = emptyList()
        var mossMode: String? = null
        if (model == "moss") {
            // MOSS: reference_image (if given) is the first reference, reference_images[] the ones after it; up to 4
            // masks: reference_masks[i] for reference i (reference_mask alone: the first reference's)
            val order = (if (single != null) listOf(single) else emptyList()) + refs
            val masksArr = req.optJSONArray("reference_masks")
            val mr = ArrayList<File>(); val mm = ArrayList<File?>()
            for (i in 0 until minOf(order.size, SnapRef.MAX_REFS)) {
                mr.add(order[i])
                val raw = masksArr?.opt(i)?.takeIf { it is String && it.isNotBlank() } ?: if (i == 0) req.opt("reference_mask") else null
                mm.add(decodeImage(act, raw, dir, "ref_mask${i + 1}.png"))
            }
            mossRefs = mr; mossMasks = mm; refFiles = emptyList()
            refFile = mossRefs.firstOrNull(); refMaskFile = mossMasks.firstOrNull()
            mossMode = mossModeOf(req)
        } else if (single != null && refFiles.isEmpty()) {
            refFiles = listOf(single)
        }
        return JobMedia(initFile = init, maskFile = mask, denoisePct = denoise, fit = fit,
            refFile = refFile, refMaskFile = refMaskFile, refStrengthPct = refStrength ?: if (refFile != null) 100 else null,
            refFiles = refFiles, mossRefs = mossRefs, mossMasks = mossMasks, mossMode = mossMode)
    }

    /** MOSS reference_mode: character / separate (multi) / style; "multi_character": true is the older name for separate */
    private fun mossModeOf(req: JSONObject): String = when (req.optString("reference_mode", "").trim().lowercase().replace('-', '_')) {
        "" -> if (req.optBoolean("multi_character", false)) "multi" else "char"
        "char", "character", "same", "same_character", "views", "one" -> "char"
        "multi", "separate", "separate_characters", "multi_character" -> "multi"
        "style" -> "style"
        else -> throw IllegalArgumentException("reference_mode must be character, separate or style")
    }

    /** 强度解析：0..1 的分率（0.6→60%，1.0→100%）或 1 以上的百分数（60→60%，150→150%）；上限 [max] */
    private fun strengthValue(raw: Any?, fallback: Double, max: Double): Double {
        val v = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull() ?: return fallback
            else -> return fallback
        }
        if (!v.isFinite() || v < 0) return fallback
        // 0..2 = 分率（0.6 → 60%，1.0 → 100%，1.5 → 150%）；大于 2 = 百分数（60 → 60%，150 → 150%）
        val pct = if (v <= 2.0) v * 100.0 else v
        return pct.coerceIn(0.0, max)
    }

    /** base64 / data URL 图片 → 本次请求临时文件（不覆盖界面缓存）；解析失败抛 IllegalArgumentException */
    private fun decodeImage(act: MainActivity, raw: Any?, dir: File, name: String): File? {
        val s = (raw as? String)?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (s.length > MAX_IMAGE_BYTES * 2) throw IllegalArgumentException("$name: image too large")
        val b64 = if (s.startsWith("data:")) {
            val idx = s.indexOf("base64,")
            if (idx < 0) throw IllegalArgumentException("$name: data URL must be base64")
            s.substring(idx + 7)
        } else s
        val clean = b64.replace(Regex("\\s+"), "")
        if (clean.isEmpty()) throw IllegalArgumentException("$name: empty image data")
        val bytes = try { android.util.Base64.decode(clean, android.util.Base64.DEFAULT) } catch (e: Exception) { throw IllegalArgumentException("$name: invalid base64") }
        if (bytes.isEmpty()) throw IllegalArgumentException("$name: empty image")
        if (bytes.size > MAX_IMAGE_BYTES) throw IllegalArgumentException("$name: image too large (${bytes.size} bytes, max $MAX_IMAGE_BYTES)")
        val opt = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opt)
        if (opt.outWidth <= 0 || opt.outHeight <= 0) throw IllegalArgumentException("$name: not a readable image")
        runCatching { dir.mkdirs() }
        val f = File(dir, name)
        f.writeBytes(bytes)
        return f
    }

    /** aspect_ratio "w:h" → (w, h)：App 常用比例直接用 App 自己的档位（sizeOf 已按模型上限处理）；其它按长边 1344、16 的倍数换算 */
    private fun aspectSize(act: MainActivity, model: String, ar: String): Pair<Int, Int> {
        val norm = ar.replace("：", ":").replace("×", ":").replace("*", ":").replace("x", ":")
        val idx = act.RATIOS.indexOfFirst { it.first == norm }
        if (idx >= 0) return act.sizeOf(model, idx)
        val m = Regex("^(\\d+)\\s*:\\s*(\\d+)$").find(norm) ?: return act.sizeOf(model, act.prefs.getInt("ratio", 0))
        val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
        if (a <= 0 || b <= 0) return act.sizeOf(model, act.prefs.getInt("ratio", 0))
        fun r16(v: Double) = (Math.round(v / 16.0) * 16).toInt().coerceAtLeast(256)
        return if (a >= b) 1344 to r16(1344.0 * b / a) else r16(1344.0 * a / b) to 1344
    }

    // ───────────────────────── 工具 ─────────────────────────

    private fun writeHead(out: BufferedOutputStream, type: String) {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
        out.flush()
    }

    private fun sendJson(out: BufferedOutputStream, json: String) {
        val b = json.toByteArray()
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(b); out.flush()
    }

    private fun sse(out: BufferedOutputStream, json: String) {
        out.write("data: $json\n\n".toByteArray())
    }

    private fun sseError(out: BufferedOutputStream, msg: String) {
        writeHead(out, "text/event-stream; charset=utf-8")
        runCatching { sse(out, """{"type":"error","message":"${msg.replace("\"", "'")}"}"""); out.flush() }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = input.read(b, off, n - off); if (r < 0) break; off += r }
        return b
    }
}

/**
 * `/generate` 的先来先到排队（纯逻辑，便于单测）：[enqueue] 领号，[tryAcquire] 在「轮到它（队首）且没有生成在跑」时占到位置，
 * 占到的位置一直用到 [release]（响应写完才让出，结果字段在它读完前不被下一个覆盖）；没占到就离开的用 [cancel]。
 */
internal class ApiFifo(private val max: Int) {
    private val lock = Object()
    private val wait = ArrayDeque<Long>()
    private var next = 0L
    private var busy = false
    /** 领号；已在等的达到 [max] 个时返回 null */
    fun enqueue(): Long? = synchronized(lock) { if (wait.size >= max) null else (++next).also { wait.addLast(it) } }
    /** 排队中放弃 */
    fun cancel(ticket: Long) { synchronized(lock) { wait.remove(ticket); lock.notifyAll() } }
    /** 轮到 [ticket] 且 [idle]（没有生成在跑）时占到位置；用到 [release] */
    fun tryAcquire(ticket: Long, idle: () -> Boolean): Boolean = synchronized(lock) {
        if (wait.peekFirst() == ticket && !busy && idle()) { wait.removeFirst(); busy = true; true } else false
    }
    fun release() { synchronized(lock) { busy = false; lock.notifyAll() } }
    /** 还在等的第几个（1 = 下一个就是它）；不在队列里为 0 */
    fun position(ticket: Long): Int = synchronized(lock) { var i = 1; for (t in wait) { if (t == ticket) return i; i++ }; 0 }
    val waiting: Int get() = synchronized(lock) { wait.size }
    val held: Boolean get() = synchronized(lock) { busy }
}
