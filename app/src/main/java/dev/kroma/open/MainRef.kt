package dev.kroma.open

import android.app.AlertDialog
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.kroma.open.MainActivity.Companion.PICK_MOSS_REF
import java.io.File
import kotlin.concurrent.thread

/** MOSS-Image's reference pictures (SnapRef Moss v4): up to four, each with what of it is kept, and the mode they are read in. Apart from the start image, which can be used with them */
internal const val REF_MAX = SnapRef.MAX_REFS
private val REF_MODES = listOf("char", "multi", "style")
/** the reference slots 1..4 in the app's cache: moss_ref_1.img ... moss_ref_mask_1.png (the single slot of older versions is slot 1) */
internal fun MainActivity.refSlotFile(i: Int) = File(cacheDir, "moss_ref_${i + 1}.img")
internal fun MainActivity.refSlotMask(i: Int) = File(cacheDir, "moss_ref_mask_${i + 1}.png")
private fun MainActivity.migrateRefs() {
    val old = File(cacheDir, "moss_ref.img")
    if (old.isFile && !refSlotFile(0).isFile) { old.renameTo(refSlotFile(0)); val m = File(cacheDir, "moss_ref_mask.png"); if (m.isFile) m.renameTo(refSlotMask(0)) }
}
/** one reference picture as the app holds it: its file and its painted mask (null: the whole picture); [slot] -1 for an API job's own */
internal class RefItem(val slot: Int, val file: File, val mask: File?)
/** the references of the job about to run: the API job's own ordered list, or the screen's slots in order */
internal fun MainActivity.refItems(): List<RefItem> {
    val m = apiMedia
    if (m != null) {
        val fs = (if (m.mossRefs.isNotEmpty()) m.mossRefs else listOfNotNull(m.refFile)).filter { it.isFile }.take(REF_MAX)
        val ms = if (m.mossMasks.isNotEmpty()) m.mossMasks else listOf(m.refMaskFile)
        return fs.mapIndexed { i, f -> RefItem(-1, f, ms.getOrNull(i)?.takeIf { it.isFile }) }
    }
    if (apiTask != null) return emptyList()
    migrateRefs()
    return (0 until REF_MAX).mapNotNull { i -> refSlotFile(i).takeIf { it.isFile }?.let { RefItem(i, it, refSlotMask(i).takeIf { x -> x.isFile }) } }
}
/** "char" (one character, one or more views, or one style without the style bank), "multi" (separate characters: one picture each), "style" (the style alone) */
internal fun MainActivity.refMode(): String = apiMedia?.let { it.mossMode ?: "char" } ?: prefs.getString("ref_mode", "char").orEmpty().let { if (it in REF_MODES) it else "char" }
private fun MainActivity.apiRefMode() = apiMedia?.mossMode ?: "char"
internal fun MainActivity.refStrength() = apiMedia?.let { (it.refStrengthPct ?: 100).coerceIn(0, 200) } ?: prefs.getInt("ref_strength", 100)

/** the reference's own buttons carry the in-flight state: [DlCtl] is IDLE while a conversion runs */
private fun MainActivity.refButton(s: String, act: () -> Unit) = button(s) { if (!running && !LoraImport.converting) act() }.apply { isEnabled = !LoraImport.converting }
/** hold the screen's controls during a conversion and give them back at its end ([showDownloadRow] only knows about downloads) */
private fun MainActivity.refBusy(on: Boolean) = runOnUiThread {
    goRow?.visibility = if (on || DlCtl.state == DlCtl.RUNNING) View.GONE else View.VISIBLE
    fun walk(v: View) { if (v is Button || v.isClickable) v.isEnabled = !on; if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i)) }
    refBoxV?.let { walk(it) }
}

internal fun modeName(mode: String) = when (mode) { "multi" -> R.string.moss_ref_mode_multi; "style" -> R.string.moss_ref_mode_style; else -> R.string.moss_ref_mode_char }
private fun modeHint(mode: String) = when (mode) { "multi" -> R.string.moss_ref_mode_multi_hint; "style" -> R.string.moss_ref_mode_style_hint; else -> R.string.moss_ref_mode_char_hint }

