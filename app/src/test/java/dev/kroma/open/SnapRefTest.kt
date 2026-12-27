package dev.kroma.open

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class SnapRefTest {
    @Test fun sizes() {
        assertEquals(592 to 864, SnapRef.sizeFor(1000, 1450)); assertEquals(720 to 720, SnapRef.sizeFor(1024, 1024))
        assertEquals(496 to 304, SnapRef.sizeFor(500, 310)); assertEquals(16 to 16, SnapRef.sizeFor(5, 5))
        for (w in 16..3000 step 37) for (h in 16..3000 step 41) { val (a, b) = SnapRef.sizeFor(w, h); assertTrue(a % 16 == 0 && b % 16 == 0 && a * b <= SnapRef.MAX_PIXELS) }
    }
    @Test fun keepsWhatIsOpaqueOrPainted() {
        val w = 64; val h = 32; val white = IntArray(w * h) { -1 }
        assertEquals(8, SnapRef.prepare(white, w, h).keep.size)                                            // nothing masked: all
        val left = IntArray(w * h) { if (it % w < 32) 0xFF102030.toInt() else 0x00000000 }
        val p = SnapRef.prepare(left, w, h); assertArrayEquals(intArrayOf(0, 1, 4, 5), p.keep)
        assertEquals(0xFF102030.toInt(), p.px[0]); assertEquals(-1, p.px[63])                              // transparency is white, the picture opaque
        assertArrayEquals(intArrayOf(3), SnapRef.prepare(white, w, h, IntArray(w * h) { if (it % w >= 48 && it / w < 16) 255 else 0 }).keep)
        assertArrayEquals(intArrayOf(2), SnapRef.prepare(white, w, h, IntArray(w * h) { if (it % w == 40 && it / w == 3) 255 else 0 }).keep)   // a dot: its token
        assertEquals(8, SnapRef.prepare(white, w, h, IntArray(w * h)).keep.size)
    }
    /** against the release's own preparation and numpy on a PC: KROMA_SNAPREF_DIR holds in.rgba, in.txt, out.rgb, keep.bin */
    @Test fun sameAsTheRelease() {
        val d = System.getenv("KROMA_SNAPREF_DIR")?.let { File(it) }; assumeTrue(d != null)
        val (w, h) = File(d, "in.txt").readText().trim().split(" ").map { it.toInt() }; val b = File(d, "in.rgba").readBytes()
        fun u(i: Int) = b[i].toInt() and 255
        val p = SnapRef.prepare(IntArray(w * h) { (u(it * 4 + 3) shl 24) or (u(it * 4) shl 16) or (u(it * 4 + 1) shl 8) or u(it * 4 + 2) }, w, h)
        val o = File(d, "out.rgb").readBytes(); assertEquals(o.size, p.px.size * 3); var mx = 0; var n = 0
        for (i in p.px.indices) for (c in 0..2) { val e = Math.abs(((p.px[i] shr (16 - 8 * c)) and 255) - (o[i * 3 + c].toInt() and 255)); if (e > 0) n++; mx = maxOf(mx, e) }
        val k = File(d, "keep.bin").readBytes(); val want = k.indices.filter { k[it].toInt() != 0 }.toIntArray()
        println("snapref picture ${p.w}x${p.h} max $mx, off $n of ${o.size}, keep ${p.keep.size}"); assertTrue(mx <= 1); assertArrayEquals(want, p.keep)
    }
    @Test fun convertsTheRelease() {
        val src = System.getenv("KROMA_SNAPREF_FILE")?.let { File(it) }; assumeTrue(src != null)
        LoraImport.convertSnapRef(src!!, File(System.getenv("KROMA_SNAPREF_DIR")!!, "conv").apply { mkdirs() })
    }
    /** the four install states the dialog and the bank line distinguish, from files on the disk */
    @Test fun installStates() {
        val root = File(System.getProperty("java.io.tmpdir"), "metheus-snapref-install-" + System.nanoTime())
        try {
            val d = SnapRef.dir(root).apply { mkdirs() }
            fun char() { listOf("snapref_draw.bin", "role.f32", "read/info.json").forEach { File(d, it).apply { parentFile.mkdirs(); writeText("x") } } }
            fun bank(b: SnapRef.Bank) { File(d, b.drawFile).writeText("x"); File(d, b.roleFile).writeText("x")
                File(d, "${b.readDir}/info.json").apply { parentFile.mkdirs(); writeText("x") } }
            assertEquals(SnapRef.Install.NONE, SnapRef.install(root))
            char(); assertEquals(SnapRef.Install.LEGACY, SnapRef.install(root))
            assertFalse(SnapRef.has(root, SnapRef.Bank.STYLE))
            assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "style", 1))
            SnapRef.version(root).writeText("2")
            assertEquals(SnapRef.Install.INCOMPLETE, SnapRef.install(root))
            assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "style", 1))
            assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "multi", 2))
            bank(SnapRef.Bank.STYLE)
            assertEquals(SnapRef.Bank.STYLE, SnapRef.bankFor(root, "style", 1))
            assertEquals(SnapRef.Install.INCOMPLETE, SnapRef.install(root))
            bank(SnapRef.Bank.MULTI)
            assertEquals(SnapRef.Install.READY, SnapRef.install(root))
            assertEquals(SnapRef.Bank.MULTI, SnapRef.bankFor(root, "multi", 2))
            assertEquals(SnapRef.Bank.CHAR, SnapRef.bankFor(root, "multi", 1))
        } finally { root.deleteRecursively() }
    }
    /** a conversion's staging / backup folders are neither read cache nor adapter size */
    @Test fun leftoversAreNotCacheFiles() {
        val root = File(System.getProperty("java.io.tmpdir"), "metheus-snapref-leftovers-" + System.nanoTime())
        try {
            val d = SnapRef.dir(root).apply { mkdirs() }
            val stage = SnapRef.stage(d).apply { mkdirs(); File(this, "snapref_draw.bin").writeText("x") }
            val old = SnapRef.backup(d).apply { mkdirs(); File(this, "role.f32").writeText("x") }
            File(d, "cache/p_a.kv").apply { parentFile.mkdirs(); writeText("x") }
            File(d, "ref.kv").writeText("x")
            assertEquals(setOf(stage, old), SnapRef.leftovers(d).toSet())
            assertEquals(setOf(File(d, "cache/p_a.kv"), File(d, "ref.kv")), SnapRef.cacheFiles(d).toSet())
            assertTrue(SnapRef.isLeftover(stage) && SnapRef.isLeftover(old))
            assertFalse(SnapRef.isLeftover(File(d, "cache/p_a.kv")))
            SnapRef.forget(root)                 // clearing only the read cache must not touch a live conversion's files
            assertTrue(stage.isDirectory && File(stage, "snapref_draw.bin").isFile)
            assertTrue(old.isDirectory && File(old, "role.f32").isFile)
        } finally { root.deleteRecursively() }
    }
    private fun scratch(tag: String) = File(System.getProperty("java.io.tmpdir"), "metheus-snapref-$tag-" + System.nanoTime()).apply { mkdirs() }
    private fun wholeAdapter(d: File, tag: String) {
        for (b in SnapRef.Bank.values()) {
            File(d, b.drawFile).writeText("$tag-${b.id}-draw")
            File(d, b.roleFile).writeText("$tag-${b.id}-role")
            File(d, "${b.readDir}/info.json").apply { parentFile.mkdirs(); writeText("$tag-${b.id}-info") }
        }
        File(d, SnapRef.VERSION_FILE).writeText("2")
    }
    /** the commit marker lives in the adapter's folder but is a leftover, not an adapter byte or read cache */
    @Test fun commitMarkerIsALeftover() {
        val root = scratch("commit-marker")
        try {
            val d = SnapRef.dir(root).apply { mkdirs() }
            val c = SnapRef.committed(d).apply { writeText("1") }
            SnapRef.stage(d).mkdirs()
            assertEquals(setOf(c, SnapRef.stage(d)), SnapRef.leftovers(d).toSet())
            assertTrue(SnapRef.isLeftover(c))
            assertFalse(SnapRef.isLeftover(File(d, SnapRef.VERSION_FILE)))
            assertEquals(emptyList<File>(), SnapRef.cacheFiles(d))
        } finally { root.deleteRecursively() }
    }
    /** killed partway through deleting the backup: the new adapter stays whole, no old bank is ever put back over it */
    @Test fun committedBackupIsOnlyDeleted() {
        val root = scratch("committed")
        try {
            val d = SnapRef.dir(root).apply { mkdirs() }
            wholeAdapter(d, "new")
            SnapRef.committed(d).writeText("1")
            val old = SnapRef.backup(d).apply { mkdirs() }
            File(old, SnapRef.BACKUP_DONE).writeText("1")
            File(old, "snapref_draw_style.bin").writeText("old-style-draw")
            File(old, "read/info.json").apply { parentFile.mkdirs(); writeText("old-char-info") }
            LoraImport.recoverSnapRef(d)
            assertEquals("new-style-draw", File(d, "snapref_draw_style.bin").readText())
            assertEquals("new-char-info", File(d, "read/info.json").readText())
            assertFalse(old.exists()); assertFalse(SnapRef.committed(d).exists())
            assertEquals(SnapRef.Install.READY, SnapRef.install(root))
            LoraImport.recoverSnapRef(d)                 // idempotent
            assertEquals(SnapRef.Install.READY, SnapRef.install(root))
        } finally { root.deleteRecursively() }
    }
    /** a kill while moving the new banks in: the old adapter goes back whole, even with v2 already in dir */
    @Test fun rollbackResidueIsRestored() {
        val root = scratch("rollback")
        try {
            val d = SnapRef.dir(root).apply { mkdirs() }
            wholeAdapter(d, "old")
            val old = SnapRef.backup(d).apply { mkdirs() }
            for (f in d.listFiles().orEmpty()) if (f.name != SnapRef.OLD) assertTrue(f.renameTo(File(old, f.name)))
            File(old, SnapRef.BACKUP_DONE).writeText("1")
            File(old, SnapRef.DISCARD).writeText("1")
            File(d, "snapref_draw_style.bin").writeText("new-style-draw")
            File(d, SnapRef.VERSION_FILE).writeText("2")
            LoraImport.recoverSnapRef(d)
            assertEquals("old-style-draw", File(d, "snapref_draw_style.bin").readText())
            assertEquals(SnapRef.Install.READY, SnapRef.install(root))
            assertFalse(old.exists()); assertFalse(SnapRef.discard(d).exists())
        } finally { root.deleteRecursively() }
    }
    /** residue an older version left (rollback short-circuited) is still restorable, never taken for a commit */
    @Test fun oldCodeResidueStaysRecoverable() {
        val root = scratch("old-code-residue")
        try {
            val d = SnapRef.dir(root).apply { mkdirs() }
            wholeAdapter(d, "old")
            val old = SnapRef.backup(d).apply { mkdirs() }
            for (f in d.listFiles().orEmpty()) if (f.name != SnapRef.OLD) assertTrue(f.renameTo(File(old, f.name)))
            File(old, SnapRef.BACKUP_DONE).writeText("1")
            for (n in listOf(SnapRef.VERSION_FILE, "snapref_draw.bin", "role.f32")) assertTrue(File(old, n).renameTo(File(d, n)))
            LoraImport.recoverSnapRef(d)
            assertEquals("old-char-info", File(d, "read/info.json").readText())
            assertEquals("old-style-draw", File(d, "snapref_draw_style.bin").readText())
            assertEquals(SnapRef.Install.READY, SnapRef.install(root))
            assertFalse(old.exists())
        } finally { root.deleteRecursively() }
    }
    @Test fun forgetDeletesTheCacheAndKeepsTheAdapter() {
        val root = File(System.getProperty("java.io.tmpdir"), "metheus-snapref-cache-test-" + System.nanoTime())
        try {
            val dir = SnapRef.dir(root).apply { mkdirs() }
            val adapter = listOf("snapref_draw.bin", "role.f32", "v2", "read/info.json").map { File(dir, it) }
            val caches = listOf("cache/p_a.kv", "cache/m_b.kv.part").map { File(dir, it) }
            val legacy = listOf("ref.kv", "merged.key").map { File(dir, it) }
            (adapter + caches + legacy).forEach { it.parentFile.mkdirs(); it.writeText("x") }
            val got = SnapRef.cacheFiles(dir).map { it.absolutePath }.toSet()
            assertEquals((caches + legacy).map { it.absolutePath }.toSet(), got)
            assertTrue(adapter.none { it.absolutePath in got })
            SnapRef.forget(root)
            (caches + legacy).forEach { assertFalse(it.exists()) }
            adapter.forEach { assertTrue(it.isFile) }
        } finally { root.deleteRecursively() }
    }
}
