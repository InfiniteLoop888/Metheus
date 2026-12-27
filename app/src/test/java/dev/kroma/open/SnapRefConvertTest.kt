package dev.kroma.open

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LoraImport.convertSnapRef on a synthetic v4-shaped file: the drawing tensors are stored at the full style rank (2) while the
 * character is its first [character_rank] (1) ranks, as in the real snapref_moss_v4_fp8 release.
 */
class SnapRefConvertTest {
    private val nb = 42; private val d = 3072; private val h = 24
    private val rank = 2; private val cr = 1; private val mRank = 2

    private fun shapes(): LinkedHashMap<String, IntArray> {
        val ts = LinkedHashMap<String, IntArray>()
        for (i in 0 until nb) {
            for (p in listOf("read", "multi.read")) { val r = if (p == "read") rank else mRank
                for (m in listOf("q", "k", "v", "o")) { ts["$p.layers.$i.$m.A"] = intArrayOf(r, d); ts["$p.layers.$i.$m.B"] = intArrayOf(d, r) }
                ts["$p.layers.$i.ffn_down.A"] = intArrayOf(r, 8192); ts["$p.layers.$i.ffn_down.B"] = intArrayOf(d, r)
                ts["$p.layers.$i.ffn_up_gate.A"] = intArrayOf(r, d); ts["$p.layers.$i.ffn_up_gate.B"] = intArrayOf(16384, r)
            }
            for (p in listOf("draw", "multi.draw")) { val r = if (p == "draw") rank else mRank
                for (m in listOf("q", "o")) { ts["$p.layers.$i.$m.A"] = intArrayOf(r, d); ts["$p.layers.$i.$m.B"] = intArrayOf(d, r) }
            }
        }
        for (n in listOf("lam", "character.lam", "multi.lam")) ts[n] = intArrayOf(nb, h)
        ts["role"] = intArrayOf(d); ts["multi.role"] = intArrayOf(d)
        return ts
    }

    /** each tensor's value depends only on its rank index (A rows / B columns: 1 for the first rank, 2 for the second) */
    private fun value(name: String, idx: Int, shape: IntArray): Float {
        if (shape.size == 1) return when (name) { "role" -> (idx + 1).toFloat(); "multi.role" -> (idx + 2).toFloat(); else -> 0f }
        val cols = shape[1]; val row = idx / cols; val col = idx % cols
        return when {
            name == "lam" -> (row + 1).toFloat()
            name == "character.lam" -> (row + 101).toFloat()
            name == "multi.lam" -> (row + 201).toFloat()
            name == "role" -> (col + 1).toFloat()
            name == "multi.role" -> (col + 2).toFloat()
            name.endsWith(".A") -> (row + 1).toFloat()
            name.endsWith(".B") -> (col + 1).toFloat()
            else -> 0f
        }
    }

