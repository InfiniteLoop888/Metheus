package dev.kroma.open

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

/**
 * MOSS-Image's reference cache file ("SRKV"), as the engine's reference reader writes and reads it:
 *   u32[8] magic 'SRKV' (0x564b5253), version 1, blocks 42, dim 3072, heads 24, nKeep, rows R (R >= nKeep, a multiple of 32), 0;
 *   u64 dataOff = align(40 + 12 nKeep, 4096);
 *   nKeep x 3 float32 {1, row - (rh - 1) / 2, col - (rw - 1) / 2}: where in the reference picture each kept token was;
 *   zeros up to dataOff;
 *   then, for every one of the 42 blocks, K (R x 3072 fp16) and V (R x 3072 fp16).
 *
 * K and V are not stored row by row: the engine's kernel reads 32 x 32 blocks in its own interleaved layout
 *   head layout: h = d / 128, j = (d % 128) / 32, c = d % 32, t = r / 32, rr = r % 32;
 *   K (queries against keys):  index = ((h * nt + t) * 4 + j) * 1024 + 64 * (rr / 2) + 2 * c + (rr % 2)
 *   V (keys against values):   index = h * R * 128 + j * R * 32 + t * 1024 + 64 * (rr / 2) + 2 * c + (rr % 2)
 * with nt = R / 32. Rows [nKeep, R) are padding (the kernel masks them by nKeep).
 *
 * [merge] joins the files of several references into one for one pass: every reference's nKeep kept rows one after the other, the positions
 * likewise, rows R = MossGen.rows(sum of nKeep) -- so the picture's attention sees all the references in one softmax over their keys, which
 * is what SnapRef Moss does with its reference tokens. This file only moves numbers it does not change.
 */
internal object MossRefKv {
    const val MAGIC = 0x564b5253          // bytes 'S' 'R' 'K' 'V'
    const val VERSION = 1
    const val NB = 42
    const val D = 3072
    const val HEADS = 24
    const val HEAD_DIM = 128
    const val BLOCK = 1024                // fp16 values in a 32 x 32 block
    const val HEADER = 40
    const val POS = 12                    // bytes of one token's position

    class Head(val nKeep: Int, val rows: Int, val dataOff: Long)

    fun align4k(n: Long) = (n + 4095L) and 4095L.inv()
    fun dataOff(nKeep: Int) = align4k(HEADER + POS.toLong() * nKeep)
    /** the exact size of the engine's file for [nKeep] kept tokens */
    fun fileSize(nKeep: Int): Long { val r = MossGen.rows(nKeep); return dataOff(nKeep) + NB.toLong() * 2 * D * 2 * r }
    fun layerBytes(rows: Int) = 2L * D * 2 * rows

    fun readHead(f: File): Head = RandomAccessFile(f, "r").use { readHead(it) }
    fun readHead(raf: RandomAccessFile): Head {
        val b = ByteArray(HEADER); raf.seek(0); raf.readFully(b)
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int; val ver = bb.int; val nb = bb.int; val dim = bb.int; val heads = bb.int; val nKeep = bb.int; val rows = bb.int; val pad = bb.int; val off = bb.long
        require(magic == MAGIC && ver == VERSION && nb == NB && dim == D && heads == HEADS && pad == 0 && nKeep in 1..rows && rows % 32 == 0 && off == dataOff(nKeep)) {
            "not a SnapRef cache file: ${raf.toString()}" }
        require(raf.length() >= off + NB.toLong() * layerBytes(rows)) { "truncated SnapRef cache file: ${raf.length()} bytes" }
        return Head(nKeep, rows, off)
    }

    /** start of the 32 x 32 block of head [h], row tile [t], dimension group [j] in the K layout */
    private fun kBlock(h: Int, t: Int, j: Int, nt: Int) = ((h * nt + t) * 4 + j) * BLOCK
    /** start of the 32 x 32 block of head [h], row tile [t], dimension group [j] in the V layout */
    private fun vBlock(h: Int, j: Int, t: Int, rows: Int) = h * rows * HEAD_DIM + j * rows * 32 + t * BLOCK

