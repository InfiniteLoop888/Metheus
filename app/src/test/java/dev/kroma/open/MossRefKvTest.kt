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
