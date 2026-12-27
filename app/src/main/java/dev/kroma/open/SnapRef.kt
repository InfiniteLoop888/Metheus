package dev.kroma.open

import android.graphics.Bitmap
import java.io.File
import java.security.MessageDigest

/**
 * SnapRef Moss v4 (0ppxnhximxr / ArcAnima, Apache 2.0): pictures of characters and/or styles that MOSS-Image reads once and draws again in a new scene.
 *
 * The files (moss_bundle/snapref) are made on the phone from the release's one file, fetched from its makers when the reference is first
 * asked for (LoraImport.convertSnapRef): the adapter holds three banks, each its own reading LoRA folder, role vector and drawing file --
 *  - [Bank.CHAR]  character (the first character_rank ranks, gated by character.lam): one character, one or more views, or one style;
 *  - [Bank.STYLE] style (all ranks, gated by lam): the full style arm of the adapter. The v4 node adds a second, independently normalised
 *                 read on top of the character read for "Character & Style" and mixed "Mix" cards; the engine here reads one bank per pass;
 *  - [Bank.MULTI] separate characters (multi.read/multi.draw, multi.lam, multi.role): one picture per person, two to four people.
 * Several pictures of one pass are read one by one (each alone through the blocks) and their keys and values are joined into one cache file
 * ([MossRefKv]); the picture then attends to all the references together, exactly as SnapRef Moss does for "Same character" and "Separate characters".
 *
 * The pictures as read (every layer's keys and values, 0.3 to 1 GB each) stay in cache/p_<key>.kv beside them (the key names the picture, model,
 * LoRA set and bank), and the joined file in cache/m_<hash of the keys>.kv, so the next pictures with the same references, model and LoRAs start
 * at once; the prompt, seed, size and strength do not matter to them. A pass drops whatever in cache/ it does not use.
 */
object SnapRef {
    const val REPO = "0ppxnhximxr/SnapRef-Moss-v4"
    const val FILE = "snapref_moss_v4_fp8.safetensors"
    const val URL = "https://huggingface.co/$REPO/resolve/6f274820fce56ba6ab8cf9bc03b631057bd6de9f/$FILE"
    const val SHA = "b8ab715273184e04524ac20be11fde44883d8a54acb3a330a5953fae3584eae9"
    const val MB = 706; const val NAME = "SnapRef Moss v4"
    /** the most pictures one pass reads (SnapRef Moss: four character references) */
    const val MAX_REFS = 4
    /** written last by the conversion: with it, every bank the adapter has is ready */
    const val VERSION_FILE = "v2"
    /** a conversion's staging folder and the backup of the banks it replaces. Neither is read-cache: [cacheFiles] must not
     *  delete them, because a conversion may be writing them right now. */
    const val STAGE = ".stage"
    const val OLD = ".old"
    /** written in [OLD] after every old bank is backed up: from then on bank-named files in the adapter's folder are new ones */
    const val BACKUP_DONE = ".backed"
    /** written in [OLD] with [BACKUP_DONE]: only while it is here may recovery discard bank-named files as the unfinished
     *  replacement's. It goes before the first old bank is put back, so a kill mid-restore can never discard restored banks. */
    const val DISCARD = ".discard"
    /** written in the adapter's folder after [VERSION_FILE] and before [OLD] is touched: the replacement is committed, so
     *  [OLD] holds only deletable garbage. Removed last, once [OLD] is completely gone, so a kill is idempotently retried. */
    const val COMMIT = ".committed"
    fun version(root: File) = File(dir(root), VERSION_FILE)
    fun stage(d: File) = File(d, STAGE)
    fun backup(d: File) = File(d, OLD)
    fun backupDone(d: File) = File(backup(d), BACKUP_DONE)
    fun discard(d: File) = File(backup(d), DISCARD)
    fun committed(d: File) = File(d, COMMIT)
    /** leftovers of a conversion the system killed: accounted for apart from the adapter, cleaned at a safe point */
    fun leftovers(d: File) = listOf(stage(d), backup(d), committed(d)).filter { it.exists() }
    fun isLeftover(f: File) = f.name == STAGE || f.name == OLD || f.name == COMMIT

    /** One bank of the adapter: its reading LoRA folder, drawing file and role vector inside [dir] */
    enum class Bank(val id: String, val readDir: String, val drawFile: String, val roleFile: String) {
        CHAR("char", "read", "snapref_draw.bin", "role.f32"),
        STYLE("style", "read_style", "snapref_draw_style.bin", "role_style.f32"),
        MULTI("multi", "read_multi", "snapref_draw_multi.bin", "role_multi.f32"),
    }

