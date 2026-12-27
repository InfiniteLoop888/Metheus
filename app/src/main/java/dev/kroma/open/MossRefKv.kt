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

    /**
     * one row of K from one head's buffer [s] (rows of 128 values) to [d]'s: its four 32-value groups, each a 32 x 32 block's half of
     * the row, moved as 32 contiguous fp16. Within a head the K layout is (row tile * 4 + group) * 1024 + 64 * (row_in_tile / 2) + ...
     */
    internal fun copyKRow(s: ShortArray, sr: Int, d: ShortArray, dr: Int) {
        val sIn = 64 * ((sr % 32) shr 1) + (sr and 1); val dIn = 64 * ((dr % 32) shr 1) + (dr and 1)
        val sb = (sr / 32) * 4 * BLOCK + sIn; val db = (dr / 32) * 4 * BLOCK + dIn
        for (j in 0 until 4) { var c = 0; while (c < 32) { d[db + j * BLOCK + 2 * c] = s[sb + j * BLOCK + 2 * c]; c++ } }
    }
    /** one row of V from one head's buffer [s] ([sm] rows) to [d]'s ([dm] rows): the V layout keeps each group's rows together */
    internal fun copyVRow(s: ShortArray, sm: Int, sr: Int, d: ShortArray, dm: Int, dr: Int) {
        val sIn = 64 * ((sr % 32) shr 1) + (sr and 1); val dIn = 64 * ((dr % 32) shr 1) + (dr and 1)
        val sb = (sr / 32) * BLOCK + sIn; val db = (dr / 32) * BLOCK + dIn
        for (j in 0 until 4) { var c = 0; while (c < 32) { d[db + j * dm * 32 + 2 * c] = s[sb + j * sm * 32 + 2 * c]; c++ } }
    }

    /**
     * [srcs] joined into [out]: all their kept rows, in order, with their positions, at [out].part and renamed when complete (so an
     * interrupted join leaves no [out] behind). Every layer is moved one head at a time: in both layouts a head's K (and its V) is one
     * contiguous run of rows x 128 values, so the buffers are a few MB even for four full-size references.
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
                val headShorts = R * HEAD_DIM
                val dstK = ShortArray(headShorts); val dstV = ShortArray(headShorts)
                val outK = ByteBuffer.allocate(headShorts * 2).order(ByteOrder.LITTLE_ENDIAN)
                val outV = ByteBuffer.allocate(headShorts * 2).order(ByteOrder.LITTLE_ENDIAN)
                val maxM = heads.maxOf { it.rows }
                val buf = ByteArray(maxM * HEAD_DIM * 2)
                val sK = ShortArray(maxM * HEAD_DIM); val sV = ShortArray(maxM * HEAD_DIM)
                val layerR = layerBytes(R); val headR = R.toLong() * HEAD_DIM * 2
                for (l in 0 until NB) {
                    val base = off + l.toLong() * layerR
                    for (h in 0 until HEADS) {
                        Arrays.fill(dstK, 0); Arrays.fill(dstV, 0)
                        var row = 0
                        for (i in srcs.indices) {
                            val hd = heads[i]; val m = hd.rows
                            val kOff = hd.dataOff + l.toLong() * layerBytes(m) + h.toLong() * m * HEAD_DIM * 2
                            src[i].seek(kOff); src[i].readFully(buf, 0, m * HEAD_DIM * 2)
                            ByteBuffer.wrap(buf, 0, m * HEAD_DIM * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(sK, 0, m * HEAD_DIM)
                            src[i].seek(kOff + layerBytes(m) / 2); src[i].readFully(buf, 0, m * HEAD_DIM * 2)
                            ByteBuffer.wrap(buf, 0, m * HEAD_DIM * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(sV, 0, m * HEAD_DIM)
                            for (r in 0 until hd.nKeep) {
                                copyKRow(sK, r, dstK, row + r)
                                copyVRow(sV, m, r, dstV, R, row + r)
                            }
                            row += hd.nKeep
                        }
                        outK.clear(); outK.asShortBuffer().put(dstK)
                        outV.clear(); outV.asShortBuffer().put(dstV)
                        val at = base + h * headR
                        o.seek(at); o.write(outK.array())
                        o.seek(at + layerR / 2); o.write(outV.array())
                    }
                }
            } finally { src.forEach { it.close() } }
        }
        if (!tmp.renameTo(out)) { tmp.delete(); error("could not move the joined reference into place") }
    }
}
