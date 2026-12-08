package data.sniffer

import kotlin.test.Test
import kotlin.test.assertEquals

class BinaryPatternIndexTest {

    private fun linearFind(bin: ByteArray, pattern: SignaturePattern): List<Int> {
        val results = mutableListOf<Int>()
        val patLen = pattern.bytes.size
        val limit = bin.size - patLen
        if (limit < 0) return results
        outer@ for (i in 0..limit) {
            for (j in 0 until patLen) {
                if (pattern.mask[j] != 0.toByte() && bin[i + j] != pattern.bytes[j]) continue@outer
            }
            results.add(i)
        }
        return results
    }

    @Test
    fun `indexed search matches linear scan across padding, wildcards, and repeated code`() {
        val bin = ByteArray(4096) { i ->
            when {
                i in 0 until 512 -> 0x00 // heavy zero-padding
                i in 512 until 1024 -> 0xFF.toByte() // heavy 0xFF-padding
                else -> ((i * 37 + 17) % 251).toByte()
            }
        }
        // Plant identical 34-byte code sequences (16 prefix + 2-byte address + 16 suffix) at 3 offsets
        val prefix = ByteArray(16) { idx -> if (idx < 8) 0x00 else (0xA0 + idx).toByte() }
        val suffix = ByteArray(16) { idx -> (0x50 + idx).toByte() }
        val plantedOffsets = listOf(1100, 2200, 3300)
        for ((n, off) in plantedOffsets.withIndex()) {
            System.arraycopy(prefix, 0, bin, off, 16)
            bin[off + 16] = (0x10 + n).toByte()
            bin[off + 17] = (0x20 + n).toByte()
            System.arraycopy(suffix, 0, bin, off + 18, 16)
        }

        val index = BinaryPatternIndex(bin)
        val patBytes = ByteArray(34)
        System.arraycopy(prefix, 0, patBytes, 0, 16)
        System.arraycopy(suffix, 0, patBytes, 18, 16)
        val patMask = ByteArray(34) { idx -> if (idx in 16..17) 0x00 else 0xFF.toByte() }
        val pattern = SignaturePattern(patBytes, patMask, intArrayOf(16, 17), 1.0)

        assertEquals(plantedOffsets, index.findMatches(pattern))
        assertEquals(plantedOffsets.size, index.countMatches(pattern))
        assertEquals(linearFind(bin, pattern), index.findMatches(pattern))

        // Sparse-mask pattern with no 4 consecutive concrete bytes exercises linear fallback.
        val sparseMask = ByteArray(10) { idx -> if (idx % 2 == 0) 0xFF.toByte() else 0x00 }
        val sparseBytes = bin.copyOfRange(1500, 1510)
        val sparse = SignaturePattern(sparseBytes, sparseMask, intArrayOf(1), 1.0)
        assertEquals(linearFind(bin, sparse), index.findMatches(sparse))
        assertEquals(linearFind(bin, sparse).size, index.countMatches(sparse))

        // Tiny binary (<4 bytes) exercises unindexed fallback.
        val tiny = byteArrayOf(1, 2, 3)
        val tinyIndex = BinaryPatternIndex(tiny)
        val tinyPat = SignaturePattern(byteArrayOf(2, 3), byteArrayOf(0xFF.toByte(), 0xFF.toByte()), intArrayOf(), 1.0)
        assertEquals(listOf(1), tinyIndex.findMatches(tinyPat))
        assertEquals(1, tinyIndex.countMatches(tinyPat))
    }
}
