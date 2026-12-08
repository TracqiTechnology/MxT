package data.sniffer

import data.model.EcuPlatform

/**
 * Builds byte-pattern signatures from a reference BIN with known RAM addresses.
 *
 * For each known variable, finds all code references to its address in the binary,
 * extracts a context window around each reference, and replaces the address bytes
 * with wildcards. The resulting patterns can be matched against other BINs of
 * the same ECU family to discover relocated addresses.
 */
object SignatureBuilder {

    /** Bytes of context on each side of the address reference. */
    private const val CONTEXT_WINDOW = 16

    /** Maximum signatures to keep per variable. */
    private const val MAX_SIGNATURES_PER_VAR = 5

    /** Minimum quality score to keep a signature. */
    private const val MIN_QUALITY = 0.3

    /**
     * Build a signature database from a reference binary and known RAM variables.
     *
     * @param referenceBin The raw binary content (code segments)
     * @param baseAddress The base address of the binary (e.g., 0x800000 for ME7 flash)
     * @param variables Known RAM variables with their addresses
     * @param platform ECU platform (determines address encoding)
     * @param referenceId Identifier for this reference (e.g., software version)
     */
    fun build(
        referenceBin: ByteArray,
        baseAddress: Long,
        variables: List<RamVariable>,
        platform: EcuPlatform,
        referenceId: String = ""
    ): SignatureDatabase {
        val addressWidth = platform.addressWidth
        val allSignatures = mutableMapOf<String, List<SignaturePattern>>()
        val varMap = mutableMapOf<String, RamVariable>()

        // Collect all address encodings to detect collisions and know which keys to index
        val collisionCounts = mutableMapOf<Int, Int>()
        val varKeys = IntArray(variables.size)
        val varDegenerate = BooleanArray(variables.size)
        for (idx in variables.indices) {
            val v = variables[idx]
            val key = encodeAddressKey(v.address, addressWidth)
            varKeys[idx] = key
            collisionCounts[key] = (collisionCounts[key] ?: 0) + 1
            varDegenerate[idx] = isDegenerateKey(key, addressWidth)
        }

        // Single-pass index of all code-range address occurrences and 4-byte pattern windows
        val codeOffsetsByKey = indexCodeOccurrences(referenceBin, baseAddress, platform, collisionCounts.keys, addressWidth)
        val patternIndex = BinaryPatternIndex(referenceBin)

        for (idx in variables.indices) {
            val variable = variables[idx]
            varMap[variable.name] = variable

            // Skip degenerate addresses (all zeros or all 0xFF)
            if (varDegenerate[idx]) continue

            val key = varKeys[idx]
            val codeOccurrences = codeOffsetsByKey[key] ?: continue

            val patterns = ArrayList<SignaturePattern>(codeOccurrences.size)
            for (offset in codeOccurrences) {
                buildPattern(referenceBin, offset, addressWidth)?.let { patterns.add(it) }
            }

            // Score by uniqueness
            val collisionCount = collisionCounts[key] ?: 1
            val invCollision = 1.0 / collisionCount
            val invVarCount = 1.0 / variables.size.toDouble()
            val scored = patterns.map { pattern ->
                val uniquenessScore = 1.0 - (patternIndex.countMatches(pattern) - 1).coerceAtLeast(0) * invVarCount
                pattern.copy(quality = uniquenessScore * invCollision)
            }

            val filtered = scored
                .filter { it.quality >= MIN_QUALITY }
                .sortedByDescending { it.quality }
                .take(MAX_SIGNATURES_PER_VAR)

            if (filtered.isNotEmpty()) {
                allSignatures[variable.name] = filtered
            }
        }

        return SignatureDatabase(
            platform = platform,
            referenceId = referenceId,
            variables = varMap,
            signatures = allSignatures
        )
    }