/** the references' part of the main screen */
internal fun MainActivity.refBox(): View = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    fun add(v: View) = addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (childCount > 0) topMargin = px(8) })
    val ui = apiMedia == null && apiTask == null
    val items = refItems()
    if (ui) {
        val free = (0 until REF_MAX).count { !refSlotFile(it).isFile }
        if (free > 0) add(refButton(tr(if (items.isEmpty()) R.string.moss_ref_add else R.string.moss_ref_add_more, items.size, REF_MAX)) {
            if (!SnapRef.present(models.root)) refAskFiles() else offerFiles("MOSS-Image", mossEncoder()) { pickPictures(free, PICK_MOSS_REF) } })
    } else if (items.isNotEmpty()) add(note(tr(R.string.moss_ref_api_note, items.size, tr(modeName(apiRefMode())))))
    if (items.isEmpty()) return@apply
    if (ui && !SnapRef.present(models.root)) { add(refButton(tr(R.string.moss_ref_prepare)) { refAskFiles() }); return@apply }
    val mode = if (ui) refMode() else apiRefMode()
    if (ui) {
        val (modeRow, _) = dropdown(tr(R.string.moss_ref_mode), REF_MODES.map { tr(modeName(it)) }, REF_MODES.indexOf(refMode()).coerceAtLeast(0), REF_MODES.map { tr(modeHint(it)) }) { i ->
            if (running) return@dropdown
            val m = REF_MODES[i]
            // switching does not nag for a download: a missing bank is shown below the bank line, and the pass reads it with the character bank
            prefs.edit().putString("ref_mode", m).apply(); Logs.add("reference mode: $m"); route() }
        add(modeRow)
    }
    // the pictures in order, a tick on those only partly read
    val strip = LinearLayout(this@refBox).apply { orientation = LinearLayout.HORIZONTAL }
    items.forEachIndexed { idx, item ->
        val cell = FrameLayout(this@refBox).apply {
            layoutParams = LinearLayout.LayoutParams(px(84), px(84)).apply { marginEnd = px(8) }
            background = round(CARD, 10)
            if (item.slot >= 0) { isClickable = true; isFocusable = true; setOnClickListener { refSlotMenu(item, idx + 1) } }
        }
        cell.addView(ImageView(this@refBox).apply { thumbOf(item.file, px(160))?.let { b -> setImageBitmap(b) }; scaleType = ImageView.ScaleType.CENTER_CROP },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (item.mask != null) cell.addView(TextView(this@refBox).apply { text = "✓"; textSize = 12f; setTextColor(Color.WHITE); setShadowLayer(3f, 0f, 0f, Color.BLACK) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { marginEnd = px(4); bottomMargin = px(2) })
        strip.addView(cell)
    }
    add(HorizontalScrollView(this@refBox).apply { isHorizontalScrollBarEnabled = false; addView(strip) })
    val bank = SnapRef.bankFor(models.root, mode, items.size)
    add(note(tr(R.string.moss_ref_bank, tr(modeName(mode)), items.size, bankName(bank))))
    if (ui) {
        // the mode needs a v4 bank that is not installed (an older single-bank conversion has only the character one): say so here
        val needBank = if (mode == "style") SnapRef.Bank.STYLE else if (mode == "multi" && items.size > 1) SnapRef.Bank.MULTI else null
        if (needBank != null && bank != needBank) {
            add(note(tr(if (SnapRef.install(models.root) == SnapRef.Install.INCOMPLETE) R.string.moss_ref_missing_bank_v4
                else R.string.moss_ref_missing_bank, tr(modeName(mode)))))
            add(refButton(tr(R.string.moss_ref_prepare)) { refAskFiles() })
        }
        val steps = listOf(25, 50, 75, 100, 125, 150, 175, 200).let { if (refStrength() in it) it else (it + refStrength()).sorted() }
        add(dropdown(tr(R.string.moss_ref_strength), steps.map { strengthOf(it) }, steps.indexOf(refStrength()).coerceAtLeast(0)) { if (!running) prefs.edit().putInt("ref_strength", steps[it]).apply() }.first)
    }
}

private fun bankName(b: SnapRef.Bank) = when (b) { SnapRef.Bank.STYLE -> "style"; SnapRef.Bank.MULTI -> "multi"; else -> "char" }

/** what can be done with one reference: paint what is kept (or read it whole), or remove it */
private fun MainActivity.refSlotMenu(it: RefItem, n: Int) {
    if (it.slot < 0) return
    val labels = arrayOf(tr(if (it.mask != null) R.string.moss_ref_painted else R.string.moss_ref_whole), tr(R.string.moss_ref_remove))
    AlertDialog.Builder(this).setTitle(tr(R.string.moss_ref_picture, n)).setItems(labels) { _, w ->
        if (running) return@setItems
        if (w == 0) maskDialog(it.file, refSlotMask(it.slot), R.string.moss_ref_paint_hint)
        else { it.file.delete(); refSlotMask(it.slot).delete()
            if (refItems().isEmpty()) SnapRef.forget(models.root)          // nothing left to reuse: the read files can be large
            Logs.add("reference removed: ${refItems().size} left"); route() }
    }.show()
}

/** the picture encoder a reference is read with, when neither MOSS-Image nor Klein has one here (MOSS-Image's first downloads came without it) */
private fun MainActivity.mossEncoder(): List<Models.Item> =
    if (MossGen.encoderDir(models.root) != null) emptyList() else chip?.let { c -> models.missing(models.allFilesOf("moss", c).filter { it.path.startsWith("moss_bundle/vae/") }) }.orEmpty()

/** the adapter is fetched the first time a reference is asked for: what it is and its size first. When only an older single-bank
 *  conversion is here, say that this one download adds the style and separate-character banks; when the source file is already on
 *  the phone (an interrupted attempt left it), nothing is downloaded, it is converted as it is. */
private fun MainActivity.refAskFiles() {
    if (LoraImport.converting) return
    val enc = ((mossEncoder().sumOf { it.size } + 999_999) / 1_000_000).toInt()
    val haveSrc = File(SnapRef.dir(models.root), SnapRef.FILE).isFile
    val state = SnapRef.install(models.root)
    val msg = when {
        haveSrc -> tr(R.string.moss_ref_convert_note) + "\n" + tr(R.string.moss_ref_size) + "\n" + tr(R.string.moss_ref_cache_note)
        state == SnapRef.Install.INCOMPLETE -> tr(R.string.moss_ref_repair, SnapRef.MB) + "\n" + tr(R.string.moss_ref_cache_note)
        state == SnapRef.Install.LEGACY -> tr(R.string.moss_ref_upgrade, SnapRef.MB) + "\n" + tr(R.string.moss_ref_cache_note)
        else -> tr(R.string.moss_ref_about, SnapRef.MB) + "\n\n" + tr(R.string.moss_ref_size) + "\n" + tr(R.string.moss_ref_cache_note)
    } + if (enc > 0) "\n\n+ MOSS-Image VAE encoder: $enc MB" else ""
    val ok = when {
        haveSrc -> tr(R.string.moss_ref_convert)
        state == SnapRef.Install.INCOMPLETE -> tr(R.string.moss_ref_prepare)
        else -> tr(R.string.download, "${SnapRef.MB + enc} MB")
    }
    AlertDialog.Builder(this).setTitle(tr(R.string.moss_ref_storage)).setMessage(msg)
        .setPositiveButton(ok) { _, _ -> refDownload() }
        .setNegativeButton(tr(R.string.cancel), null).show()
}

/** the adapter from its makers' repository, checked and turned into the engine's files; Pause and Cancel as for a LoRA ([DlCtl]) */
internal fun MainActivity.refDownload() {
    if (DlCtl.state == DlCtl.RUNNING || LoraImport.converting || !LoraImport.beginSnapRefWork()) return
    val dir = SnapRef.dir(models.root).apply { mkdirs() }; val src = File(dir, SnapRef.FILE)
    DlCtl.begin(File(dir, SnapRef.FILE + ".part")) { refDownload() }; showDownloadRow()
    thread {
        try {
            // the file (706 MB) and beside it what is made of it: three banks of fp16 weights, about 1.8 GB, plus the old conversion's files if any
            val need = (4L * SnapRef.MB + 200) shl 20
            if (!src.isFile && models.freeBytes() + File(dir, SnapRef.FILE + ".part").length() < need) error(tr(R.string.moss_ref_no_room, gb(need), gb(models.freeBytes())))
            try {
                mossEncoder().let { enc -> if (enc.isNotEmpty()) models.download(enc, { DlCtl.stop }) { got, total, _ -> status(tr(R.string.lora_downloading, got shr 20, total shr 20)) } }
                if (!src.isFile) LoraBrowse.download(LoraBrowse.Hit(SnapRef.NAME, "ArcAnima", 0, SnapRef.MB, SnapRef.FILE, SnapRef.URL, "https://huggingface.co/${SnapRef.REPO}", SnapRef.REPO),
                    src, { DlCtl.stop }, resume = true) { got, total -> status(tr(R.string.lora_downloading, got shr 20, maxOf(total, SnapRef.MB.toLong() shl 20) shr 20)) }
            } catch (e: Throwable) { DlCtl.end(DlCtl.stop); showDownloadRow(); throw e }
            DlCtl.end(false); showDownloadRow()
            refBusy(true)                 // not a download: busy from the SHA check through recovery, conversion and cleanup
            status(tr(R.string.moss_ref_converting, 0))
            val md = java.security.MessageDigest.getInstance("SHA-256"); src.inputStream().use { i -> val b = ByteArray(1 shl 20); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
            if (md.digest().joinToString("") { "%02x".format(it) } != SnapRef.SHA) { src.delete(); error(tr(R.string.moss_ref_damaged)) }
            val t0 = System.currentTimeMillis()
            LoraImport.recoverSnapRef(dir)       // leftovers of an attempt killed by the system, before this one takes .stage
            LoraImport.progress = { p -> status(tr(R.string.moss_ref_converting, (p * 100).toInt())) }
            LoraImport.convertSnapRef(src, dir); src.delete()
            Logs.add("snapref: files ready · ${(System.currentTimeMillis() - t0) / 1000.0}s"); status(tr(R.string.moss_ref_ready))
            runOnUiThread { if (!running) route() }       // the mode picked before the download now has its bank
        } catch (e: Throwable) {
            val note = DlCtl.takeNote()
            if (note == null) Logs.add("snapref: ${e.message}")
            status(if (note != null) tr(note) else tr(R.string.failed) + (e.message ?: e.javaClass.simpleName))
        } finally { LoraImport.progress = null; LoraImport.endSnapRefWork(); refBusy(false) }
    }
}

/**
 * the references as the model reads them, in order; null when there are pictures but their files are not installed (or are an
 * older single-bank conversion: the caller asks for them to be downloaded again). In "style" mode a painted mask is not used:
 * the style is in the whole picture.
 */
internal fun MainActivity.refPics(root: File): List<SnapRef.Pic>? {
    val items = refItems()
    if (items.isEmpty()) return emptyList()
    if (!SnapRef.present(root)) { Logs.add("reference: its files are not here"); return null }
    val style = refMode() == "style"
    return items.map { it ->
        val b = thumbOf(it.file, 1024) ?: error(tr(R.string.moss_ref_unreadable, it.file.name))       // at least 1024 high, or the picture's own size
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        val paint = if (style) null else it.mask?.let { m -> android.graphics.BitmapFactory.decodeFile(m.absolutePath) }?.let { m ->
            val s = android.graphics.Bitmap.createScaledBitmap(m, b.width, b.height, true)
            IntArray(px.size).also { a -> s.getPixels(a, 0, b.width, 0, 0, b.width, b.height); for (i in a.indices) a[i] = Color.red(a[i]) } }
        SnapRef.prepare(px, b.width, b.height, paint)
    }
}
