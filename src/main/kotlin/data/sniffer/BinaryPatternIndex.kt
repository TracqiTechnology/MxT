package data.sniffer

/**
 * Single-pass 4-byte inverted index over a binary image for mask-aware signature
 * matching.
 *
 * Every position `p` in `0..(bin.size - 4)` is bucketed by its 4-byte little-endian
 * word into flat primitive `IntArray` chains stored in ascending offset order.
 * Queries select the rarest 4-byte concrete (non-wildcard) anchor inside a
 * [SignaturePattern] using [bucketCount], then verify all non-wildcard bytes at
 * each candidate position — producing the exact same match set and ascending order
 * as a full linear scan in O(candidates) instead of O(bin.size).
 */
internal class BinaryPatternIndex(private val bin: ByteArray) {

    private val tableMask: Int
    private val head: IntArray
    private val next: IntArray
    private val bucketCount: IntArray
    private val indexed: Boolean

    init {
        if (bin.size >= 4) {
            val tableSize = chooseTableSize(bin.size)
            tableMask = tableSize - 1
            head = IntArray(tableSize) { -1 }
            next = IntArray(bin.size)
            bucketCount = IntArray(tableSize)
            // Iterate backwards so each bucket's linked list yields offsets in ascending order.
            for (p in (bin.size - 4) downTo 0) {
                val bucket = mix32(readIntLE(bin, p)) and tableMask
                next[p] = head[bucket]
                head[bucket] = p
                bucketCount[bucket]++
            }
            indexed = true
        } else {
            tableMask = 0
            head = IntArray(0)
            next = IntArray(0)
            bucketCount = IntArray(0)
            indexed = false
        }
    }

    fun countMatches(pattern: SignaturePattern): Int {
        val patLen = pattern.bytes.size
        val limit = bin.size - patLen
        if (limit < 0) return 0
        if (!indexed) return countMatchesLinear(pattern, limit)

        val anchor = selectBestAnchor(pattern)
        if (anchor < 0) return countMatchesLinear(pattern, limit)

        val bucket = mix32(readIntLE(pattern.bytes, anchor)) and tableMask
        var count = 0
        var p = head[bucket]
        while (p != -1) {
            val start = p - anchor
            if (start in 0..limit && matchesAt(start, pattern)) {
                count++
            }
            p = next[p]
        }
        return count
    }

    fun findMatches(pattern: SignaturePattern): List<Int> {
        val patLen = pattern.bytes.size
        val limit = bin.size - patLen
        if (limit < 0) return emptyList()
        if (!indexed) return findMatchesLinear(pattern, limit)

        val anchor = selectBestAnchor(pattern)
        if (anchor < 0) return findMatchesLinear(pattern, limit)

        val bucket = mix32(readIntLE(pattern.bytes, anchor)) and tableMask
        val results = mutableListOf<Int>()
        var p = head[bucket]
        while (p != -1) {
            val start = p - anchor
            if (start in 0..limit && matchesAt(start, pattern)) {
                results.add(start)
            }
            p = next[p]
        }
        return results
    }

    /**
     * Pick a 4-byte concrete (non-wildcard) window inside [pattern] whose hash bucket
     * has the fewest occurrences in [bin]. Avoids pathological padding windows like
     * `00 00 00 00` or `FF FF FF FF` whenever any rarer 4-byte instruction window exists.
     */
    private fun selectBestAnchor(pattern: SignaturePattern): Int {
        val mask = pattern.mask
        val bytes = pattern.bytes
        val patLen = bytes.size
        if (patLen < 4) return -1

        var bestAnchor = -1
        var bestCount = Int.MAX_VALUE

        // Check aligned 4-byte windows first (fast path covers every 34/36-byte signature).
        var off = 0
        while (off <= patLen - 4) {
            if (isConcrete4(mask, off)) {
                val c = bucketCount[mix32(readIntLE(bytes, off)) and tableMask]
                if (c < bestCount) {
                    bestCount = c
                    bestAnchor = off
                    if (c <= 1) return bestAnchor
                }
            }
            off += 4
        }
        // Also check the trailing 4-byte window when patLen is not a multiple of 4 (e.g. 34 bytes).
        val tail = patLen - 4
        if (tail > 0 && tail % 4 != 0 && isConcrete4(mask, tail)) {
            val c = bucketCount[mix32(readIntLE(bytes, tail)) and tableMask]
            if (c < bestCount) {
                bestCount = c
                bestAnchor = tail
                if (c <= 1) return bestAnchor
            }
        }
        if (bestAnchor >= 0) return bestAnchor

        // Fallback for custom sparse masks: scan every offset for any 4 concrete bytes.
        for (i in 0..(patLen - 4)) {
            if (isConcrete4(mask, i)) {
                val c = bucketCount[mix32(readIntLE(bytes, i)) and tableMask]
                if (c < bestCount) {
                    bestCount = c
                    bestAnchor = i
                    if (c <= 1) return bestAnchor
                }
            }
        }
        return bestAnchor
    }

    private fun isConcrete4(mask: ByteArray, offset: Int): Boolean =
        mask[offset] != 0.toByte() &&
            mask[offset + 1] != 0.toByte() &&
            mask[offset + 2] != 0.toByte() &&
            mask[offset + 3] != 0.toByte()

    private fun matchesAt(start: Int, pattern: SignaturePattern): Boolean {
        val bytes = pattern.bytes
        val mask = pattern.mask
        for (j in bytes.indices) {
            if (mask[j] != 0.toByte() && bin[start + j] != bytes[j]) return false
        }
        return true
    }

    private fun countMatchesLinear(pattern: SignaturePattern, limit: Int): Int {
        var count = 0
        for (i in 0..limit) {
            if (matchesAt(i, pattern)) count++
        }
        return count
    }

    private fun findMatchesLinear(pattern: SignaturePattern, limit: Int): List<Int> {
        val results = mutableListOf<Int>()
        for (i in 0..limit) {
            if (matchesAt(i, pattern)) results.add(i)
        }
        return results
    }

    companion object {
        private const val MIN_TABLE_SIZE = 1 shl 12 // 4K
        private const val MAX_TABLE_SIZE = 1 shl 21 // 2M buckets (8 MB)

        private fun chooseTableSize(binSize: Int): Int {
            var size = MIN_TABLE_SIZE
            while (size < binSize && size < MAX_TABLE_SIZE) {
                size = size shl 1
            }
            return size
        }

        private fun readIntLE(data: ByteArray, offset: Int): Int =
            (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8) or
                ((data[offset + 2].toInt() and 0xFF) shl 16) or
                ((data[offset + 3].toInt() and 0xFF) shl 24)

        /** Murmur3 finalizer avalanche for uniform bucket distribution over 4-byte code words. */
        private fun mix32(value: Int): Int {
            var h = value
            h = (h xor (h ushr 16)) * -0x7a143595
            h = (h xor (h ushr 13)) * -0x3d4d51cb
            return h xor (h ushr 16)
        }
    }
}
