package dev.kroma.open

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MossRefKvTest {
    private fun kIdx(r: Int, d: Int, rows: Int): Int { val nt = rows / 32; val h = d / 128; val j = d % 128 / 32; val c = d % 32
        return ((h * nt + r / 32) * 4 + j) * 1024 + 64 * (r % 32 / 2) + 2 * c + (r % 2) }
    private fun vIdx(r: Int, d: Int, rows: Int): Int { val h = d / 128; val j = d % 128 / 32; val c = d % 32
        return h * rows * 128 + j * rows * 32 + r / 32 * 1024 + 64 * (r % 32 / 2) + 2 * c + (r % 2) }

    /** both layouts are permutations of the same rows x 3072 cells: every cell written once, none outside */
    @Test fun layoutsFillTheBufferOnce() {
        for (rows in listOf(32, 64, 256)) {
            val seenK = BooleanArray(rows * 3072); val seenV = BooleanArray(rows * 3072)
            for (r in 0 until rows) for (d in 0 until 3072) {
                val k = kIdx(r, d, rows); val v = vIdx(r, d, rows)
                assertTrue(k in seenK.indices && v in seenV.indices)
                assertFalse("K cell $k twice", seenK[k]); assertFalse("V cell $v twice", seenV[v])
                seenK[k] = true; seenV[v] = true
            }
            assertTrue(seenK.all { it }); assertTrue(seenV.all { it })
        }
    }

    /** a kept row of one head (its rows x 128 block) lands on its row of the joined head, from a smaller padded layout to a larger one, whatever the row's parity */
    @Test fun rowsAreCopiedBetweenHeadLayouts() {
        val sm = 64; val dm = 256
        val sK = ShortArray(sm * 3072); val sV = ShortArray(sm * 3072)
        fun valOf(r: Int, d: Int) = ((r * 3072 + d) % 30000 + 1).toShort()
        for (r in 0 until sm) for (d in 0 until 3072) { val v = valOf(r, d); sK[kIdx(r, d, sm)] = v; sV[vIdx(r, d, sm)] = v }
        val dK = ShortArray(dm * 3072); val dV = ShortArray(dm * 3072)
        // copied head by head, as merge does: each head is one contiguous rows x 128 run in both layouts
        for (h in 0 until 24) {
            val sh = h * sm * 128; val dh = h * dm * 128
            val sKHead = sK.copyOfRange(sh, sh + sm * 128); val sVHead = sV.copyOfRange(sh, sh + sm * 128)
            val dKHead = ShortArray(dm * 128); val dVHead = ShortArray(dm * 128)
            for (i in 0 until 5) { MossRefKv.copyKRow(sKHead, 3 + i, dKHead, 1 + i); MossRefKv.copyVRow(sVHead, sm, 3 + i, dVHead, dm, 1 + i) }
            dKHead.copyInto(dK, dh, 0, dm * 128); dVHead.copyInto(dV, dh, 0, dm * 128)
        }
        for (i in 0 until 5) for (d in 0 until 3072) {
            val want = valOf(3 + i, d)
            assertEquals(want, dK[kIdx(1 + i, d, dm)]); assertEquals(want, dV[vIdx(1 + i, d, dm)])
        }
        // the padding rows are empty
        for (d in 0 until 3072) { assertEquals(0, dK[kIdx(0, d, dm)].toInt()); assertEquals(0, dK[kIdx(6, d, dm)].toInt()); assertEquals(0, dV[vIdx(0, d, dm)].toInt()); assertEquals(0, dV[vIdx(6, d, dm)].toInt()) }
    }

    /** the reader takes a header of the engine's shape and refuses a file cut short */
    @Test fun readHeadTakesTheEnginesHeaderAndRefusesATruncatedFile() {
        val dir = File(System.getProperty("java.io.tmpdir"), "metheus-mossrefkv-" + System.nanoTime()).apply { mkdirs() }
        try {
            val nKeep = 5; val rows = 256; val off = MossRefKv.dataOff(nKeep)
            val f = File(dir, "a.kv")
            RandomAccessFile(f, "rw").use { o ->
                val hb = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
                intArrayOf(MossRefKv.MAGIC, MossRefKv.VERSION, MossRefKv.NB, MossRefKv.D, MossRefKv.HEADS, nKeep, rows, 0).forEach { hb.putInt(it) }; hb.putLong(off)
                o.write(hb.array()); o.setLength(off + MossRefKv.NB.toLong() * MossRefKv.layerBytes(rows))
            }
            val h = MossRefKv.readHead(f)
            assertEquals(nKeep, h.nKeep); assertEquals(rows, h.rows); assertEquals(off, h.dataOff)
            RandomAccessFile(f, "rw").use { it.setLength(it.length() - 1) }
            var refused = false
            try { MossRefKv.readHead(f) } catch (e: IllegalArgumentException) { refused = true }
            assertTrue("a file one byte short must be refused", refused)
        } finally { dir.deleteRecursively() }
    }

    /** a cache file in the engine's layout: header, positions, then for every block K and V in their 32 x 32 interleaved layouts */
    private fun writeKv(f: File, nKeep: Int, rows: Int, value: (Int, Int) -> Short) {
        val off = MossRefKv.dataOff(nKeep)
        val k = ShortArray(rows * 3072); val v = ShortArray(rows * 3072)
        for (r in 0 until rows) for (d in 0 until 3072) { val x = value(r, d); k[kIdx(r, d, rows)] = x; v[vIdx(r, d, rows)] = x }
        val kb = ByteBuffer.allocate(rows * 3072 * 2).order(ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(k) }.array()
        val vb = ByteBuffer.allocate(rows * 3072 * 2).order(ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(v) }.array()
        RandomAccessFile(f, "rw").use { o ->
            val hb = ByteBuffer.allocate(MossRefKv.HEADER).order(ByteOrder.LITTLE_ENDIAN)
            intArrayOf(MossRefKv.MAGIC, MossRefKv.VERSION, MossRefKv.NB, MossRefKv.D, MossRefKv.HEADS, nKeep, rows, 0).forEach { hb.putInt(it) }
            hb.putLong(off); o.write(hb.array())
            val pb = ByteBuffer.allocate(nKeep * MossRefKv.POS).order(ByteOrder.LITTLE_ENDIAN)
            for (t in 0 until nKeep) { pb.putFloat(1f); pb.putFloat(t.toFloat()); pb.putFloat((t % 16).toFloat()) }
            o.write(pb.array())
            val pad = off - MossRefKv.HEADER - nKeep.toLong() * MossRefKv.POS
            if (pad > 0) o.write(ByteArray(pad.toInt()))
            repeat(MossRefKv.NB) { o.write(kb); o.write(vb) }
        }
    }

    /** several references are joined in order: each kept row's K and V lands on its joined row in the engine's layout, padding stays zero */
    @Test fun mergeJoinsKeptRowsIntoTheEngineLayout() {
        val dir = File(System.getProperty("java.io.tmpdir"), "metheus-mossrefkv-merge-" + System.nanoTime()).apply { mkdirs() }
        try {
            val specs = listOf(5 to 32, 33 to 64, 7 to 32)   // nKeep to rows
            fun valOf(i: Int, r: Int, d: Int) = ((i * 7001 + r * 3072 + d) % 30000 + 1).toShort()
            val srcs = specs.mapIndexed { i, (nKeep, rows) ->
                File(dir, "src$i.kv").also { writeKv(it, nKeep, rows) { r, d -> if (r < nKeep) valOf(i, r, d) else 0 } }
            }
            val total = specs.sumOf { it.first }; val R = MossGen.rows(total); val off = MossRefKv.dataOff(total)
            val out = File(dir, "joined.kv")
            MossRefKv.merge(srcs, out)
            assertEquals("joined file has the engine's exact size", MossRefKv.fileSize(total), out.length())
            val head = MossRefKv.readHead(out)
            assertEquals(total, head.nKeep); assertEquals(R, head.rows); assertEquals(off, head.dataOff)
            // positions follow in source order
            val wantPos = ByteArray(total * MossRefKv.POS); var at = 0
            for ((i, f) in srcs.withIndex()) {
                val n = MossRefKv.readHead(f).nKeep * MossRefKv.POS
                RandomAccessFile(f, "r").use { it.seek(MossRefKv.HEADER.toLong()); it.readFully(wantPos, at, n) }; at += n
            }
            val gotPos = ByteArray(total * MossRefKv.POS)
            RandomAccessFile(out, "r").use { it.seek(MossRefKv.HEADER.toLong()); it.readFully(gotPos) }
            assertArrayEquals(wantPos, gotPos)
            // every layer's K and V, as the engine reads them for the joined row count
            val want = ShortArray(R * 3072 * 2); var row = 0
            for ((i, spec) in specs.withIndex()) {
                for (r in 0 until spec.first) for (d in 0 until 3072) { val x = valOf(i, r, d); want[kIdx(row + r, d, R)] = x; want[R * 3072 + vIdx(row + r, d, R)] = x }
                row += spec.first
            }
            val layer = ByteArray(MossRefKv.layerBytes(R).toInt())
            RandomAccessFile(out, "r").use { s -> for (l in 0 until MossRefKv.NB) {
                s.seek(off + l.toLong() * layer.size); s.readFully(layer)
                val got = ShortArray(R * 3072 * 2); ByteBuffer.wrap(layer).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(got)
                assertArrayEquals("block $l K and V", want, got)
            } }
        } finally { dir.deleteRecursively() }
    }

    @Test fun banksNeedTheirFiles() {
        val root = File(System.getProperty("java.io.tmpdir"), "metheus-snapref-test-" + System.nanoTime())
        try {
            val dir = SnapRef.dir(root).apply { mkdirs() }
            fun bank(b: SnapRef.Bank) { File(dir, b.drawFile).writeBytes(ByteArray(1)); File(dir, b.roleFile).writeBytes(ByteArray(1)); File(dir, b.readDir).mkdirs(); File(dir, b.readDir + "/info.json").writeText("{}") }
            bank(SnapRef.Bank.CHAR)
            // an older single-bank conversion is kept as character only: present and readable, without the v4 marker
            assertTrue(SnapRef.present(root)); assertTrue(SnapRef.has(root, SnapRef.Bank.CHAR))
            assertFalse(SnapRef.has(root, SnapRef.Bank.STYLE)); assertFalse(SnapRef.has(root, SnapRef.Bank.MULTI))
            assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "style", 1)); assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "multi", 3))
            File(dir, SnapRef.VERSION_FILE).writeText("2")
            assertTrue(SnapRef.present(root))
            bank(SnapRef.Bank.STYLE); bank(SnapRef.Bank.MULTI)
            assertTrue(SnapRef.has(root, SnapRef.Bank.STYLE)); assertTrue(SnapRef.has(root, SnapRef.Bank.MULTI))
            assertEquals(SnapRef.Bank.STYLE, SnapRef.bankFor(root, "style", 1)); assertEquals(SnapRef.Bank.MULTI, SnapRef.bankFor(root, "multi", 2))
            assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "multi", 1)); assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "char", 3))
        } finally { root.deleteRecursively() }
    }
}