    fun dir(root: File) = File(root, "moss_bundle/snapref")
    fun draw(root: File, bank: Bank = Bank.CHAR) = File(dir(root), bank.drawFile)
    fun readDir(root: File, bank: Bank = Bank.CHAR) = File(dir(root), bank.readDir)
    fun roleFile(root: File, bank: Bank = Bank.CHAR) = File(dir(root), bank.roleFile)
    private fun cache(root: File) = File(dir(root), "cache")
    /** a picture's read file, named by what it was read from: the same picture, model, LoRAs and bank reuse it wherever it sits in the list */
    private fun picKv(root: File, key: String) = File(cache(root), "p_$key.kv")
    /** the joined file of [keys] in order */
    private fun mergedKv(root: File, keys: List<String>) = File(cache(root), "m_${sha(keys.joinToString("|"))}.kv")
    /** the character bank's files are there: the adapter can be read with. An older single-bank conversion has exactly these files
     *  (same read/, snapref_draw.bin, role.f32) and no [VERSION_FILE], so it is kept as it is: character reads work without
     *  downloading the 706 MB source again, and only the style / separate-character banks ask for the v4 conversion. */
    fun present(root: File) = draw(root).isFile && roleFile(root).isFile && File(readDir(root), "info.json").isFile
    /** whether this adapter has [bank] (CHAR always when it is present at all) */
    fun has(root: File, bank: Bank) = present(root) && (bank == Bank.CHAR || draw(root, bank).isFile && roleFile(root, bank).isFile && File(readDir(root, bank), "info.json").isFile)
    /** what the disk really holds: an older single-bank conversion (usable as CHAR), a v4 installation with a bank missing
     *  (a replacement cut short or a file removed by hand), or the complete adapter. The dialog wording follows this. */
    enum class Install { NONE, LEGACY, INCOMPLETE, READY }
    fun install(root: File): Install = when {
        !present(root) -> Install.NONE
        !version(root).isFile -> Install.LEGACY
        Bank.values().any { it != Bank.CHAR && !has(root, it) } -> Install.INCOMPLETE
        else -> Install.READY
    }
    /** the bank a mode and a picture count are read with: "same character" (Character) or one picture: CHAR; "multi"/"separate" with two or more and the
     *  multi-person part of the adapter: MULTI; "style": STYLE. A missing bank falls back to CHAR (the caller logs it). */
    fun bankFor(root: File, mode: String, pictures: Int): Bank = when (mode) {
        "style" -> if (has(root, Bank.STYLE)) Bank.STYLE else Bank.CHAR
        "multi", "separate" -> if (pictures > 1 && has(root, Bank.MULTI)) Bank.MULTI else Bank.CHAR
        else -> Bank.CHAR
    }
    private val LEGACY = listOf("ref.kv", "ref.key", "ref.kv.part", "merged.kv", "merged.key", "merged.kv.part")
    /** the read cache only: the per-picture K/V files in cache/ and an older conversion's single-file cache beside it */
    internal fun cacheFiles(d: File): List<File> =
        (File(d, "cache").listFiles()?.toList() ?: emptyList()) + LEGACY.map { File(d, it) }.filter { it.isFile }
    /** everything read for references is gone (the legacy single-file cache too) */
    fun forget(root: File) = forgetDir(dir(root))
    internal fun forgetDir(d: File) { cacheFiles(d).forEach { it.deleteRecursively() } }

    // ---------------------------------------------------------------- the picture, as the adapter's training prepared it (its core/imaging.py)
    const val MAX_PIXELS = 524_288          // 2,048 tokens of 16 x 16
    /** the size a [w] x [h] picture is read at: its shape kept, never enlarged, both sides multiples of 16 */
    fun sizeFor(w: Int, h: Int): Pair<Int, Int> {
        val s = minOf(1.0, Math.sqrt(MAX_PIXELS.toDouble() / (w.toDouble() * h)))
        return maxOf(16, (w * s).toInt() / 16 * 16) to maxOf(16, (h * s).toInt() / 16 * 16)
    }
    /** [px] opaque pixels [w] x [h] (multiples of 16); [keep] the 16 x 16 tokens that hold the character, all of them when nothing says otherwise */
    class Pic(val px: IntArray, val w: Int, val h: Int, val keep: IntArray) { val rh get() = h / 16; val rw get() = w / 16 }