    /**
     * Encode a RAM address as the bytes that would appear in code.
     *
     * C167 (ME7/Motronic): 16-bit DPP offset, little-endian (strip $38xxxx → $xxxx)
     * TriCore (MED9/MED17): 32-bit absolute address, little-endian
     */
    internal fun encodeAddress(address: Long, platform: EcuPlatform): ByteArray {
        return when (platform.addressWidth) {
            2 -> {
                // C167: RAM $38xxxx → DPP3 offset $xxxx (lower 16 bits)
                val offset = (address and 0xFFFF).toInt()
                byteArrayOf(
                    (offset and 0xFF).toByte(),
                    ((offset shr 8) and 0xFF).toByte()
                )
            }
            4 -> {
                // TriCore: full 32-bit address, little-endian
                byteArrayOf(
                    (address and 0xFF).toByte(),
                    ((address shr 8) and 0xFF).toByte(),
                    ((address shr 16) and 0xFF).toByte(),
                    ((address shr 24) and 0xFF).toByte()
                )
            }
            else -> throw IllegalArgumentException("Unsupported address width: ${platform.addressWidth}")
        }
    }

    /** First 16-bit C167 offset that DPP3 maps to the on-chip RAM/SFR segment (0x00C000..0x00FFFF). */
    private const val C167_ON_CHIP_BASE = 0xC000L

    /**
     * True when [address] is somewhere the platform's variables live: its RAM window, or, on the
     * C167, the on-chip RAM at 0x00C000..0x00FFFF (e.g. `nmot_w` at 0x00F87A).
     */
    internal fun isRamAddress(address: Long, platform: EcuPlatform): Boolean =
        address in platform.ramRangeStart..platform.ramRangeEnd ||
            (platform.addressWidth == 2 && address in C167_ON_CHIP_BASE..0xFFFFL)

    /**
     * Decode address bytes from a pattern match back to a full RAM address.
     *
     * C167: offsets 0xC000..0xFFFF go through DPP3 to the on-chip RAM at the same physical
     * address (DAMOS lists them as `$F87A`); every lower offset is in the 0x38xxxx RAM window.
     */
    internal fun decodeAddress(bytes: ByteArray, platform: EcuPlatform): Long {
        return when (platform.addressWidth) {
            2 -> {
                val offset = (bytes[0].toInt() and 0xFF) or ((bytes[1].toInt() and 0xFF) shl 8)
                if (offset >= C167_ON_CHIP_BASE) offset.toLong() else platform.ramRangeStart + offset.toLong()
            }
            4 -> {
                (bytes[0].toLong() and 0xFF) or
                    ((bytes[1].toLong() and 0xFF) shl 8) or
                    ((bytes[2].toLong() and 0xFF) shl 16) or
                    ((bytes[3].toLong() and 0xFF) shl 24)
            }
            else -> throw IllegalArgumentException("Unsupported address width: ${platform.addressWidth}")
        }
    }

    private fun encodeAddressKey(address: Long, addressWidth: Int): Int = when (addressWidth) {
        2 -> (address and 0xFFFFL).toInt()
        4 -> address.toInt()
        else -> throw IllegalArgumentException("Unsupported address width: $addressWidth")
    }

    private fun isDegenerateKey(key: Int, addressWidth: Int): Boolean = when (addressWidth) {
        2 -> key == 0 || key == 0xFFFF
        4 -> key == 0 || key == -1
        else -> false
    }

    /**
     * Merge [platform.codeRanges] into sorted, non-overlapping file-offset ranges
     * clamped to `0..(binSize - addressWidth)`, then index every needed address
     * occurrence in a single scan over the code bytes.
     */
    private fun indexCodeOccurrences(
        bin: ByteArray,
        baseAddress: Long,
        platform: EcuPlatform,
        neededKeys: Set<Int>,
        addressWidth: Int
    ): Map<Int, IntArray> {
        val limit = bin.size - addressWidth
        if (limit < 0 || neededKeys.isEmpty()) return emptyMap()

        val ranges = mergedCodeOffsetRanges(baseAddress, limit, platform.codeRanges)
        if (ranges.isEmpty()) return emptyMap()

        return when (addressWidth) {
            2 -> indexCodeOccurrences16(bin, ranges, neededKeys)
            4 -> indexCodeOccurrences32(bin, ranges, neededKeys)
            else -> throw IllegalArgumentException("Unsupported address width: $addressWidth")
        }
    }

