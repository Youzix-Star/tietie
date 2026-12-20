package io.github.youzixstar.tietie.qrxfer

/**
 * Systematic-carousel fountain code (Decimen wire v2/v3).
 *
 * Each cycle sends a systematic sweep of all k blocks followed by k mid-degree
 * repair frames whose XOR subsets are derived from the absolute sequence
 * number, so a receiver joining anywhere rebuilds the payload from any ~k
 * distinct frames in any order.
 */
object Fountain {
    fun cycleLength(k: Int): Int = 2 * k

    fun frameSeed(sessionId: Int, seq: Long): Int {
        var h = ((sessionId + 1) * 0x9E3779B1.toInt()) xor (seq.toInt() + 0x85EBCA6B.toInt())
        h = (h xor (h ushr 13)) * 0xC2B2AE35.toInt()
        return h xor (h ushr 16)
    }

    fun frameComposition(k: Int, sessionId: Int, seq: Long): IntArray {
        val pos = (seq % cycleLength(k).toLong()).toInt()
        if (pos < k) return intArrayOf(pos)
        val rnd = OpticalProtocol.splitmix32(frameSeed(sessionId, seq))
        val degree = minOf(
            k,
            REPAIR_DEGREE_MIN + OpticalProtocol.unsignedMod(rnd.next(), REPAIR_DEGREE_MAX - REPAIR_DEGREE_MIN + 1),
        )
        val set = LinkedHashSet<Int>(degree * 2)
        while (set.size < degree) {
            set.add(OpticalProtocol.unsignedMod(rnd.next(), k))
        }
        return set.toIntArray()
    }

    private const val REPAIR_DEGREE_MIN = 4
    private const val REPAIR_DEGREE_MAX = 24

    private fun xorInto(dst: ByteArray, src: ByteArray) {
        for (i in dst.indices) {
            dst[i] = (dst[i].toInt() xor src[i].toInt()).toByte()
        }
    }
}

class LTEncoder(
    private val payload: ByteArray,
    val blockLen: Int,
    val sessionId: Int,
) {
    val k: Int = maxOf(1, (payload.size + blockLen - 1) / blockLen)
    private val blocks: Array<ByteArray> = Array(k) { b ->
        val start = b * blockLen
        val len = (payload.size - start).coerceIn(0, blockLen)
        ByteArray(blockLen).also { block ->
            if (len > 0) System.arraycopy(payload, start, block, 0, len)
        }
    }

    fun encode(seq: Long): ByteArray {
        val indices = Fountain.frameComposition(k, sessionId, seq)
        val out = ByteArray(blockLen)
        for (b in indices) {
            val src = blocks[b]
            for (i in 0 until blockLen) {
                out[i] = (out[i].toInt() xor src[i].toInt()).toByte()
            }
        }
        return out
    }
}

class LTDecoder(
    val k: Int,
    val blockLen: Int,
    val sessionId: Int,
    val totalLen: Int,
) {
    private class PendingFrame(val idx: MutableSet<Int>, val data: ByteArray)

    private val solved: Array<ByteArray?> = arrayOfNulls(k)
    private val byBlock = HashMap<Int, MutableSet<PendingFrame>>()
    private val seen = HashSet<Long>()

    var solvedCount = 0
        private set
    var framesNew = 0
        private set
    var framesDup = 0
        private set
    var framesRedundant = 0
        private set

    val isComplete: Boolean get() = solvedCount >= k

    fun addFrame(seq: Long, block: ByteArray) {
        if (!seen.add(seq)) {
            framesDup++
            return
        }
        framesNew++
        if (isComplete) return

        val idx = LinkedHashSet<Int>().apply {
            for (b in Fountain.frameComposition(k, sessionId, seq)) add(b)
        }
        val data = ByteArray(blockLen)
        System.arraycopy(block, 0, data, 0, minOf(blockLen, block.size))
        val iterator = idx.iterator()
        while (iterator.hasNext()) {
            val b = iterator.next()
            val s = solved[b]
            if (s != null) {
                FountainXor.xor(data, s)
                iterator.remove()
            }
        }
        if (idx.isEmpty()) {
            framesRedundant++
            return
        }
        if (idx.size == 1) {
            resolve(idx.first(), data)
            return
        }
        val pf = PendingFrame(idx, data)
        for (b in idx) {
            byBlock.getOrPut(b) { LinkedHashSet() }.add(pf)
        }
    }

    private fun resolve(b0: Int, w0: ByteArray) {
        val queue = ArrayDeque<Pair<Int, ByteArray>>()
        queue.addLast(b0 to w0)
        while (queue.isNotEmpty()) {
            val (b, w) = queue.removeLast()
            if (solved[b] != null) continue
            solved[b] = w
            solvedCount++
            val waiting = byBlock.remove(b) ?: continue
            for (pf in waiting) {
                FountainXor.xor(pf.data, w)
                pf.idx.remove(b)
                if (pf.idx.size == 1) {
                    val r = pf.idx.first()
                    byBlock[r]?.remove(pf)
                    if (solved[r] == null) queue.addLast(r to pf.data)
                }
            }
        }
    }

    fun assemble(): ByteArray? {
        if (!isComplete) return null
        val out = ByteArray(totalLen)
        for (b in 0 until k) {
            val start = b * blockLen
            val len = minOf(blockLen, totalLen - start)
            if (len > 0) System.arraycopy(solved[b]!!, 0, out, start, len)
        }
        return out
    }
}

private object FountainXor {
    fun xor(dst: ByteArray, src: ByteArray) {
        for (i in dst.indices) {
            dst[i] = (dst[i].toInt() xor src[i].toInt()).toByte()
        }
    }
}