    private fun writeV4File(f: File) {
        val ts = shapes()
        var off = 0L
        val hdr = JSONObject()
        val meta = JSONObject()
        meta.put("snapref", JSONObject().apply {
            put("format", "snapref-moss/1"); put("wiring", "TA"); put("layers", nb); put("dim", d); put("heads", h)
            put("rank", rank); put("alpha", rank.toDouble()); put("character_rank", cr)
            put("multi", JSONObject().apply { put("format", "snapref-moss/1"); put("wiring", "TA"); put("rank", mRank); put("alpha", mRank.toDouble()) })
        }.toString())
        hdr.put("__metadata__", meta)
        for ((name, shape) in ts) {
            val n = shape.fold(1L) { a, b -> a * b }
            hdr.put(name, JSONObject().apply {
                put("dtype", "F32"); put("shape", org.json.JSONArray(shape.toList())); put("data_offsets", org.json.JSONArray(listOf(off, off + n * 4))); })
            off += n * 4
        }
        val hb = hdr.toString().toByteArray(Charsets.UTF_8)
        RandomAccessFile(f, "rw").use { o ->
            o.setLength(0)
            o.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(hb.size.toLong()).array())
            o.write(hb)
            for ((name, shape) in ts) {
                val n = shape.fold(1) { a, b -> a * b }
                val bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (idx in 0 until n) bb.putFloat(value(name, idx, shape))
                o.write(bb.array())
            }
        }
    }

    private fun assertF(expected: Float, actual: Float) = assertEquals(expected.toDouble(), actual.toDouble(), 1e-3)

    private fun halfAt(b: ByteArray, idx: Int): Float {
        val x = (b[2 * idx].toInt() and 0xFF) or ((b[2 * idx + 1].toInt() and 0xFF) shl 8)
        val e = (x ushr 10) and 0x1F; val m = x and 0x3FF
        return when { e == 0 -> if (m == 0) 0f else Math.scalb(m.toFloat(), -24); e == 31 -> Float.NaN; else -> Math.scalb(1f + m / 1024f, e - 15) }
    }

    @Test fun v4ConvertsAllThreeBanksAndSlicesTheCharacterDrawing() {
        val tmp = File(System.getProperty("java.io.tmpdir"), "metheus-snapref-convert-" + System.nanoTime()).apply { mkdirs() }
        try {
            val src = File(tmp, "v4.safetensors"); writeV4File(src)
            val root = File(tmp, "root"); val dir = SnapRef.dir(root).apply { mkdirs() }
            LoraImport.convertSnapRef(src, dir)

            assertTrue(SnapRef.present(root)); assertTrue(SnapRef.has(root, SnapRef.Bank.STYLE)); assertTrue(SnapRef.has(root, SnapRef.Bank.MULTI))

            // reading banks: character keeps rank 0 only, style and multi keep both ranks
            val readQ = File(dir, "read/layers.0.proj.q.A.f16").readBytes()
            assertEquals((cr * d * 2).toLong(), readQ.size.toLong()); assertF(1f, halfAt(readQ, 0)); assertF(1f, halfAt(readQ, d - 1))
            val styleQ = File(dir, "read_style/layers.0.proj.q.A.f16").readBytes()
            assertEquals((rank * d * 2).toLong(), styleQ.size.toLong()); assertF(1f, halfAt(styleQ, 0)); assertF(2f, halfAt(styleQ, d))
            val multiQ = File(dir, "read_multi/layers.0.proj.q.A.f16").readBytes()
            assertEquals((mRank * d * 2).toLong(), multiQ.size.toLong()); assertF(2f, halfAt(multiQ, d))
            val role = File(dir, "role.f32").readBytes(); val roleB = ByteBuffer.wrap(role).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals((d * 4).toLong(), role.size.toLong()); assertF(1f, roleB.getFloat(0)); assertF(d.toFloat(), roleB.getFloat((d - 1) * 4))
            val roleMulti = File(dir, "role_multi.f32").readBytes()
            assertF(2f, ByteBuffer.wrap(roleMulti).order(ByteOrder.LITTLE_ENDIAN).getFloat(0))
            assertTrue(File(dir, "read/info.json").isFile && File(dir, "read_style/info.json").isFile && File(dir, "read_multi/info.json").isFile)

            // drawing files: header = magic, 1, nb, d, heads, rank-in-file, 0, 0, then lam [nb x heads] f32, then per layer q A/B, o A/B (fp16)
            fun draw(name: String, r: Int, lamBase: Int) {
                val b = File(dir, name).readBytes()
                val bb = ByteBuffer.wrap(b, 0, 32).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(0x46524E53, bb.getInt(0)); assertEquals(1, bb.getInt(4)); assertEquals(nb, bb.getInt(8)); assertEquals(d, bb.getInt(12))
                assertEquals(h, bb.getInt(16)); assertEquals(r, bb.getInt(20)); assertEquals(0, bb.getInt(24)); assertEquals(0, bb.getInt(28))
                val lam = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
                assertF(lamBase.toFloat(), lam.getFloat(32)); assertF((lamBase + nb - 1).toFloat(), lam.getFloat(32 + (nb - 1) * h * 4))
                val data = 32 + nb * h * 4
                // layer 0: q.A (r x d), q.B (d x r), o.A, o.B
                assertEquals(nb * 4L * r * d * 2, (b.size - data).toLong())
                val qa = b.copyOfRange(data, data + r * d * 2)
                assertF(1f, halfAt(qa, 0)); if (r > 1) assertF(2f, halfAt(qa, d))
                val qb = b.copyOfRange(data + r * d * 2, data + 2 * r * d * 2)
                assertF(1f, halfAt(qb, 0)); if (r > 1) assertF(2f, halfAt(qb, 1))
            }
            draw(SnapRef.Bank.CHAR.drawFile, cr, 101)
            draw(SnapRef.Bank.STYLE.drawFile, rank, 1)
            draw(SnapRef.Bank.MULTI.drawFile, mRank, 201)
        } finally { tmp.deleteRecursively() }
    }
}
