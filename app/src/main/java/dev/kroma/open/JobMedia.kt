package dev.kroma.open

import java.io.File

/**
 * Per-request media for a local-API (`POST /generate`) job.
 *
 * The API job is self-contained: when this object is present on a job, the screen's cached
 * start picture / reference pictures / mask / sliders are NOT read (only the files and values
 * carried here), and the screen's own files are never touched. A non-null (possibly empty)
 * media object on an API job is also the marker that keeps the UI's cached reference files out
 * of the request, so the same prompt can be drawn with or without a reference deterministically.
 *
 * Fields (all optional):
 *  - [initFile] start picture for img2img (Krea / Anima / Klein / MOSS), [maskFile] white-on-black
 *    mask for inpaint (same frame as the start picture), [fit] true = outpaint (fit inside, draw the rest),
 *    [denoisePct] redraw strength 0..100 (steps before the start are skipped).
 *  - [refFile] MOSS-Image SnapRef character reference (with optional [refMaskFile]: white = the part to keep),
 *    [refStrengthPct] how strongly it is followed 0..200 (100 = default).
 *  - [refFiles] reference pictures for edit models (Klein / Mage-Flow / Krea edit, up to 3).
 */
data class JobMedia(
    val initFile: File? = null,
    val maskFile: File? = null,
    val denoisePct: Int? = null,
    val fit: Boolean? = null,
    val refFile: File? = null,
    val refMaskFile: File? = null,
    val refStrengthPct: Int? = null,
    val refFiles: List<File> = emptyList(),
)
