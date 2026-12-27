package domain.model.med17

import java.io.File
import java.io.FileInputStream
import java.util.Locale

/**
 * Native Bosch MED17 / EDC17 full-flash (`2 MB..8 MB`) checksum and Mode 09 CVN verifier/corrector.
 *
 * Covers all four in-binary integrity layers found on TriCore full-flash images (e.g. VAG 4.0T
 * `MED17.1.1` TC1797 4 MB and `MED17.1.62` TC1793 4 MB) while leaving ~508 KB DS1 calibration
 * partition slices untouched (`NotApplicable`):
 *
 * 1. **Bosch SWE `ADD16` (`0x10`) and `ADD32` (`0x01`) structures** — arithmetic adjustment of the
 *    final 32-bit dword of the covered range to hit `expected` (`0xCAFEAFFE`).
 * 2. **Per-block 16-byte `sum16LE` complement-pair descriptor tables** (`[start, end, sum32, ~sum32]`)
 *    — 32-bit (`mod 2^32`) sum of 16-bit little-endian words over `[start..end]` inclusive, skipping
 *    `0xCAFEAFFE` reserved sentinel descriptors.
 * 3. **SAE J1979 Mode 09 CVN preservation** — 5-region IEEE 802.3 `CRC32` solved in closed form over
 *    GF(2) using a `sum16LE`-invariant 8-byte `(x, ~x)` complement pair in an erased Dataset `#0`
 *    slot (`0x00000000` / `0xFFFFFFFF` / `0xC3C3C3C3`), so restoring the original CVN never invalidates
 *    an overlapping `sum16LE` descriptor.
 * 4. **Bosch SWE `CRC32` (`0x00`) structures** — IEEE 802.3 reflected `0xEDB88320` over 32-bit LE
 *    dwords solved via 32x32 GF(2) Gaussian elimination into the 4-byte `dCSAdjust` word
 *    (`blockEnd - 7`), **preserving** all 128-byte RSA-1024 epilog signature bytes
 *    (`blockEnd - 135 .. blockEnd - 8`) untouched.
 *
 * Pure `ByteArray` mutation only (Rule L3): file writes go through [data.writer.BinWriter].
 */
object Med17Checksum {

    const val MIN_FULL_FLASH_BYTES: Int = 2 * 1024 * 1024
    const val MAX_FULL_FLASH_BYTES: Int = 8 * 1024 * 1024

    private const val MAGIC_SEED = 0xFADE_CAFEL
    private const val MAGIC_EXPECTED = 0xCAFE_AFFEL
    private const val BLOCK_END_MARKER = 0xDEAD_BEEFL
    private const val MAGIC_OFFSET_FROM_HEADER = 0x40
    private const val MIN_BLOCK_HEADER_BYTES = 72
    private const val CHECKSUM_STRUCT_BYTES = 32
    private const val RSA_SIGNATURE_BYTES = 128

    const val ALGO_CRC32 = 0x00
    const val ALGO_ADD32 = 0x01
    const val ALGO_ADD16 = 0x10

    private const val FLASH_SEGMENT_MASK = 0x0FFF_FFFFL
    private const val CANONICAL_FLASH_BASE = 0x8000_0000L

    private val BLANK_WORDS = setOf(0xFFFF_FFFFL, 0xAFAF_AFAFL)
    private val ERASED_DWORDS = setOf(0x0000_0000L, 0xFFFF_FFFFL, 0xC3C3_C3C3L)
    private val CODE_BLOCK_TYPE_IDS = setOf(0x10, 0x40, 0x50, 0xA0, 0xB0)

    private val BLOCK_TYPE_NAMES = mapOf(
        0x10 to "Startup Block",
        0x20 to "Tuning protection",
        0x30 to "Customer Block",
        0x40 to "Application software #0",
        0x50 to "Application software #1",
        0x60 to "Dataset #0",
        0x70 to "Dataset #1",
        0x80 to "Variant dataset",
        0x90 to "Customer Tuning protection",
        0xA0 to "Application software #2",
        0xB0 to "Application software #3",
        0xC0 to "Absolute constants #0",
        0xD0 to "Emulation extension chip",
        0xE0 to "Customer specific",
        0xF0 to "Ramloader",
        0xF1 to "Application Attestation",
    )

    /** Standard IEEE 802.3 reflected CRC-32 table (polynomial `0xEDB88320`). */
    private val CRC32_TABLE: IntArray = IntArray(256) { i ->
        var crc = i
        repeat(8) {
            crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xEDB8_8320.toInt() else (crc ushr 1)
        }
        crc
    }

    data class SweChecksumStructure(
        val structOffset: Int,
        val blockIndex: Int,
        val blockName: String,
        val algorithm: Int,
        val rangeStart: Int,
        val rangeEndInclusive: Int,
        val seed: Long,
        val expectedRaw: Long,
        val calculated: Long?,
        val reserved: Boolean,
    ) {
        val algorithmName: String
            get() = when (algorithm) {
                ALGO_CRC32 -> "CRC32"
                ALGO_ADD32 -> "ADD32"
                ALGO_ADD16 -> "ADD16"
                else -> String.format(Locale.ROOT, "UNKNOWN(0x%02X)", algorithm)
            }

        val target: Long
            get() = if (algorithm == ALGO_CRC32) (expectedRaw.inv() and 0xFFFF_FFFFL) else expectedRaw

        val valid: Boolean
            get() = reserved || (calculated != null && calculated == target)
    }

    data class SweBlock(
        val index: Int,
        val name: String,
        val blockIdentifier: Long,
        val binStart: Int,
        val binEnd: Int,
        val blockStartMem: Long,
        val blockEndMem: Long,
        val size: Int,
        val swIdentifier: String,
        val checksumAdjust: Long,
        val headerChecksum: Long,
        val reserved: Boolean,
        val structures: List<SweChecksumStructure>,
    ) {
        val blockTypeId: Int get() = (blockIdentifier and 0xFFL).toInt()
        val adjustOffset: Int get() = binEnd - 7
        val signatureRange: IntRange get() = (adjustOffset - RSA_SIGNATURE_BYTES) until adjustOffset
    }

    data class Sum16Descriptor(
        val tableOffset: Int,
        val rangeStart: Int,
        val rangeEndInclusive: Int,
        val stored: Long,
        val storedComplement: Long,
        val calculated: Long,
        val isSentinel: Boolean,
    ) {
        val valid: Boolean
            get() = isSentinel || (
                stored == calculated &&
                    ((stored xor storedComplement) and 0xFFFF_FFFFL) == 0xFFFF_FFFFL
                )
    }

    data class CvnRegion(
        val fileStart: Int,
        val fileEndInclusive: Int,
    )

    data class CvnInfo(
        val configOffset: Int,
        val regions: List<CvnRegion>,
        val datasetStart: Int,
        val datasetWocsEndInclusive: Int,
        val cvn: Long,
    ) {
        val cvnHex: String get() = String.format(Locale.ROOT, "%08X", cvn and 0xFFFF_FFFFL)
    }