    /** [argb] [w] x [h], its transparency put on white; what is transparent, or not in [paint] (0..255 a pixel, the painted character), is
     *  still seen while the picture is read but not kept */
    fun prepare(argb: IntArray, w: Int, h: Int, paint: IntArray? = null): Pic {
        val (rw, rh) = sizeFor(w, h); val s = maxOf(rw.toDouble() / w, rh.toDouble() / h)
        val nw = maxOf(rw, Math.ceil(w * s).toInt()); val nh = maxOf(rh, Math.ceil(h * s).toInt())
        // the fourth channel carries the mask through the same resize and cut
        val on = IntArray(w * h) { i -> val p = argb[i]; val a = p ushr 24
            fun c(sh: Int) = if (a == 255) (p shr sh) and 255 else (((p shr sh) and 255) * a + 255 * (255 - a) + 127) / 255
            (minOf(a, paint?.get(i) ?: 255) shl 24) or (c(16) shl 16) or (c(8) shl 8) or c(0) }
        val masked = on.any { (it ushr 24) < 250 }
        val big = resize(on, w, h, nw, nh); val x0 = (nw - rw) / 2; val y0 = (nh - rh) / 2
        val cut = IntArray(rw * rh) { i -> big[(y0 + i / rw) * nw + x0 + i % rw] }
        val tw = rw / 16; val sum = LongArray(tw * (rh / 16)); for (i in cut.indices) sum[i / rw / 16 * tw + i % rw / 16] += (cut[i] ushr 24).toLong()
        val all = IntArray(sum.size) { it }
        val keep = if (!masked) all else all.filter { sum[it] * 2 >= 255L * 256 }.ifEmpty { all.filter { sum[it] > 0 } }.ifEmpty { all.toList() }.toIntArray()
        for (i in cut.indices) cut[i] = cut[i] or (0xFF shl 24)
        return Pic(cut, rw, rh, keep)
    }
    /** Pillow's LANCZOS on four 8-bit channels, one direction after the other */
    private fun resize(src: IntArray, w: Int, h: Int, nw: Int, nh: Int): IntArray {
        fun sinc(x: Double) = if (x == 0.0) 1.0 else Math.sin(Math.PI * x) / (Math.PI * x)
        fun line(inN: Int, outN: Int): Array<Pair<Int, DoubleArray>> { val sc = inN.toDouble() / outN; val fs = maxOf(sc, 1.0); val sup = 3 * fs
            return Array(outN) { x -> val c = (x + 0.5) * sc; val lo = maxOf((c - sup + 0.5).toInt(), 0); val hi = minOf((c + sup + 0.5).toInt(), inN)
                val k = DoubleArray(hi - lo) { val d = (it + lo - c + 0.5) / fs; if (d > -3 && d < 3) sinc(d) * sinc(d / 3) else 0.0 }; val t = k.sum(); for (i in k.indices) k[i] /= t; lo to k } }
        fun pass(a: IntArray, n: Int, outN: Int, m: Int, step: Int, row: Int, ostep: Int, orow: Int): IntArray {
            val ks = line(n, outN); val o = IntArray(outN * m)
            for (j in 0 until m) for (x in 0 until outN) { val (lo, k) = ks[x]; var v = 0
                for (sh in intArrayOf(24, 16, 8, 0)) { var t = 0.0; for (i in k.indices) t += k[i] * ((a[j * row + (lo + i) * step] ushr sh) and 255)
                    v = v or (Math.floor(t + 0.5).toInt().coerceIn(0, 255) shl sh) }
                o[j * orow + x * ostep] = v }
            return o
        }
        val a = if (nw == w) src else pass(src, w, nw, h, 1, w, 1, nw)
        return if (nh == h) a else pass(a, h, nh, nw, nw, 1, nw, 1)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun sha(s: String) = hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))

    /**
     * The references ready to draw with ([pics], one to [MAX_REFS]): each read on its own with [bank] and its reading LoRA, then all joined into
     * one cache file the engine attends to (a single picture is used as read, with no copy). A picture read before with the same model, LoRA set
     * and bank is not read again. [set]: the LoRAs the picture is drawn with (the bank's reading one goes after them). [full]: called with
     * (needed, free) bytes when there is no room for it, which ends the run. [onRef] (i, n): picture i of n starts being read; [onBlock] (i, b): its block b.
     */
    fun open(root: File, g: MossGen, eng: File, pics: List<Pic>, bank: Bank, set: List<Pair<File, Float>>, enc: File, free: Long, full: (Long, Long) -> Nothing,
             stopped: () -> Boolean, log: (String) -> Unit, onRef: (Int, Int) -> Unit = { _, _ -> }, onBlock: (Int, Int) -> Unit = { _, _ -> }): Engine.MossRef {
        require(pics.size in 1..MAX_REFS) { "1 to $MAX_REFS reference pictures" }
        require(has(root, bank)) { "the ${bank.id} part of the SnapRef adapter is not installed" }
        cache(root).mkdirs()
        // an older conversion's cache sits beside cache/ and is never read again (it can be close to a GB).
        // [free] was read by the caller before these deletes: count what they release, or the first pass reports "not enough storage"
        var freed = 0L
        for (n in LEGACY) { val f = File(dir(root), n); val len = f.length(); if (f.delete()) freed += len }
        // in a folder of its own: beside the drawing set it would take that one's place in the engine's LoRA cache
        val rs = LoraSet.write(File(dir(root), ".read_set_${bank.id}.txt"), set + (readDir(root, bank) to 1f))
        val w0 = File(eng, "weights_b0.f16"); val drawF = draw(root, bank); val roleF = roleFile(root, bank)
        val stamp = "|${eng.absolutePath}|${w0.length()}|${w0.lastModified()}|${LoraSet.tag(rs)}|${bank.id}|${roleF.length()}|${roleF.lastModified()}|${drawF.length()}|${drawF.lastModified()}"
        fun keyOf(pic: Pic): String {
            val md = MessageDigest.getInstance("SHA-256"); val bb = java.nio.ByteBuffer.allocate(4 * (pic.px.size + pic.keep.size))
            pic.px.forEach { bb.putInt(it) }; pic.keep.forEach { bb.putInt(it) }; md.update(bb.array())
            md.update("|${pic.w}x${pic.h}$stamp".toByteArray()); return hex(md.digest())
        }
        val keys = pics.map { keyOf(it) }
        val c = cache(root).apply { mkdirs() }
        val kvs = keys.map { picKv(root, it) }
        val mf = if (pics.size > 1) mergedKv(root, keys) else null
        // what this pass keeps; anything else in cache/ (other pictures, an earlier join, the old index-named files) goes now,
        // and the room it took is what the new reads can use
        val keep = (kvs + listOfNotNull(mf)).map { it.name }.toSet()
        // re-read the free space after the deletes above ([free] is from before them); JVM unit tests have no StatFs
        var avail = runCatching { android.os.StatFs(root.absolutePath).availableBytes }.getOrDefault(free + freed)
        c.listFiles()?.forEach { f ->
            if (f.name !in keep) { val len = if (f.isFile) f.length() else 0L; if (f.deleteRecursively()) avail += len }
        }
        for (i in pics.indices) {
            val pic = pics[i]; val vf = kvs[i]
            if (vf.isFile) continue
            val part = File(vf.path + ".part"); part.delete()
            // the engine writes its own .part beside the file and renames it: both exist for a moment
            val need = MossRefKv.fileSize(pic.keep.size); val room = 2 * need + SLACK
            if (avail < room) full(room, avail)
            avail -= need
            onRef(i, pics.size)
            val t0 = System.currentTimeMillis()
            val lat = KleinGen.encodeStart(Bitmap.createBitmap(pic.px, pic.w, pic.h, Bitmap.Config.ARGB_8888), enc, pic.w, pic.h, log) ?: error("the reference picture could not be encoded")
            val roleBytes = roleF.readBytes(); require(roleBytes.size >= MossGen.D * 4) { "the ${bank.id} role vector is damaged (${roleBytes.size} bytes): prepare the reference files again" }
            val rb = java.nio.ByteBuffer.wrap(roleBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN); val role = FloatArray(MossGen.D) { rb.getFloat(it * 4) }
            val r = g.readRef(lat, pic.rh, pic.rw, pic.keep, role, rs, drawF, vf, { b -> onBlock(i, b) })
            if (r == null) { vf.delete(); part.delete(); if (stopped()) throw InterruptedException("stopped"); error("the reference picture ${i + 1} could not be read" + Engine.lastErr().let { if (it.isEmpty()) "" else " ($it)" }) }
            r.close()
            log("  reference ${i + 1}/${pics.size}: ${pic.w}x${pic.h}, ${pic.keep.size} of ${pic.rh * pic.rw} tokens kept, ${vf.length() shr 20} MB · ${(System.currentTimeMillis() - t0) / 1000.0}s")
        }
        val open = { f: File -> Engine.openMossRef(f, drawF) }
        if (pics.size == 1) return open(kvs[0]) ?: error("the reference picture could not be opened (${Engine.lastErr()})")
        if (mf!!.isFile) open(mf)?.let { log("  reference: ${pics.size} pictures joined, the join kept from before"); return it }
        val total = pics.sumOf { it.keep.size }
        val need = MossRefKv.fileSize(total); val room = need + SLACK
        if (avail < room) full(room, avail)
        val t0 = System.currentTimeMillis()
        log("  reference: joining ${pics.size} pictures, ${total} tokens, ${need shr 20} MB")
        MossRefKv.merge(kvs, mf)
        log("  reference: joined · ${(System.currentTimeMillis() - t0) / 1000.0}s")
        return open(mf) ?: error("the joined reference could not be opened (${Engine.lastErr()})")
    }
    private const val SLACK = 100L shl 20
}