    private fun mergedCodeOffsetRanges(
        baseAddress: Long,
        limit: Int,
        codeRanges: List<LongRange>
    ): List<IntRange> {
        val clamped = codeRanges.mapNotNull { range ->
            val start = (range.first - baseAddress).coerceAtLeast(0L)
            val end = (range.last - baseAddress).coerceAtMost(limit.toLong())
            if (start <= end) start.toInt()..end.toInt() else null
        }.sortedBy { it.first }
        if (clamped.isEmpty()) return emptyList()

        val merged = mutableListOf<IntRange>()
        var current = clamped[0]
        for (i in 1 until clamped.size) {
            val next = clamped[i]
            if (next.first <= current.last + 1) {
                if (next.last > current.last) current = current.first..next.last
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    private fun indexCodeOccurrences16(
        bin: ByteArray,
        ranges: List<IntRange>,
        neededKeys: Set<Int>
    ): Map<Int, IntArray> {
        val needed = BooleanArray(65536)
        for (k in neededKeys) {
            if (!isDegenerateKey(k, 2)) needed[k] = true
        }
        val counts = IntArray(65536)
        for (range in ranges) {
            for (i in range) {
                val key = (bin[i].toInt() and 0xFF) or ((bin[i + 1].toInt() and 0xFF) shl 8)
                if (needed[key]) counts[key]++
            }
        }
        val arrays = arrayOfNulls<IntArray>(65536)
        val result = HashMap<Int, IntArray>(neededKeys.size)
        for (k in neededKeys) {
            val c = counts[k]
            if (c > 0) {
                val arr = IntArray(c)
                arrays[k] = arr
                result[k] = arr
            }
        }
        val pos = IntArray(65536)
        for (range in ranges) {
            for (i in range) {
                val key = (bin[i].toInt() and 0xFF) or ((bin[i + 1].toInt() and 0xFF) shl 8)
                val arr = arrays[key]
                if (arr != null) {
                    arr[pos[key]++] = i
                }
            }
        }
        return result
    }

    private fun indexCodeOccurrences32(
        bin: ByteArray,
        ranges: List<IntRange>,
        neededKeys: Set<Int>
    ): Map<Int, IntArray> {
        val activeKeys = neededKeys.filterTo(HashSet(neededKeys.size)) { !isDegenerateKey(it, 4) }
        val lists = HashMap<Int, MutableList<Int>>()
        for (range in ranges) {
            for (i in range) {
                val key = (bin[i].toInt() and 0xFF) or
                    ((bin[i + 1].toInt() and 0xFF) shl 8) or
                    ((bin[i + 2].toInt() and 0xFF) shl 16) or
                    ((bin[i + 3].toInt() and 0xFF) shl 24)
                if (key in activeKeys) {
                    lists.getOrPut(key) { ArrayList() }.add(i)
                }
            }
        }
        return lists.mapValues { (_, v) -> v.toIntArray() }
    }

    /** Build a signature pattern from a binary at a given address-reference offset. */
    private fun buildPattern(bin: ByteArray, addressOffset: Int, addressWidth: Int): SignaturePattern? {
        val start = addressOffset - CONTEXT_WINDOW
        val end = addressOffset + addressWidth + CONTEXT_WINDOW

        if (start < 0 || end > bin.size) return null

        val totalSize = end - start
        val bytes = ByteArray(totalSize)
        val mask = ByteArray(totalSize) { 0xFF.toByte() }
        val addrIndices = IntArray(addressWidth)

        System.arraycopy(bin, start, bytes, 0, totalSize)

        // Set address byte positions as wildcards
        val addrStart = CONTEXT_WINDOW
        for (i in 0 until addressWidth) {
            mask[addrStart + i] = 0x00
            addrIndices[i] = addrStart + i
        }

        return SignaturePattern(
            bytes = bytes,
            mask = mask,
            addressByteIndices = addrIndices,
            quality = 0.0  // scored later
        )
    }
}