    data class Med17ChecksumReport(
        val fileSize: Int,
        val isFullFlash: Boolean,
        val supported: Boolean,
        val unsupportedReason: String?,
        val sweBlocks: List<SweBlock>,
        val sum16Descriptors: List<Sum16Descriptor>,
        val cvnInfo: CvnInfo?,
        val warnings: List<String> = emptyList(),
    ) {
        val sweStructures: List<SweChecksumStructure>
            get() = sweBlocks.flatMap { it.structures }.filterNot { it.reserved }

        val checkableSum16Descriptors: List<Sum16Descriptor>
            get() = sum16Descriptors.filterNot { it.isSentinel }

        val totalBlocks: Int
            get() = sweStructures.size + checkableSum16Descriptors.size

        val invalidSweStructures: List<SweChecksumStructure>
            get() = sweStructures.filterNot { it.valid }

        val invalidSum16Descriptors: List<Sum16Descriptor>
            get() = checkableSum16Descriptors.filterNot { it.valid }

        val invalidBlocks: Int
            get() = invalidSweStructures.size + invalidSum16Descriptors.size

        val allValid: Boolean
            get() = isFullFlash && supported && totalBlocks > 0 && invalidBlocks == 0

        val cvnHex: String?
            get() = cvnInfo?.cvnHex

        fun formatSummary(): String = buildString {
            if (!isFullFlash) {
                appendLine("MED17 Checksum: NOT APPLICABLE (${fileSize / 1024} KB calibration slice — flasher handles checksums)")
                return@buildString
            }
            if (!supported) {
                appendLine("MED17 Checksum: UNSUPPORTED (${unsupportedReason ?: "unknown TriCore layout"})")
                return@buildString
            }
            val status = if (allValid) "VALID" else "INVALID ($invalidBlocks/$totalBlocks blocks failed)"
            appendLine("MED17 Full-Flash Checksum: $status (${fileSize / 1024} KB image)")
            appendLine("  Bosch SWE structs: ${sweStructures.count { it.valid }}/${sweStructures.size} valid (${sweBlocks.size} SWE blocks)")
            appendLine("  sum16LE blocks   : ${checkableSum16Descriptors.count { it.valid }}/${checkableSum16Descriptors.size} valid")
            cvnInfo?.let { appendLine("  Mode 09 CVN      : 0x${it.cvnHex} (${it.regions.size} regions)") }
            for (s in invalidSweStructures) {
                appendLine(
                    String.format(
                        Locale.ROOT,
                        "    [BAD SWE %s] %s @ 0x%06X..0x%06X: calc=%s target=0x%08X",
                        s.algorithmName,
                        s.blockName,
                        s.rangeStart,
                        s.rangeEndInclusive,
                        s.calculated?.let { String.format(Locale.ROOT, "0x%08X", it) } ?: "OOB",
                        s.target,
                    )
                )
            }
            for (d in invalidSum16Descriptors.take(10)) {
                appendLine(
                    String.format(
                        Locale.ROOT,
                        "    [BAD SUM16] @ 0x%06X (0x%06X..0x%06X): stored=0x%08X calc=0x%08X",
                        d.tableOffset,
                        d.rangeStart,
                        d.rangeEndInclusive,
                        d.stored,
                        d.calculated,
                    )
                )
            }
            for (w in warnings) appendLine("  NOTE: $w")
        }.trimEnd()
    }

    data class Med17ChecksumFixResult(
        val bytes: ByteArray,
        val before: Med17ChecksumReport,
        val after: Med17ChecksumReport,
        val fixedBlocks: Int,
        val bytesModified: Int,
        val cvnPreserved: Boolean,
    )

    sealed interface AutoFixOutcome {
        data object NotApplicable : AutoFixOutcome
        data class Updated(val result: Med17ChecksumFixResult) : AutoFixOutcome
        data class SkippedUnsupported(val reason: String) : AutoFixOutcome
    }

