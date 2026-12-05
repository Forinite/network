package com.network.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.BitSet

/**
 * 4-bit IMA ADPCM, in independent blocks so audio can be streamed in packets and played gaplessly.
 * One block = 1025 samples per channel (1 stored in the header + 1024 coded) = 516 bytes per channel (~23 ms at 44.1 kHz).
 */
object Adpcm {
    const val S = 1025
    const val CH_BYTES = 4 + 512
    private val STEP = intArrayOf(7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500,
        20350, 22385, 24623, 27086, 29794, 32767)
    private val IDX = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

    private fun enc(s: Int, st: IntArray): Int {
        var step = STEP[st[1]]; var diff = s - st[0]; var code = 0
        if (diff < 0) { code = 8; diff = -diff }
        var vp = step shr 3
        if (diff >= step) { code = code or 4; diff -= step; vp += step }
        step = step shr 1
        if (diff >= step) { code = code or 2; diff -= step; vp += step }
        step = step shr 1
        if (diff >= step) { code = code or 1; vp += step }
        st[0] = (if (code and 8 != 0) st[0] - vp else st[0] + vp).coerceIn(-32768, 32767)
        st[1] = (st[1] + IDX[code and 7]).coerceIn(0, 88)
        return code
    }
    private fun dec(code: Int, st: IntArray): Int {
        val step = STEP[st[1]]; var vp = step shr 3
        if (code and 4 != 0) vp += step
        if (code and 2 != 0) vp += step shr 1
        if (code and 1 != 0) vp += step shr 2
        st[0] = (if (code and 8 != 0) st[0] - vp else st[0] + vp).coerceIn(-32768, 32767)
        st[1] = (st[1] + IDX[code and 7]).coerceIn(0, 88)
        return st[0]
    }

    /** [pcm] is interleaved, S * ch samples. */
    fun encodeBlock(pcm: ShortArray, ch: Int): ByteArray {
        val out = ByteArray(ch * CH_BYTES); val st = IntArray(2)
        for (c in 0 until ch) {
            val o = c * CH_BYTES; val first = pcm[c].toInt()
            var m = 0; for (k in 0 until 32) m += Math.abs(pcm[(k + 1) * ch + c].toInt() - pcm[k * ch + c].toInt())
            m /= 32; var i0 = 0; while (i0 < 88 && STEP[i0] < m) i0++     // start with a step size that fits this block
            st[0] = first; st[1] = i0
            out[o] = first.toByte(); out[o + 1] = (first shr 8).toByte(); out[o + 2] = i0.toByte(); out[o + 3] = 0
            var p = o + 4; var i = 1
            while (i < S) {
                val a = enc(pcm[i * ch + c].toInt(), st); i++
                val b = enc(pcm[i * ch + c].toInt(), st); i++
                out[p++] = (a or (b shl 4)).toByte()
            }
        }
        return out
    }
    fun decodeBlock(b: ByteArray, ch: Int): ShortArray {
        val out = ShortArray(S * ch); val st = IntArray(2)
        for (c in 0 until ch) {
            val o = c * CH_BYTES
            st[0] = ((b[o + 1].toInt() shl 8) or (b[o].toInt() and 0xFF)).toShort().toInt()
            st[1] = (b[o + 2].toInt() and 0xFF).coerceIn(0, 88)
            out[c] = st[0].toShort()
            var p = o + 4; var i = 1
            while (i < S) {
                val v = b[p++].toInt() and 0xFF
                out[i * ch + c] = dec(v and 15, st).toShort(); i++
                out[i * ch + c] = dec(v shr 4, st).toShort(); i++
            }
        }
        return out
    }
}

/** One audio stream: blocks stored in a file, with a bitmap of which ones have arrived. */
class AStream(val fid: String, val rate: Int, val ch: Int, val total: Int, val head: Int, file: File) {
    val blockBytes = ch * Adpcm.CH_BYTES
    val sid: Int = fid.toLong(16).toInt()
    val msPerBlock: Double = Adpcm.S * 1000.0 / rate
    private val raf = RandomAccessFile(file.also { it.parentFile?.mkdirs() }, "rw")
    private val bits = BitSet(total)
    @Volatile var have = 0
    @Volatile var contig = 0
    @Volatile var acked = false
    @Volatile var playIdx = 0

    @Synchronized fun put(i: Int, b: ByteArray): Boolean {
        if (i !in 0 until total || bits[i] || b.size != blockBytes) return false
        raf.seek(i.toLong() * blockBytes); raf.write(b); bits.set(i); have++
        while (contig < total && bits[contig]) contig++
        return true
    }
    @Synchronized fun get(i: Int): ByteArray? {
        if (i !in 0 until total || !bits[i]) return null
        val b = ByteArray(blockBytes); raf.seek(i.toLong() * blockBytes); raf.readFully(b); return b
    }
    @Synchronized fun has(i: Int) = i in 0 until total && bits[i]
    @Synchronized fun firstMissingFrom(p: Int): Int { var i = p.coerceIn(0, total); while (i < total && bits[i]) i++; return i }
    fun maxBlocks() = maxOf(1, 30000 / blockBytes)
    /** Packet = 0x41 | stream id | first block | count | blocks. Null if a block in the range is missing. */
    fun pack(first: Int, count: Int): ByteArray? {
        val out = ByteArray(11 + count * blockBytes); val bb = ByteBuffer.wrap(out)
        bb.put(0x41); bb.putInt(sid); bb.putInt(first); bb.putShort(count.toShort())
        for (k in 0 until count) { val blk = get(first + k) ?: return null; bb.put(blk) }
        return out
    }
    fun close() { try { raf.close() } catch (_: Exception) {} }
}
