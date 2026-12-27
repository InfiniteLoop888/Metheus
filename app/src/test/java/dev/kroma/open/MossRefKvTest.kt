package dev.kroma.open

import org.junit.Assert.*
import org.junit.Test
import java.io.File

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

    /** a kept row of one file lands on its row of the joined file, from a smaller padded layout to a larger one, whatever the row's parity */
    @Test fun rowsAreCopiedBetweenLayouts() {
        val sm = 64; val dm = 256
        val sK = ShortArray(sm * 3072); val sV = ShortArray(sm * 3072)
        fun valOf(r: Int, d: Int) = ((r * 3072 + d) % 30000 + 1).toShort()
        for (r in 0 until sm) for (d in 0 until 3072) { val v = valOf(r, d); sK[kIdx(r, d, sm)] = v; sV[vIdx(r, d, sm)] = v }
        val dK = ShortArray(dm * 3072); val dV = ShortArray(dm * 3072)
        for (i in 0 until 5) { MossRefKv.copyKRow(sK, sm, 3 + i, dK, dm, 1 + i); MossRefKv.copyVRow(sV, sm, 3 + i, dV, dm, 1 + i) }
        for (i in 0 until 5) for (d in 0 until 3072) {
            val want = valOf(3 + i, d)
            assertEquals(want, dK[kIdx(1 + i, d, dm)]); assertEquals(want, dV[vIdx(1 + i, d, dm)])
        }
        // the padding rows are empty
        for (d in 0 until 3072) { assertEquals(0, dK[kIdx(0, d, dm)].toInt()); assertEquals(0, dK[kIdx(6, d, dm)].toInt()); assertEquals(0, dV[vIdx(0, d, dm)].toInt()); assertEquals(0, dV[vIdx(6, d, dm)].toInt()) }
    }

    @Test fun banksNeedTheirFiles() {
        val root = File(System.getProperty("java.io.tmpdir"), "metheus-snapref-test-" + System.nanoTime())
        try {
            val dir = SnapRef.dir(root).apply { mkdirs() }
            fun bank(b: SnapRef.Bank) { File(dir, b.drawFile).writeBytes(ByteArray(1)); File(dir, b.roleFile).writeBytes(ByteArray(1)); File(dir, b.readDir).mkdirs(); File(dir, b.readDir + "/info.json").writeText("{}") }
            bank(SnapRef.Bank.CHAR)
            assertFalse(SnapRef.present(root))                                  // an older single-bank conversion
            File(dir, SnapRef.VERSION_FILE).writeText("2")
            assertTrue(SnapRef.present(root)); assertTrue(SnapRef.has(root, SnapRef.Bank.CHAR))
            assertFalse(SnapRef.has(root, SnapRef.Bank.STYLE)); assertFalse(SnapRef.has(root, SnapRef.Bank.MULTI))
            assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "style", 1)); assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "multi", 3))
            bank(SnapRef.Bank.STYLE); bank(SnapRef.Bank.MULTI)
            assertEquals(SnapRef.Bank.STYLE, SnapRef.bankFor(root, "style", 1)); assertEquals(SnapRef.Bank.MULTI, SnapRef.bankFor(root, "multi", 2))
            assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "multi", 1)); assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "char", 3))
        } finally { root.deleteRecursively() }
    }
}