    /**
     * Fast streaming header scan that checks whether [file] is a `2 MB..8 MB` Bosch MED17/EDC17
     * full-flash image containing at least one SWE code block (`0xFADECAFE`/`0xCAFEAFFE` + `0xDEADBEEF`
     * end marker) without loading the entire 4–8 MB binary into memory.
     */
    fun isFullFlashFile(file: File): Boolean {
        if (!file.isFile) return false
        val len = file.length()
        if (len !in MIN_FULL_FLASH_BYTES.toLong()..MAX_FULL_FLASH_BYTES.toLong()) return false
        return runCatching {
            val chunkSize = 64 * 1024
            val overlap = 256
            val buf = ByteArray(chunkSize + overlap)
            var fileBase = 0L
            var carry = 0
            FileInputStream(file).use { fis ->
                while (true) {
                    val read = fis.read(buf, carry, chunkSize)
                    if (read <= 0) break
                    val total = carry + read
                    var pos = maxOf(MAGIC_OFFSET_FROM_HEADER, carry - 7)
                    val limit = total - 8
                    while (pos <= limit) {
                        if (
                            buf[pos] == 0xFE.toByte() &&
                            buf[pos + 1] == 0xCA.toByte() &&
                            buf[pos + 2] == 0xDE.toByte() &&
                            buf[pos + 3] == 0xFA.toByte() &&
                            buf[pos + 4] == 0xFE.toByte() &&
                            buf[pos + 5] == 0xAF.toByte() &&
                            buf[pos + 6] == 0xFE.toByte() &&
                            buf[pos + 7] == 0xCA.toByte()
                        ) {
                            val hdrInBuf = pos - MAGIC_OFFSET_FROM_HEADER
                            if (hdrInBuf >= 0 && hdrInBuf + MIN_BLOCK_HEADER_BYTES <= total) {
                                val hdrFileOff = fileBase + hdrInBuf
                                val typeId = buf[hdrInBuf].toInt() and 0xFF
                                val blockClass = buf[hdrInBuf + 15].toInt() and 0xFF
                                val sizeL = readU32Le(buf, hdrInBuf + 4)
                                val blockEndField = readU32Le(buf, hdrInBuf + 12)
                                val numStructsL = readU32Le(buf, hdrInBuf + 0x2C)
                                val blockStartMem = ((blockEndField + 5L) - sizeL - 1L) and 0xFFFF_FFFFL
                                if (
                                    typeId in CODE_BLOCK_TYPE_IDS &&
                                    buf[hdrInBuf + 1].toInt() == 0 &&
                                    buf[hdrInBuf + 3].toInt() == 0 &&
                                    (blockClass == 0x80 || blockClass == 0xA0) &&
                                    sizeL >= 0x40L &&
                                    hdrFileOff + sizeL <= len &&
                                    isFlashAddr(blockEndField) &&
                                    isFlashAddr(blockStartMem) &&
                                    numStructsL in 1L..8L &&
                                    hasEndMarkerAt(file, hdrFileOff + sizeL - 4L)
                                ) {
                                    return@runCatching true
                                }
                            }
                        }
                        pos++
                    }
                    if (total > overlap) {
                        val shift = total - overlap
                        System.arraycopy(buf, shift, buf, 0, overlap)
                        fileBase += shift
                        carry = overlap
                    } else {
                        carry = total
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun hasEndMarkerAt(file: File, markerOffset: Long): Boolean {
        if (markerOffset < 0L) return false
        FileInputStream(file).use { fis ->
            var remaining = markerOffset
            while (remaining > 0L) {
                val skipped = fis.skip(remaining)
                if (skipped <= 0L) {
                    if (fis.read() < 0) return false
                    remaining -= 1L
                } else {
                    remaining -= skipped
                }
            }
            val marker = ByteArray(4)
            var got = 0
            while (got < 4) {
                val n = fis.read(marker, got, 4 - got)
                if (n <= 0) return false
                got += n
            }
            return readU32Le(marker, 0) == BLOCK_END_MARKER
        }
    }

    fun isFullFlash(bytes: ByteArray): Boolean {
        if (bytes.size !in MIN_FULL_FLASH_BYTES..MAX_FULL_FLASH_BYTES) return false
        val rawBlocks = discoverRawSweBlocks(bytes)
        return rawBlocks.isNotEmpty() && rawBlocks.any { it.blockTypeId in CODE_BLOCK_TYPE_IDS }
    }

    fun verifyFile(file: File): Med17ChecksumReport {
        require(file.isFile) { "MED17 BIN file does not exist: ${file.path}" }
        val len = file.length()
        if (len !in MIN_FULL_FLASH_BYTES.toLong()..MAX_FULL_FLASH_BYTES.toLong()) {
            return Med17ChecksumReport(
                fileSize = len.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                isFullFlash = false,
                supported = false,
                unsupportedReason = "Not a full-flash MED17 image (${len} bytes; expected 2 MB..8 MB full read)",
                sweBlocks = emptyList(),
                sum16Descriptors = emptyList(),
                cvnInfo = null,
            )
        }
        return verify(file.readBytes())
    }

    fun verify(bytes: ByteArray): Med17ChecksumReport {
        if (bytes.size !in MIN_FULL_FLASH_BYTES..MAX_FULL_FLASH_BYTES) {
            return Med17ChecksumReport(
                fileSize = bytes.size,
                isFullFlash = false,
                supported = false,
                unsupportedReason = "Not a full-flash MED17 image (${bytes.size} bytes; expected 2 MB..8 MB full read)",
                sweBlocks = emptyList(),
                sum16Descriptors = emptyList(),
                cvnInfo = null,
            )
        }
        val rawBlocks = discoverRawSweBlocks(bytes)
        if (rawBlocks.isEmpty() || rawBlocks.none { it.blockTypeId in CODE_BLOCK_TYPE_IDS }) {
            return Med17ChecksumReport(
                fileSize = bytes.size,
                isFullFlash = false,
                supported = false,
                unsupportedReason = "No Bosch MEDC17 full-flash SWE code blocks found",
                sweBlocks = emptyList(),
                sum16Descriptors = emptyList(),
                cvnInfo = null,
            )
        }
        return evaluate(bytes, rawBlocks)
    }

    /**
     * Exact byte ranges inside [bytes] that [Med17Checksum] maintains during a write (`ADD16`/`ADD32`
     * tail dwords, SWE `CRC32` `dCSAdjust` dwords, `sum16LE` checksum/complement pairs, and the
     * Dataset `#0` trailing erased CVN compensation pair). Never includes the 128-byte RSA-1024
     * epilog signatures.
     */
    fun checksumByteRanges(bytes: ByteArray): List<IntRange> {
        if (!isFullFlash(bytes)) return emptyList()
        val rawBlocks = discoverRawSweBlocks(bytes)
        val report = evaluate(bytes, rawBlocks)
        if (!report.supported) return emptyList()
        val ranges = mutableListOf<IntRange>()
        for (block in report.sweBlocks) {
            if (block.reserved) continue
            for (cs in block.structures) {
                when (cs.algorithm) {
                    ALGO_CRC32 -> ranges += block.adjustOffset..(block.adjustOffset + 3)
                    ALGO_ADD16, ALGO_ADD32 ->
                        if (cs.rangeEndInclusive >= cs.rangeStart + 3) {
                            ranges += (cs.rangeEndInclusive - 3)..cs.rangeEndInclusive
                        }
                }
            }
        }
        for (d in report.sum16Descriptors) {
            if (!d.isSentinel) {
                ranges += (d.tableOffset + 8)..(d.tableOffset + 15)
            }
        }
        report.cvnInfo?.let { cvn ->
            // Contiguous trailing erased / (x, ~x) CVN compensation slots in Dataset #0, stopping before
            // any live ASCII EPK string or calibration payload.
            trailingCvnSlotWindow(bytes, cvn)?.let { ranges += it }
        }
        return ranges
    }

    private fun trailingCvnSlotWindow(bytes: ByteArray, cvn: CvnInfo): IntRange? {
        return trailingCvnSlotWindow(bytes, cvn.datasetStart, cvn.datasetWocsEndInclusive)
    }

    private fun trailingCvnSlotWindow(bytes: ByteArray, datasetStart: Int, datasetWocsEndInclusive: Int): IntRange? {
        val blkEnd = datasetWocsEndInclusive + 4
        val topSlot = ((blkEnd and -16) - 0x10)
        val minBound = maxOf(datasetStart + 0x40, ((blkEnd and -16) - 0x40))
        var slot = topSlot
        var lowestValid: Int? = null
        while (slot >= minBound) {
            if (slot + 8 > bytes.size) {
                slot -= 8
                continue
            }
            val w0 = readU32Le(bytes, slot)
            val w1 = readU32Le(bytes, slot + 4)
            val isErasedPair = w0 in ERASED_DWORDS && w1 in ERASED_DWORDS
            val isComplementPair = ((w0 xor w1) and 0xFFFF_FFFFL) == 0xFFFF_FFFFL
            if (!isErasedPair && !isComplementPair) break
            lowestValid = slot
            slot -= 8
        }
        return lowestValid?.let { it..(topSlot + 7) }
    }

    private fun overlapsForbidden(slotStart: Int, slotEndInclusive: Int, forbiddenRanges: List<IntRange>): IntRange? =
        forbiddenRanges.firstOrNull { slotStart <= it.last && slotEndInclusive >= it.first }

    fun autoFixIfSupported(
        bytes: ByteArray,
        preserveCvn: Boolean = true,
        referenceBytes: ByteArray? = null,
        forbiddenRanges: List<IntRange> = emptyList(),
    ): AutoFixOutcome {
        if (!isFullFlash(bytes)) return AutoFixOutcome.NotApplicable
        val before = verify(bytes)
        if (!before.supported) {
            return AutoFixOutcome.SkippedUnsupported(before.unsupportedReason ?: "Unsupported MED17 layout")
        }
        return try {
            AutoFixOutcome.Updated(
                fix(
                    bytes = bytes,
                    preserveCvn = preserveCvn,
                    referenceBytes = referenceBytes,
                    forbiddenRanges = forbiddenRanges,
                )
            )
        } catch (e: ChecksumTableOverlapException) {
            throw IllegalArgumentException(e.message, e)
        } catch (e: IllegalArgumentException) {
            AutoFixOutcome.SkippedUnsupported(e.message ?: "MED17 checksum calculation failed")
        }
    }

    private class ChecksumTableOverlapException(message: String) : RuntimeException(message)

    fun fix(
        bytes: ByteArray,
        preserveCvn: Boolean = true,
        referenceBytes: ByteArray? = null,
        forbiddenRanges: List<IntRange> = emptyList(),
    ): Med17ChecksumFixResult {
        val before = verify(bytes)
        require(before.isFullFlash && before.supported) {
            "Cannot fix MED17 checksums: ${before.unsupportedReason ?: "unsupported binary layout"}"
        }

        val targetCvn: Long? = if (preserveCvn && referenceBytes != null && referenceBytes.size == bytes.size) {
            val refCvnCfg = discoverRawSweBlocks(referenceBytes)
                .takeIf { it.isNotEmpty() }
                ?.let { discoverCvnConfig(referenceBytes, it) }
            refCvnCfg?.let { calculateCvn(referenceBytes, it) }
        } else {
            null
        }

        val needsCvnRestore = targetCvn != null && before.cvnInfo != null && before.cvnInfo.cvn != targetCvn
        if (before.allValid && !needsCvnRestore) {
            return Med17ChecksumFixResult(
                bytes = bytes.copyOf(),
                before = before,
                after = before,
                fixedBlocks = 0,
                bytesModified = 0,
                cvnPreserved = if (targetCvn != null) before.cvnInfo?.cvn == targetCvn else true,
            )
        }

        val out = bytes.copyOf()
        val rawBlocks = discoverRawSweBlocks(out)
        val cvnCfg = discoverCvnConfig(out, rawBlocks)
        var fixedCount = 0

        // Pass 1: Bosch SWE ADD16 (0x10) and ADD32 (0x01) tail-dword adjustments.
        for (blk in rawBlocks) {
            if (blk.reserved) continue
            for (cs in blk.structures) {
                if (cs.algorithm != ALGO_ADD16 && cs.algorithm != ALGO_ADD32) continue
                val startOff = memToFileInBlock(cs.csStart, blk)
                val endOff = memToFileInBlock(cs.csEnd, blk)
                require(startOff >= 0 && endOff < out.size && startOff + 3 <= endOff) {
                    "SWE ${cs.algorithm} range out of bounds in ${blk.name}"
                }
                val current = if (cs.algorithm == ALGO_ADD32) {
                    calculateAdd32(out, startOff, endOff, cs.seed)
                } else {
                    calculateAdd16(out, startOff, endOff, cs.seed)
                }
                if (current != cs.expected) {
                    val delta = (cs.expected - current) and 0xFFFF_FFFFL
                    val lastDwordOff = endOff - 3
                    overlapsForbidden(lastDwordOff, lastDwordOff + 3, forbiddenRanges)?.let { ov ->
                        throw ChecksumTableOverlapException(
                            "Refusing to modify MED17 SWE ADD tail dword at 0x${lastDwordOff.toString(16)}: overlaps calibration table range 0x${ov.first.toString(16)}..0x${ov.last.toString(16)}"
                        )
                    }
                    val oldVal = readU32Le(out, lastDwordOff)
                    writeU32Le(out, lastDwordOff, (oldVal + delta) and 0xFFFF_FFFFL)
                    fixedCount++
                }
            }
        }

        // Discover sum16LE descriptor tables on the working image.
        val rawSum16 = discoverRawSum16Descriptors(out, rawBlocks)

        // Pre-Pass 2: If we need to preserve Mode 09 CVN, locate (or reuse!) the 8-byte (slot, slot+4)
        // complement pair in Dataset #0's trailing free tail and pre-initialize it to (0, 0xFFFFFFFF)
        // before Pass 2 computes sum16LE. Every (x, ~x) pair has identical 16-bit word sum (0x0001FFFE),
        // so Pass 3 can solve x for CVN without changing sum16LE and without ever leaking 8 bytes on subsequent edits!
        var savedCvnSlot0 = 0L
        var savedCvnSlot1 = 0L
        val cvnPairSlot: Int? = if (targetCvn != null && cvnCfg != null) {
            findErasedCvnPairSlot(
                working = out,
                reference = referenceBytes ?: bytes,
                cvnCfg = cvnCfg,
                sum16Descriptors = rawSum16,
                forbiddenRanges = forbiddenRanges,
            )?.also { slot ->
                savedCvnSlot0 = readU32Le(out, slot)
                savedCvnSlot1 = readU32Le(out, slot + 4)
                writeU32Le(out, slot, 0L)
                writeU32Le(out, slot + 4, 0xFFFF_FFFFL)
            }
        } else {
            null
        }

        // Pass 2: Update per-64 KB sum16LE descriptors ([sum32, ~sum32]).
        // Pre-normalize any damaged self-covering descriptor slot to (0, 0xFFFFFFFF) before summing so its
        // own 8 checksum bytes contribute 0x0001FFFE both during and after sum16LE calculation.
        val (selfCovering, regularSum16) = rawSum16.partition { d ->
            !d.isSentinel && (d.tableOffset + 15) >= d.rangeStart && d.tableOffset <= d.rangeEndInclusive
        }
        var preNormalizedSelf = false
        for (d in selfCovering) {
            val stored = readU32Le(out, d.tableOffset + 8)
            val comp = readU32Le(out, d.tableOffset + 12)
            if (((stored xor comp) and 0xFFFF_FFFFL) != 0xFFFF_FFFFL) {
                overlapsForbidden(d.tableOffset + 8, d.tableOffset + 15, forbiddenRanges)?.let { ov ->
                    throw ChecksumTableOverlapException(
                        "Refusing to modify MED17 sum16LE descriptor at 0x${(d.tableOffset + 8).toString(16)}: overlaps calibration table range 0x${ov.first.toString(16)}..0x${ov.last.toString(16)}"
                    )
                }
                writeU32Le(out, d.tableOffset + 8, 0L)
                writeU32Le(out, d.tableOffset + 12, 0xFFFF_FFFFL)
                preNormalizedSelf = true
            }
        }
        for (d in regularSum16 + selfCovering) {
            if (d.isSentinel) continue
            val calc = calculateSum16Le(out, d.rangeStart, d.rangeEndInclusive)
            val stored = readU32Le(out, d.tableOffset + 8)
            val comp = readU32Le(out, d.tableOffset + 12)
            if (stored != calc || ((stored xor comp) and 0xFFFF_FFFFL) != 0xFFFF_FFFFL || (preNormalizedSelf && d in selfCovering)) {
                overlapsForbidden(d.tableOffset + 8, d.tableOffset + 15, forbiddenRanges)?.let { ov ->
                    throw ChecksumTableOverlapException(
                        "Refusing to modify MED17 sum16LE descriptor at 0x${(d.tableOffset + 8).toString(16)}: overlaps calibration table range 0x${ov.first.toString(16)}..0x${ov.last.toString(16)}"
                    )
                }
                writeU32Le(out, d.tableOffset + 8, calc)
                writeU32Le(out, d.tableOffset + 12, calc.inv() and 0xFFFF_FFFFL)
                fixedCount++
            }
        }

        // Pass 3: Mode 09 CVN closed-form 32x32 GF(2) solve using sum16LE-invariant (x, ~x) pair.
        var cvnSolved = false
        if (targetCvn != null && cvnCfg != null) {
            val curCvn = calculateCvn(out, cvnCfg)
            if (curCvn == targetCvn) {
                cvnSolved = true
            } else if (cvnPairSlot != null) {
                cvnSolved = solveCvnComplementPair(out, cvnCfg, targetCvn, cvnPairSlot)
                if (!cvnSolved) {
                    // Restore original slot bytes and recompute any covering sum16LE descriptors so no stray pair remains.
                    writeU32Le(out, cvnPairSlot, savedCvnSlot0)
                    writeU32Le(out, cvnPairSlot + 4, savedCvnSlot1)
                    for (d in regularSum16 + selfCovering) {
                        if (!d.isSentinel && cvnPairSlot + 7 >= d.rangeStart && cvnPairSlot <= d.rangeEndInclusive) {
                            val calc = calculateSum16Le(out, d.rangeStart, d.rangeEndInclusive)
                            writeU32Le(out, d.tableOffset + 8, calc)
                            writeU32Le(out, d.tableOffset + 12, calc.inv() and 0xFFFF_FFFFL)
                        }
                    }
                }
            }
        }

        // Pass 4: Bosch SWE CRC32 (0x00) closed-form 32x32 GF(2) solve into 4-byte dCSAdjust (binEnd - 7),
        // preserving the 128-byte RSA-1024 epilog signature intact.
        for (blk in rawBlocks) {
            if (blk.reserved) continue
            for (cs in blk.structures) {
                if (cs.algorithm != ALGO_CRC32) continue
                val startOff = memToFileInBlock(cs.csStart, blk)
                val endOff = memToFileInBlock(cs.csEnd, blk)
                val adjustOff = blk.binEnd - 7
                require(startOff >= 0 && endOff < out.size && adjustOff >= startOff && adjustOff + 3 <= endOff) {
                    "SWE CRC32 dCSAdjust (0x${adjustOff.toString(16)}) outside CRC range in ${blk.name}"
                }
                val target = cs.expected.inv() and 0xFFFF_FFFFL
                val current = calculateSweCrc32(out, startOff, endOff, cs.seed)
                if (current != target) {
                    overlapsForbidden(adjustOff, adjustOff + 3, forbiddenRanges)?.let { ov ->
                        throw ChecksumTableOverlapException(
                            "Refusing to modify MED17 SWE CRC32 dCSAdjust at 0x${adjustOff.toString(16)}: overlaps calibration table range 0x${ov.first.toString(16)}..0x${ov.last.toString(16)}"
                        )
                    }
                    val patch = solveSweCrc32Patch(out, startOff, endOff, adjustOff, cs.seed, target)
                        ?: throw IllegalArgumentException("GF(2) CRC32 solver found no solution for ${blk.name}")
                    writeU32Le(out, adjustOff, patch)
                    fixedCount++
                }
            }
        }

        // Mandatory full re-verification (fail closed if any layer did not converge).
        val after = verify(out)
        require(after.allValid) {
            "MED17 post-fix verification failed (${after.invalidBlocks}/${after.totalBlocks} blocks invalid)"
        }

        var modifiedBytes = 0
        for (i in bytes.indices) {
            if (bytes[i] != out[i]) modifiedBytes++
        }

        val cvnMatches = if (targetCvn != null) {
            after.cvnInfo?.cvn == targetCvn && cvnSolved
        } else {
            before.cvnInfo != null && after.cvnInfo?.cvn == before.cvnInfo.cvn
        }

        return Med17ChecksumFixResult(
            bytes = out,
            before = before,
            after = after,
            fixedBlocks = maxOf(fixedCount, before.invalidBlocks),
            bytesModified = modifiedBytes,
            cvnPreserved = cvnMatches,
        )
    }

    // ── Internal parsing & evaluation ────────────────────────────────────

    private data class RawCsStruct(
        val offset: Int,
        val csBlockId: Int,
        val csStart: Long,
        val csEnd: Long,
        val seed: Long,
        val expected: Long,
        val algorithm: Int,
    )

    private data class RawSweBlock(
        val binStart: Int,
        val binEnd: Int,
        val blockStartMem: Long,
        val blockEndMem: Long,
        val blockIdentifier: Long,
        val name: String,
        val size: Int,
        val swIdentifier: String,
        val checksumAdjust: Long,
        val headerChecksum: Long,
        val reserved: Boolean,
        val structures: List<RawCsStruct>,
    ) {
        val blockTypeId: Int get() = (blockIdentifier and 0xFFL).toInt()
    }

    private data class RawSum16Entry(
        val tableOffset: Int,
        val rangeStart: Int,
        val rangeEndInclusive: Int,
        val isSentinel: Boolean,
    )

    private data class RawCvnConfig(
        val configOffset: Int,
        val regions: List<CvnRegion>,
        val datasetStart: Int,
        val datasetWocsEndInclusive: Int,
    )

    private fun discoverRawSweBlocks(bytes: ByteArray): List<RawSweBlock> {
        val blocks = mutableListOf<RawSweBlock>()
        var pos = MAGIC_OFFSET_FROM_HEADER
        val limit = bytes.size - 8
        while (pos <= limit) {
            if (
                bytes[pos] == 0xFE.toByte() &&
                bytes[pos + 1] == 0xCA.toByte() &&
                bytes[pos + 2] == 0xDE.toByte() &&
                bytes[pos + 3] == 0xFA.toByte() &&
                bytes[pos + 4] == 0xFE.toByte() &&
                bytes[pos + 5] == 0xAF.toByte() &&
                bytes[pos + 6] == 0xFE.toByte() &&
                bytes[pos + 7] == 0xCA.toByte()
            ) {
                val hdr = pos - MAGIC_OFFSET_FROM_HEADER
                parseRawSweBlock(bytes, hdr)?.let(blocks::add)
            }
            pos++
        }
        blocks.sortBy { it.binStart }
        return blocks
    }

    private fun parseRawSweBlock(bytes: ByteArray, hdr: Int): RawSweBlock? {
        if (hdr < 0 || hdr + MIN_BLOCK_HEADER_BYTES > bytes.size) return null
        val typeId = bytes[hdr].toInt() and 0xFF
        val name = BLOCK_TYPE_NAMES[typeId] ?: return null
        if (bytes[hdr + 1].toInt() != 0 || bytes[hdr + 3].toInt() != 0) return null
        val blockClass = bytes[hdr + 15].toInt() and 0xFF
        if (blockClass != 0x80 && blockClass != 0xA0) return null

        val blockId = readU32Le(bytes, hdr)
        val sizeL = readU32Le(bytes, hdr + 4)
        if (sizeL < 0x40L || sizeL > bytes.size.toLong() || hdr.toLong() + sizeL > bytes.size.toLong()) return null
        val size = sizeL.toInt()

        val endMarkerOff = hdr + size - 4
        if (readU32Le(bytes, endMarkerOff) != BLOCK_END_MARKER) return null

        val blockEndField = readU32Le(bytes, hdr + 12)
        if (!isFlashAddr(blockEndField)) return null

        val numStructsL = readU32Le(bytes, hdr + 0x2C)
        if (numStructsL !in 1L..8L) return null
        val numStructs = numStructsL.toInt()

        val blockStartMem = ((blockEndField + 5L) - sizeL - 1L) and 0xFFFF_FFFFL
        if (!isFlashAddr(blockStartMem)) return null

        val structsEnd = hdr + 0x34 + numStructs * CHECKSUM_STRUCT_BYTES + 4
        if (structsEnd > bytes.size) return null

        val swId = buildString {
            for (i in 0 until 10) {
                val c = bytes[hdr + 26 + i].toInt() and 0xFF
                if (c in 0x20..0x7E) append(c.toChar())
            }
        }.trim()

        val csAdjust = readU32Le(bytes, hdr + 0x30)
        val structs = (0 until numStructs).map { idx ->
            val so = hdr + 0x34 + idx * CHECKSUM_STRUCT_BYTES
            RawCsStruct(
                offset = so,
                csBlockId = bytes[so].toInt() and 0xFF,
                csStart = readU32Le(bytes, so + 4),
                csEnd = readU32Le(bytes, so + 8),
                seed = readU32Le(bytes, so + 12),
                expected = readU32Le(bytes, so + 16),
                algorithm = readU16Le(bytes, so + 28) and 0xFF,
            )
        }
        val hdrChecksum = readU32Le(bytes, hdr + 0x34 + numStructs * CHECKSUM_STRUCT_BYTES)
        val reserved = hdrChecksum in BLANK_WORDS && csAdjust in BLANK_WORDS

        return RawSweBlock(
            binStart = hdr,
            binEnd = hdr + size - 1,
            blockStartMem = blockStartMem,
            blockEndMem = (blockEndField + 3L) and 0xFFFF_FFFFL,
            blockIdentifier = blockId,
            name = name,
            size = size,
            swIdentifier = swId,
            checksumAdjust = csAdjust,
            headerChecksum = hdrChecksum,
            reserved = reserved,
            structures = structs,
        )
    }

    private fun evaluate(bytes: ByteArray, rawBlocks: List<RawSweBlock>): Med17ChecksumReport {
        var unsupportedReason: String? = null
        val sweBlocks = rawBlocks.mapIndexed { idx, blk ->
            val evaluatedStructs = blk.structures.map { cs ->
                val startOff = memToFileInBlock(cs.csStart, blk)
                val endOff = memToFileInBlock(cs.csEnd, blk)
                val inBounds = startOff >= 0 && endOff < bytes.size && startOff < endOff
                val calc: Long? = if (blk.reserved) {
                    null
                } else if (!inBounds) {
                    if (unsupportedReason == null) {
                        unsupportedReason = "SWE checksum range 0x${cs.csStart.toString(16)}..0x${cs.csEnd.toString(16)} lies outside image"
                    }
                    null
                } else {
                    when (cs.algorithm) {
                        ALGO_CRC32 -> calculateSweCrc32(bytes, startOff, endOff, cs.seed)
                        ALGO_ADD32 -> calculateAdd32(bytes, startOff, endOff, cs.seed)
                        ALGO_ADD16 -> calculateAdd16(bytes, startOff, endOff, cs.seed)
                        else -> {
                            if (unsupportedReason == null) {
                                unsupportedReason = String.format(Locale.ROOT, "Unsupported SWE checksum algorithm 0x%02X in %s", cs.algorithm, blk.name)
                            }
                            null
                        }
                    }
                }
                SweChecksumStructure(
                    structOffset = cs.offset,
                    blockIndex = idx + 1,
                    blockName = blk.name,
                    algorithm = cs.algorithm,
                    rangeStart = startOff,
                    rangeEndInclusive = endOff,
                    seed = cs.seed,
                    expectedRaw = cs.expected,
                    calculated = calc,
                    reserved = blk.reserved,
                )
            }
            SweBlock(
                index = idx + 1,
                name = blk.name,
                blockIdentifier = blk.blockIdentifier,
                binStart = blk.binStart,
                binEnd = blk.binEnd,
                blockStartMem = blk.blockStartMem,
                blockEndMem = blk.blockEndMem,
                size = blk.size,
                swIdentifier = blk.swIdentifier,
                checksumAdjust = blk.checksumAdjust,
                headerChecksum = blk.headerChecksum,
                reserved = blk.reserved,
                structures = evaluatedStructs,
            )
        }

        val sum16Entries = discoverRawSum16Descriptors(bytes, rawBlocks).map { d ->
            val stored = readU32Le(bytes, d.tableOffset + 8)
            val comp = readU32Le(bytes, d.tableOffset + 12)
            val calc = if (d.isSentinel) MAGIC_EXPECTED else calculateSum16Le(bytes, d.rangeStart, d.rangeEndInclusive)
            Sum16Descriptor(
                tableOffset = d.tableOffset,
                rangeStart = d.rangeStart,
                rangeEndInclusive = d.rangeEndInclusive,
                stored = stored,
                storedComplement = comp,
                calculated = calc,
                isSentinel = d.isSentinel,
            )
        }

        val cvnInfo = discoverCvnConfig(bytes, rawBlocks)?.let { cfg ->
            CvnInfo(
                configOffset = cfg.configOffset,
                regions = cfg.regions,
                datasetStart = cfg.datasetStart,
                datasetWocsEndInclusive = cfg.datasetWocsEndInclusive,
                cvn = calculateCvn(bytes, cfg),
            )
        }

        val warnings = listOf(
            "SWE 128-byte RSA-1024 epilog signatures preserved; OBD flashing on TPROT 8/10+ ECUs requires a CBOOT-capable flasher (e.g. PCMflash Module 48)."
        )

        return Med17ChecksumReport(
            fileSize = bytes.size,
            isFullFlash = true,
            supported = unsupportedReason == null,
            unsupportedReason = unsupportedReason,
            sweBlocks = sweBlocks,
            sum16Descriptors = sum16Entries,
            cvnInfo = cvnInfo,
            warnings = warnings,
        )
    }

    private data class Sum16Candidate(
        val entry: RawSum16Entry,
        val c32: Long,
        val hasValidComplement: Boolean,
    )

    private fun discoverRawSum16Descriptors(bytes: ByteArray, blocks: List<RawSweBlock>): List<RawSum16Entry> {
        val all = mutableListOf<RawSum16Entry>()
        var off = 0
        val limit = bytes.size - 96
        while (off <= limit) {
            val first = parseSum16StructuralCandidate(bytes, off, blocks, prevEndInclusive = null)
            if (first != null) {
                val run = mutableListOf<Sum16Candidate>()
                var cur = off
                var prevEnd: Int? = null
                while (cur + 16 <= bytes.size) {
                    val parsed = parseSum16StructuralCandidate(bytes, cur, blocks, prevEnd) ?: break
                    // Accept an entry with a damaged complement word only if it is contiguous with the
                    // previous entry in the table, or is the leading entry followed immediately by a valid-complement entry.
                    if (!parsed.hasValidComplement) {
                        val contiguousWithPrev = prevEnd != null && parsed.entry.rangeStart == prevEnd + 1
                        val followedByContiguous = cur + 32 <= bytes.size &&
                            parseSum16StructuralCandidate(bytes, cur + 16, blocks, parsed.entry.rangeEndInclusive)
                                ?.let { next -> next.hasValidComplement && next.entry.rangeStart == parsed.entry.rangeEndInclusive + 1 } == true
                        // Leading SWE-header sum16LE descriptor (e.g. Dataset #0 Entry 0 covering 0x380034..0x38007B
                        // ahead of self-covering Entry 1 at 0x3822EC..0x38FFFF and Entry 2 at 0x390000..0x39FFFF)
                        val leadingHeaderEntry = prevEnd == null && cur + 48 <= bytes.size && run {
                            val e1 = parseSum16StructuralCandidate(bytes, cur + 16, blocks, parsed.entry.rangeEndInclusive)
                                ?: return@run false
                            val e2 = parseSum16StructuralCandidate(bytes, cur + 32, blocks, e1.entry.rangeEndInclusive)
                                ?: return@run false
                            e1.hasValidComplement &&
                                e2.hasValidComplement &&
                                parsed.entry.rangeEndInclusive < e1.entry.rangeStart &&
                                e2.entry.rangeStart == e1.entry.rangeEndInclusive + 1
                        }
                        if (!contiguousWithPrev && !followedByContiguous && !leadingHeaderEntry) break
                    }
                    run += parsed
                    prevEnd = parsed.entry.rangeEndInclusive
                    cur += 16
                }
                while (run.isNotEmpty() && !run.last().hasValidComplement &&
                    (run.size < 2 || run.last().entry.rangeStart != run[run.size - 2].entry.rangeEndInclusive + 1)
                ) {
                    run.removeAt(run.lastIndex)
                    cur -= 16
                }
                val validComplements = run.count { it.hasValidComplement }
                if (
                    run.size >= 6 &&
                    validComplements >= 4 &&
                    run.any { it.hasValidComplement && it.c32 != 0L && it.c32 != MAGIC_EXPECTED }
                ) {
                    all += run.map { it.entry }
                    off = cur
                    continue
                }
            }
            off += 4
        }
        return all
    }

    private fun parseSum16StructuralCandidate(
        bytes: ByteArray,
        offset: Int,
        blocks: List<RawSweBlock>,
        prevEndInclusive: Int?,
    ): Sum16Candidate? {
        val sMem = readU32Le(bytes, offset)
        val eMem = readU32Le(bytes, offset + 4)
        if (!isFlashAddr(sMem) || !isFlashAddr(eMem)) return null
        val fs = flashAddrToFileOffset(sMem, blocks, bytes.size) ?: return null
        val fe = flashAddrToFileOffset(eMem, blocks, bytes.size) ?: return null
        if (fs >= fe || (fe - fs + 1) < 64) return null
        val c32 = readU32Le(bytes, offset + 8)
        val ic32 = readU32Le(bytes, offset + 12)
        val hasValidComplement = ((c32 xor ic32) and 0xFFFF_FFFFL) == 0xFFFF_FFFFL
        val isSentinel = hasValidComplement && c32 == MAGIC_EXPECTED
        if (!isSentinel && ((fe - fs + 1) and 1) != 0) return null
        if (!hasValidComplement && prevEndInclusive != null && fs < prevEndInclusive) return null
        return Sum16Candidate(
            entry = RawSum16Entry(
                tableOffset = offset,
                rangeStart = fs,
                rangeEndInclusive = fe,
                isSentinel = isSentinel,
            ),
            c32 = c32,
            hasValidComplement = hasValidComplement,
        )
    }

    private fun discoverCvnConfig(bytes: ByteArray, blocks: List<RawSweBlock>): RawCvnConfig? {
        val dsBlock = blocks.firstOrNull { it.blockTypeId == 0x60 } ?: return null
        val dsStartCanon = flashCanonical(dsBlock.blockStartMem)
        val dsEndCanon = flashCanonical(dsBlock.blockEndMem)

        var off = 0
        val limit = bytes.size - 16
        while (off <= limit) {
            val val1 = readU32Le(bytes, off + 4)
            if (isFlashAddr(val1) && flashCanonical(val1) == dsStartCanon) {
                val ptr = readU32Le(bytes, off)
                val val2 = readU32Le(bytes, off + 8)
                val count = readU32Le(bytes, off + 12)
                val val2Canon = flashCanonical(val2)
                if (isFlashAddr(ptr) && isFlashAddr(val2) && val2Canon in (dsStartCanon + 1)..dsEndCanon && count in 1L..4L) {
                    val cfgOff = flashAddrToFileOffset(ptr, blocks, bytes.size)
                    if (cfgOff != null && cfgOff + 4 <= bytes.size) {
                        val memsecPtr = readU32Le(bytes, cfgOff)
                        val memsecOff = if (isFlashAddr(memsecPtr)) flashAddrToFileOffset(memsecPtr, blocks, bytes.size) else null
                        if (memsecOff != null && memsecOff + 32 <= bytes.size) {
                            val regions = mutableListOf<CvnRegion>()
                            var allInFile = true
                            for (i in 0 until 4) {
                                val secStart = readU32Le(bytes, memsecOff + i * 8)
                                val secEnd = readU32Le(bytes, memsecOff + i * 8 + 4)
                                if (isFlashAddr(secStart) && isFlashAddr(secEnd) && flashCanonical(secEnd) > flashCanonical(secStart)) {
                                    val fs = flashAddrToFileOffset(secStart, blocks, bytes.size)
                                    val fe = flashAddrToFileOffset(secEnd, blocks, bytes.size)
                                    if (fs == null || fe == null || fs > fe) {
                                        allInFile = false
                                        break
                                    }
                                    regions += CvnRegion(fs, fe)
                                } else {
                                    break
                                }
                            }
                            val dsFs = flashAddrToFileOffset(val1, blocks, bytes.size)
                            val dsFe = flashAddrToFileOffset(val2, blocks, bytes.size)
                            if (allInFile && regions.isNotEmpty() && dsFs != null && dsFe != null && dsFs < dsFe) {
                                regions += CvnRegion(dsFs, dsFe)
                                return RawCvnConfig(
                                    configOffset = off,
                                    regions = regions,
                                    datasetStart = dsFs,
                                    datasetWocsEndInclusive = dsFe,
                                )
                            }
                        }
                    }
                }
            }
            off += 4
        }
        return null
    }

    private fun findErasedCvnPairSlot(
        working: ByteArray,
        reference: ByteArray,
        cvnCfg: RawCvnConfig,
        sum16Descriptors: List<RawSum16Entry>,
        forbiddenRanges: List<IntRange>,
    ): Int? {
        val tailWindow = trailingCvnSlotWindow(working, cvnCfg.datasetStart, cvnCfg.datasetWocsEndInclusive)
            ?: return null
        val topSlot = tailWindow.last - 7
        val minBound = tailWindow.first

        fun isEligibleSlot(slot: Int, requireActiveComplement: Boolean): Boolean {
            if (slot + 8 > working.size || slot + 8 > reference.size) return false
            if (overlapsForbidden(slot, slot + 7, forbiddenRanges) != null) return false
            val insideOneCvnRegion = cvnCfg.regions.any { slot >= it.fileStart && (slot + 7) <= it.fileEndInclusive }
            if (!insideOneCvnRegion) return false
            val sum16Clean = sum16Descriptors.all { d ->
                d.isSentinel ||
                    (slot + 7 < d.rangeStart || slot > d.rangeEndInclusive) ||
                    (slot >= d.rangeStart && slot + 7 <= d.rangeEndInclusive)
            }
            if (!sum16Clean) return false

            val ref0 = readU32Le(reference, slot)
            val ref1 = readU32Le(reference, slot + 4)
            val cur0 = readU32Le(working, slot)
            val cur1 = readU32Le(working, slot + 4)
            val refErased = ref0 in ERASED_DWORDS && ref1 in ERASED_DWORDS
            val refComplement = ((ref0 xor ref1) and 0xFFFF_FFFFL) == 0xFFFF_FFFFL
            val curComplement = ((cur0 xor cur1) and 0xFFFF_FFFFL) == 0xFFFF_FFFFL
            return if (requireActiveComplement) {
                // Reuse an already-active (x, ~x) CVN compensation slot written by a prior edit
                // (excluding stock 0x00000000/0x00000000 or 0xFFFFFFFF/0xFFFFFFFF pairs, which have xor == 0).
                curComplement && ((cur0 == ref0 && cur1 == ref1 && refComplement) || refErased)
            } else {
                refErased && cur0 == ref0 && cur1 == ref1
            }
        }

        // First reuse any already-active (x, ~x) CVN pair in the trailing window so 1..N sequential
        // map writes always update the exact same 8-byte slot in place without consuming additional bytes.
        var slot = topSlot
        while (slot >= minBound) {
            if (isEligibleSlot(slot, requireActiveComplement = true)) return slot
            slot -= 8
        }
        // Otherwise (first edit on a clean stock BIN), allocate the top-most erased 8-byte slot.
        slot = topSlot
        while (slot >= minBound) {
            if (isEligibleSlot(slot, requireActiveComplement = false)) return slot
            slot -= 8
        }
        return null
    }

    // ── Checksum & GF(2) algorithms ──────────────────────────────────────

    fun calculateSweCrc32(bytes: ByteArray, start: Int, endInclusive: Int, seed: Long): Long {
        var crc = seed.toInt()
        var pos = start
        while (pos + 3 <= endInclusive) {
            crc = CRC32_TABLE[(crc xor (bytes[pos].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
            crc = CRC32_TABLE[(crc xor (bytes[pos + 1].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
            crc = CRC32_TABLE[(crc xor (bytes[pos + 2].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
            crc = CRC32_TABLE[(crc xor (bytes[pos + 3].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
            pos += 4
        }
        return crc.toLong() and 0xFFFF_FFFFL
    }

    fun calculateAdd32(bytes: ByteArray, start: Int, endInclusive: Int, seed: Long): Long {
        var sum = seed and 0xFFFF_FFFFL
        var pos = start
        while (pos + 3 <= endInclusive) {
            sum = (sum + readU32Le(bytes, pos)) and 0xFFFF_FFFFL
            pos += 4
        }
        return sum
    }

    /**
     * Bosch `SB_ADD16_ALGO_E` (`0x10`): sums 16-bit LE words into a 32-bit accumulator, except
     * the final 16-bit word is shifted left by 16 bits so the last 32-bit dword contributes its
     * exact 32-bit integer value (`lo16 + (hi16 << 16)`).
     */
    fun calculateAdd16(bytes: ByteArray, start: Int, endInclusive: Int, seed: Long): Long {
        var sum = seed and 0xFFFF_FFFFL
        var pos = start
        while (pos <= endInclusive - 2) {
            sum = (sum + readU16Le(bytes, pos).toLong()) and 0xFFFF_FFFFL
            pos += 2
        }
        val finalWord = readU16Le(bytes, pos).toLong()
        return (sum + (finalWord shl 16)) and 0xFFFF_FFFFL
    }

    fun calculateSum16Le(bytes: ByteArray, start: Int, endInclusive: Int): Long {
        var sum = 0L
        var pos = start
        while (pos + 1 <= endInclusive) {
            sum = (sum + readU16Le(bytes, pos).toLong()) and 0xFFFF_FFFFL
            pos += 2
        }
        return sum
    }

    private fun calculateCvn(bytes: ByteArray, cfg: RawCvnConfig): Long {
        var crc = -1 // 0xFFFFFFFF
        for (reg in cfg.regions) {
            if (reg.fileStart < 0 || reg.fileEndInclusive >= bytes.size) continue
            var pos = reg.fileStart
            while (pos + 3 <= reg.fileEndInclusive) {
                crc = CRC32_TABLE[(crc xor (bytes[pos].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
                crc = CRC32_TABLE[(crc xor (bytes[pos + 1].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
                crc = CRC32_TABLE[(crc xor (bytes[pos + 2].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
                crc = CRC32_TABLE[(crc xor (bytes[pos + 3].toInt() and 0xFF)) and 0xFF] xor (crc ushr 8)
                pos += 4
            }
        }
        return (crc.inv()).toLong() and 0xFFFF_FFFFL
    }

    private fun processDwordTable(crcIn: Int, dword: Int): Int {
        var crc = crcIn
        crc = CRC32_TABLE[(crc xor (dword and 0xFF)) and 0xFF] xor (crc ushr 8)
        crc = CRC32_TABLE[(crc xor ((dword ushr 8) and 0xFF)) and 0xFF] xor (crc ushr 8)
        crc = CRC32_TABLE[(crc xor ((dword ushr 16) and 0xFF)) and 0xFF] xor (crc ushr 8)
        crc = CRC32_TABLE[(crc xor ((dword ushr 24) and 0xFF)) and 0xFF] xor (crc ushr 8)
        return crc
    }

    /**
     * Solves for the 32-bit `dCSAdjust` dword at [patchOffset] that drives [calculateSweCrc32]
     * over `[startOffset..endInclusive]` from [seed] to [targetCrc] using O(N + log(N)*32^3)
     * GF(2) linear propagation + Gaussian elimination.
     */
    private fun solveSweCrc32Patch(
        bytes: ByteArray,
        startOffset: Int,
        endInclusive: Int,
        patchOffset: Int,
        seed: Long,
        targetCrc: Long,
    ): Long? {
        if (patchOffset < startOffset || patchOffset + 3 > endInclusive) return null
        val saved = readU32Le(bytes, patchOffset)
        writeU32Le(bytes, patchOffset, 0L)
        val crcWithZero = calculateSweCrc32(bytes, startOffset, endInclusive, seed).toInt()
        writeU32Le(bytes, patchOffset, saved)

        val crcBeforePatch = if (patchOffset > startOffset) {
            calculateSweCrc32(bytes, startOffset, patchOffset - 1, seed).toInt()
        } else {
            seed.toInt()
        }
        val baselineLocal = processDwordTable(crcBeforePatch, 0)
        val localEffects = IntArray(32) { bit ->
            processDwordTable(crcBeforePatch, 1 shl bit) xor baselineLocal
        }

        var bytesAfter = 0
        var pos = patchOffset + 4
        while (pos + 3 <= endInclusive) {
            bytesAfter += 4
            pos += 4
        }

        val prop = gf2StepMatrixPow(bytesAfter)
        val finalEffects = IntArray(32) { bit -> gf2Apply(prop, localEffects[bit]) }
        val rows = IntArray(32) { outBit ->
            var row = 0
            for (inBit in 0 until 32) {
                if (((finalEffects[inBit] ushr outBit) and 1) != 0) {
                    row = row or (1 shl inBit)
                }
            }
            row
        }
        val sol = gf2GaussSolve(rows, targetCrc.toInt() xor crcWithZero) ?: return null
        return sol.toLong() and 0xFFFF_FFFFL
    }

    /**
     * Solves for `x` in the 8-byte complement pair `(x, ~x)` at `[slot..slot+7]` such that
     * Mode 09 CVN equals [targetCvn], preserving the 16-bit word sum `0x0001FFFE` identically.
     */
    private fun solveCvnComplementPair(
        bytes: ByteArray,
        cfg: RawCvnConfig,
        targetCvn: Long,
        slot: Int,
    ): Boolean {
        val regIdx = cfg.regions.indexOfFirst { slot >= it.fileStart && (slot + 7) <= it.fileEndInclusive }
        if (regIdx < 0) return false

        writeU32Le(bytes, slot, 0L)
        writeU32Le(bytes, slot + 4, 0xFFFF_FFFFL)
        val cvnBase = calculateCvn(bytes, cfg).toInt()

        var crcPre = -1
        for (i in 0 until regIdx) {
            val r = cfg.regions[i]
            var pos = r.fileStart
            while (pos + 3 <= r.fileEndInclusive) {
                crcPre = processDwordTable(crcPre, readU32Le(bytes, pos).toInt())
                pos += 4
            }
        }
        val targetReg = cfg.regions[regIdx]
        var pos = targetReg.fileStart
        while (pos < slot) {
            crcPre = processDwordTable(crcPre, readU32Le(bytes, pos).toInt())
            pos += 4
        }

        val baseAfterPair = processDwordTable(processDwordTable(crcPre, 0), -1)
        val localEffects = IntArray(32) { bit ->
            val x = 1 shl bit
            processDwordTable(processDwordTable(crcPre, x), x.inv()) xor baseAfterPair
        }

        var bytesAfter = 0
        pos = slot + 8
        while (pos + 3 <= targetReg.fileEndInclusive) {
            bytesAfter += 4
            pos += 4
        }
        for (i in (regIdx + 1) until cfg.regions.size) {
            val r = cfg.regions[i]
            var p2 = r.fileStart
            while (p2 + 3 <= r.fileEndInclusive) {
                bytesAfter += 4
                p2 += 4
            }
        }

        val prop = gf2StepMatrixPow(bytesAfter)
        // Final xor 0xFFFFFFFF in calculateCvn cancels in targetCvn xor cvnBase.
        val finalEffects = IntArray(32) { bit -> gf2Apply(prop, localEffects[bit]) }
        val rows = IntArray(32) { outBit ->
            var row = 0
            for (inBit in 0 until 32) {
                if (((finalEffects[inBit] ushr outBit) and 1) != 0) {
                    row = row or (1 shl inBit)
                }
            }
            row
        }
        val xSol = gf2GaussSolve(rows, targetCvn.toInt() xor cvnBase) ?: return false
        val xU32 = xSol.toLong() and 0xFFFF_FFFFL
        writeU32Le(bytes, slot, xU32)
        writeU32Le(bytes, slot + 4, xU32.inv() and 0xFFFF_FFFFL)
        return calculateCvn(bytes, cfg) == targetCvn
    }

    private val GF2_STEP_MATRIX: IntArray = IntArray(32) { i ->
        val d = 1 shl i
        CRC32_TABLE[d and 0xFF] xor (d ushr 8)
    }

    private fun gf2Mult(a: IntArray, b: IntArray): IntArray = IntArray(32) { i ->
        var row = 0
        val ai = a[i]
        for (j in 0 until 32) {
            var bit = 0
            for (k in 0 until 32) {
                if (((ai ushr k) and 1) != 0 && ((b[k] ushr j) and 1) != 0) {
                    bit = bit xor 1
                }
            }
            if (bit != 0) row = row or (1 shl j)
        }
        row
    }

    private fun gf2StepMatrixPow(steps: Int): IntArray {
        var result = IntArray(32) { 1 shl it }
        if (steps <= 0) return result
        var base = GF2_STEP_MATRIX.copyOf()
        var n = steps
        while (n > 0) {
            if ((n and 1) != 0) result = gf2Mult(result, base)
            base = gf2Mult(base, base)
            n = n ushr 1
        }
        return result
    }

    private fun gf2Apply(matrix: IntArray, vec: Int): Int {
        var out = 0
        for (outBit in 0 until 32) {
            var v = 0
            for (inBit in 0 until 32) {
                if (((matrix[inBit] ushr outBit) and 1) != 0 && ((vec ushr inBit) and 1) != 0) {
                    v = v xor 1
                }
            }
            if (v != 0) out = out or (1 shl outBit)
        }
        return out
    }

    private fun gf2GaussSolve(matrixRows: IntArray, target: Int): Int? {
        val rows = matrixRows.copyOf()
        val rhs = IntArray(32) { (target ushr it) and 1 }

        for (col in 0 until 32) {
            var pivot = -1
            for (r in col until 32) {
                if (((rows[r] ushr col) and 1) != 0) {
                    pivot = r
                    break
                }
            }
            if (pivot < 0) continue
            if (pivot != col) {
                val tmpR = rows[col]; rows[col] = rows[pivot]; rows[pivot] = tmpR
                val tmpB = rhs[col]; rhs[col] = rhs[pivot]; rhs[pivot] = tmpB
            }
            for (r in 0 until 32) {
                if (r != col && ((rows[r] ushr col) and 1) != 0) {
                    rows[r] = rows[r] xor rows[col]
                    rhs[r] = rhs[r] xor rhs[col]
                }
            }
        }

        var solution = 0
        for (r in 0 until 32) {
            val rowMask = rows[r]
            val b = rhs[r]
            if (rowMask == 0) {
                if (b != 0) return null
                continue
            }
            val leadCol = Integer.numberOfTrailingZeros(rowMask)
            if (b != 0) {
                solution = solution or (1 shl leadCol)
            }
        }
        return solution
    }

    // ── Address & byte helpers ───────────────────────────────────────────

    private fun isFlashAddr(addr: Long): Boolean {
        val seg = (addr ushr 28) and 0xFL
        return seg == 0x8L || seg == 0xAL
    }

    private fun flashCanonical(addr: Long): Long =
        CANONICAL_FLASH_BASE or (addr and FLASH_SEGMENT_MASK)

    private fun memToFileInBlock(memAddr: Long, block: RawSweBlock): Int =
        ((flashCanonical(memAddr) - flashCanonical(block.blockStartMem)) + block.binStart.toLong()).toInt()

    private fun flashAddrToFileOffset(memAddr: Long, blocks: List<RawSweBlock>, imageSize: Int): Int? {
        if (!isFlashAddr(memAddr) || blocks.isEmpty()) return null
        val canon = flashCanonical(memAddr)
        for (b in blocks) {
            val bStart = flashCanonical(b.blockStartMem)
            val bEnd = flashCanonical(b.blockEndMem)
            if (canon in bStart..bEnd) {
                val off = (canon - bStart) + b.binStart.toLong()
                return if (off in 0L until imageSize.toLong()) off.toInt() else null
            }
        }
        val anchor = blocks.first()
        val fallback = (canon - flashCanonical(anchor.blockStartMem)) + anchor.binStart.toLong()
        return if (fallback in 0L until imageSize.toLong()) fallback.toInt() else null
    }

    private fun readU16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(buf: ByteArray, offset: Int): Long =
        (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)

    private fun writeU32Le(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }
}