    /** one row of K from [s] (rows [sm]) to [d] (rows [dm]): its 32-float groups, each 32 x 32 block's half of the row copied as 32 contiguous fp16 */
    internal fun copyKRow(s: ShortArray, sm: Int, sr: Int, d: ShortArray, dm: Int, dr: Int) {
        val snt = sm / 32; val dnt = dm / 32
        val st = sr / 32; val dt = dr / 32
        val sIn = 64 * ((sr % 32) shr 1) + (sr and 1); val dIn = 64 * ((dr % 32) shr 1) + (dr and 1)
        for (h in 0 until HEADS) for (j in 0 until 4) {
            val sb = kBlock(h, st, j, snt) + sIn; val db = kBlock(h, dt, j, dnt) + dIn
            var c = 0; while (c < 32) { d[db + 2 * c] = s[sb + 2 * c]; c++ }
        }
    }
    internal fun copyVRow(s: ShortArray, sm: Int, sr: Int, d: ShortArray, dm: Int, dr: Int) {
        val st = sr / 32; val dt = dr / 32
        val sIn = 64 * ((sr % 32) shr 1) + (sr and 1); val dIn = 64 * ((dr % 32) shr 1) + (dr and 1)
        for (h in 0 until HEADS) for (j in 0 until 4) {
            val sb = vBlock(h, j, st, sm) + sIn; val db = vBlock(h, j, dt, dm) + dIn
            var c = 0; while (c < 32) { d[db + 2 * c] = s[sb + 2 * c]; c++ }
        }
    }

    /**
     * [srcs] joined into [out]: all their kept rows, in order, with their positions, at [out].part and renamed when complete (so an
     * interrupted join leaves no [out] behind). With a single file the rows are moved over as they are, and the result equals it.
     * Every buffer is allocated once and reused for all 42 blocks: four full-size references are a few hundred MB of arrays.
     */
    fun merge(srcs: List<File>, out: File) {
        require(srcs.isNotEmpty())
        val heads = srcs.map { readHead(it) }
        val total = heads.sumOf { it.nKeep }
        val R = MossGen.rows(total); val off = dataOff(total)
        val tmp = File(out.parentFile, out.name + ".part"); tmp.delete()
        RandomAccessFile(tmp, "rw").use { o ->
            val hb = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN)
            intArrayOf(MAGIC, VERSION, NB, D, HEADS, total, R, 0).forEach { hb.putInt(it) }; hb.putLong(off)
            o.write(hb.array())
            for ((i, f) in srcs.withIndex()) {
                val n = heads[i].nKeep * POS
                RandomAccessFile(f, "r").use { s -> val p = ByteArray(n); s.seek(HEADER.toLong()); s.readFully(p); o.write(p) }
            }
            val pad = off - HEADER - total.toLong() * POS
            if (pad > 0) o.write(ByteArray(pad.toInt()))
            val src = srcs.map { RandomAccessFile(it, "r") }
            try {
                val dstK = ShortArray(R * D); val dstV = ShortArray(R * D)
                val outK = ByteBuffer.wrap(ByteArray(R * D * 2)).order(ByteOrder.LITTLE_ENDIAN); val outV = ByteBuffer.wrap(ByteArray(R * D * 2)).order(ByteOrder.LITTLE_ENDIAN)
                val maxM = heads.maxOf { it.rows }
                val buf = ByteArray(maxM * D * 2)
                val sK = ShortArray(maxM * D); val sV = ShortArray(maxM * D)
                for (l in 0 until NB) {
                    Arrays.fill(dstK, 0); Arrays.fill(dstV, 0)
                    var row = 0
                    for (i in srcs.indices) {
                        val hd = heads[i]; val m = hd.rows
                        src[i].seek(hd.dataOff + l.toLong() * layerBytes(m))
                        src[i].readFully(buf, 0, m * D * 2)
                        ByteBuffer.wrap(buf, 0, m * D * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(sK, 0, m * D)
                        src[i].readFully(buf, 0, m * D * 2)
                        ByteBuffer.wrap(buf, 0, m * D * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(sV, 0, m * D)
                        for (r in 0 until hd.nKeep) {
                            copyKRow(sK, m, r, dstK, R, row + r)
                            copyVRow(sV, m, r, dstV, R, row + r)
                        }
                        row += hd.nKeep
                    }
                    outK.clear(); outK.asShortBuffer().put(dstK)
                    outV.clear(); outV.asShortBuffer().put(dstV)
                    o.seek(off + l.toLong() * layerBytes(R)); o.write(outK.array()); o.write(outV.array())
                }
            } finally { src.forEach { it.close() } }
        }
        if (!tmp.renameTo(out)) { tmp.delete(); error("could not move the joined reference into place") }
    }
}
