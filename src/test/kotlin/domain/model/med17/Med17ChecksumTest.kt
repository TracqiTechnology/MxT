package domain.model.med17

import agent.MxTAgentEngine
import cli.runCli
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ui.screens.med17.BinaryDiffHelper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.Locale
import java.util.zip.CRC32

class Med17ChecksumTest {

    companion object {
        private fun writeU16Le(buf: ByteArray, off: Int, v: Int) {
            buf[off] = (v and 0xFF).toByte()
            buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
        }

        private fun writeU32Le(buf: ByteArray, off: Int, v: Long) {
            buf[off] = (v and 0xFFL).toByte()
            buf[off + 1] = ((v ushr 8) and 0xFFL).toByte()
            buf[off + 2] = ((v ushr 16) and 0xFFL).toByte()
            buf[off + 3] = ((v ushr 24) and 0xFFL).toByte()
        }

        internal fun readU32Le(buf: ByteArray, off: Int): Long =
            (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24)

        /**
         * Constructs a synthetic 2 MB (`0x200000`) Bosch TriCore MED17 full-flash image containing:
         * - `ASW #0` (`0x020000..0x0FFFFF`): `CRC32` + `ADD32` + 128-byte non-zero RSA-1024 epilog signature
         * - `Dataset #0` (`0x180000..0x1FBFFF`): `CRC32` + `ADD16` + 128-byte non-zero RSA-1024 epilog signature
         * - 8-entry `sum16LE` descriptor table at `0x182000` (including a self-covering descriptor & `0xCAFEAFFE` sentinel)
         * - 2-region Mode 09 CVN table (`0x020000..0x0FFF6F` + `0x180000..0x1FBF6F`) with trailing erased `0x00000000` words.
         */
        internal fun buildSyntheticFullFlashMed17(): ByteArray {
            val size = Med17Checksum.MIN_FULL_FLASH_BYTES // 2 MB
            val buf = ByteArray(size) { idx ->
                if (idx in 0x1FBF00..0x1FBF6F) 0x00 else ((idx * 31 + 17) and 0xFF).toByte()
            }

            fun installSweBlock(
                hdr: Int,
                blockSize: Int,
                typeId: Int,
                blockClass: Int,
                swId: String,
                structs: List<Triple<Long, Long, Int>>,
            ) {
                val memBase = if (blockClass == 0xA0) 0xA000_0000L else 0x8000_0000L
                val blockEndField = memBase + (hdr + blockSize - 4).toLong()
                writeU32Le(buf, hdr, typeId.toLong())
                writeU32Le(buf, hdr + 4, blockSize.toLong())
                writeU32Le(buf, hdr + 8, 0L)
                writeU32Le(buf, hdr + 12, blockEndField)
                val swBytes = swId.padEnd(10, ' ').toByteArray(Charsets.US_ASCII)
                swBytes.copyInto(buf, hdr + 26, 0, 10)
                writeU32Le(buf, hdr + 0x2C, structs.size.toLong())
                writeU32Le(buf, hdr + 0x30, 0x1234_5678L)
                structs.forEachIndexed { idx, (csStart, csEnd, algo) ->
                    val so = hdr + 0x34 + idx * 32
                    buf[so] = typeId.toByte()
                    writeU32Le(buf, so + 4, csStart)
                    writeU32Le(buf, so + 8, csEnd)
                    writeU32Le(buf, so + 12, 0xFADE_CAFEL)
                    writeU32Le(buf, so + 16, 0xCAFE_AFFEL)
                    writeU32Le(buf, so + 20, 0L)
                    writeU32Le(buf, so + 24, 0L)
                    writeU16Le(buf, so + 28, algo)
                }
                writeU32Le(buf, hdr + 0x34 + structs.size * 32, 0x1122_3344L)
                val blockEnd = hdr + blockSize - 1
                val adjustOff = blockEnd - 7
                val sigStart = adjustOff - 128
                for (i in 0 until 128) {
                    buf[sigStart + i] = ((0xA5 xor (i * 7 + typeId)) and 0xFF).toByte()
                }
                writeU32Le(buf, adjustOff, 0L)
                writeU32Le(buf, hdr + blockSize - 4, 0xDEAD_BEEFL)
            }

            installSweBlock(
                hdr = 0x020000,
                blockSize = 0x0E0000,
                typeId = 0x40,
                blockClass = 0x80,
                swId = "4G0906014C",
                structs = listOf(
                    Triple(0x8002_0000L, 0x800F_FFFBL, Med17Checksum.ALGO_CRC32),
                    Triple(0x8002_2000L, 0x8002_3FFFL, Med17Checksum.ALGO_ADD32),
                ),
            )
            installSweBlock(
                hdr = 0x180000,
                blockSize = 0x07C000,
                typeId = 0x60,
                blockClass = 0x80,
                swId = "0009      ",
                structs = listOf(
                    Triple(0x8018_0000L, 0x801F_BFFBL, Med17Checksum.ALGO_CRC32),
                    Triple(0x8018_2400L, 0x8018_33FFL, Med17Checksum.ALGO_ADD16),
                ),
            )

            val sum16TableOff = 0x182000
            val ranges = listOf(
                0x8018_0034L to 0x8018_007BL, // Leading non-contiguous SWE-header entry (matches real 4G0906014C Dataset #0 Entry 0)
                0x8018_2000L to 0x8018_FFFFL, // Self-covering entry 1
                0x8019_0000L to 0x8019_FFFFL,
                0x801A_0000L to 0x801A_FFFFL,
                0x801B_0000L to 0x801B_FFFFL,
                0x801C_0000L to 0x801C_FFFFL,
                0x801D_0000L to 0x801D_FFFFL,
                0x801E_0000L to 0x801F_BF6FL,
            )
            ranges.forEachIndexed { i, (s, e) ->
                val off = sum16TableOff + i * 16
                writeU32Le(buf, off, s)
                writeU32Le(buf, off + 4, e)
                writeU32Le(buf, off + 8, 0x0000_1234L)
                writeU32Le(buf, off + 12, 0x0000_1234L.inv() and 0xFFFF_FFFFL)
            }
            val sentOff = sum16TableOff + ranges.size * 16
            writeU32Le(buf, sentOff, 0x8018_2400L)
            writeU32Le(buf, sentOff + 4, 0x8018_33FFL)
            writeU32Le(buf, sentOff + 8, 0xCAFE_AFFEL)
            writeU32Le(buf, sentOff + 12, 0xCAFE_AFFEL.inv() and 0xFFFF_FFFFL)
            writeU32Le(buf, sentOff + 16, 0xFFFF_FFFFL)
            writeU32Le(buf, sentOff + 20, 0xFFFF_FFFFL)
            writeU32Le(buf, sentOff + 24, 0xFFFF_FFFFL)
            writeU32Le(buf, sentOff + 28, 0xFFFF_FFFFL)

            val memsecTableOff = 0x030000
            writeU32Le(buf, memsecTableOff, 0x8002_0000L)
            writeU32Le(buf, memsecTableOff + 4, 0x800F_FF6FL)
            writeU32Le(buf, memsecTableOff + 8, 0L)

            val ptrHolderOff = 0x030040
            writeU32Le(buf, ptrHolderOff, 0x8000_0000L + memsecTableOff)

            val cvnCfgOff = 0x030080
            writeU32Le(buf, cvnCfgOff, 0x8000_0000L + ptrHolderOff)
            writeU32Le(buf, cvnCfgOff + 4, 0x8018_0000L)
            writeU32Le(buf, cvnCfgOff + 8, 0x801F_BF6FL)
            writeU32Le(buf, cvnCfgOff + 12, 1L)

            return Med17Checksum.fix(buf, preserveCvn = false).bytes
        }
    }

    /** Independent bit-by-bit reference oracle for Bosch `SB_CRC32_ALGO_E` (poly `0xEDB88320`). */
    private fun bitwiseSweCrc32Oracle(buf: ByteArray, start: Int, endInclusive: Int, seed: Long): Long {
        var crc = seed.toInt()
        var pos = start
        while (pos + 3 <= endInclusive) {
            var dword = readU32Le(buf, pos).toInt()
            pos += 4
            repeat(32) {
                val x = dword xor crc
                dword = dword ushr 1
                crc = if ((x and 1) != 0) (crc ushr 1) xor 0xEDB8_8320.toInt() else (crc ushr 1)
            }
        }
        return crc.toLong() and 0xFFFF_FFFFL
    }

    private fun scalarTableDef(name: String, address: Int): TableDefinition =
        TableDefinition(
            tableName = name,
            tableDescription = "$name scalar",
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z",
                type = 0,
                address = address,
                indexCount = 1,
                sizeBits = 16,
                rowCount = 1,
                columnCount = 1,
                unit = "ms/%",
                equation = "X * 0.0001",
                varId = "X",
                axisValues = emptyList(),
                lsbFirst = true,
            ),
        )

    /** Independent IEEE 802.3 Mode 09 CVN oracle via JDK [CRC32] (never calling [Med17Checksum]). */
    internal fun zipCrc32CvnOracle(buf: ByteArray, regions: List<Pair<Int, Int>>): String {
        val crc = CRC32()
        for ((start, endIncl) in regions) {
            val alignedLen = ((endIncl - start + 1) / 4) * 4
            crc.update(buf, start, alignedLen)
        }
        return String.format(Locale.ROOT, "%08X", crc.value and 0xFFFF_FFFFL)
    }

    @Test
    fun `table-driven SWE CRC32 ADD32 ADD16 and sum16LE match hand-derived and bitwise independent oracles`() {
        val sample = ByteArray(1024) { ((it * 73 + 9) and 0xFF).toByte() }
        val expectedCrc = bitwiseSweCrc32Oracle(sample, 16, 1007, 0xFADE_CAFEL)
        val actualCrc = Med17Checksum.calculateSweCrc32(sample, 16, 1007, 0xFADE_CAFEL)
        assertEquals(expectedCrc, actualCrc)

        // Two LE u32 dwords: 0x04030201 and 0x40302010 (four LE u16 words: 0x0201, 0x0403, 0x2010, 0x4030)
        val eight = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x10, 0x20, 0x30, 0x40)
        // ADD32: (0xFADECAFE + 0x04030201 + 0x40302010) mod 2^32 = 0x3F11ED0F
        assertEquals(0x3F11_ED0FL, Med17Checksum.calculateAdd32(eight, 0, 7, 0xFADE_CAFEL))
        // ADD16 (SB_ADD16_ALGO_E): (0xFADECAFE + 0x0201 + 0x0403 + 0x2010 + (0x4030 << 16)) mod 2^32 = 0x3B0EF112
        assertEquals(0x3B0E_F112L, Med17Checksum.calculateAdd16(eight, 0, 7, 0xFADE_CAFEL))
        // sum16LE: 0x0201 + 0x0403 + 0x2010 + 0x4030 = 0x00006644
        assertEquals(0x0000_6644L, Med17Checksum.calculateSum16Le(eight, 0, 7))
    }

    @Test
    fun `BinWriter updates SWE ADD16 ADD32 CRC32 sum16LE reuses single CVN slot across 15 writes and preserves 128-byte RSA signatures`(@TempDir tmpDir: File) {
        val stockBytes = buildSyntheticFullFlashMed17()
        val expectedStockCvn = zipCrc32CvnOracle(
            stockBytes,
            listOf(0x020000 to 0x0FFF6F, 0x180000 to 0x1FBF6F),
        )
        val initialReport = Med17Checksum.verify(stockBytes)
        assertTrue(initialReport.allValid)
        assertEquals(4, initialReport.sweStructures.size)
        assertEquals(8, initialReport.checkableSum16Descriptors.size)
        assertEquals(expectedStockCvn, initialReport.cvnHex, "Reported CVN must match independent java.util.zip.CRC32 oracle")
        val stockCvn = expectedStockCvn

        // Proves CVN genuinely depends on Dataset #0 when preserveCvn = false
        val dirtyNoPreserve = stockBytes.copyOf().also { it[0x1A4000] = (it[0x1A4000].toInt() xor 0x7F).toByte() }
        val unpreserved = Med17Checksum.fix(dirtyNoPreserve, preserveCvn = false)
        assertFalse(unpreserved.cvnPreserved)
        assertNotEquals(stockCvn, unpreserved.after.cvnHex)

        val stockSigs = initialReport.sweBlocks.map { blk ->
            stockBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
        }

        // Define two edited scalars plus an untouched zero-valued scalar right below the trailing CVN window (0x1FBEF0)
        val krkateDef = scalarTableDef("KRKATE", 0x182500)
        val boostDef = scalarTableDef("PVDSRXABS", 0x1A4000)
        val zeroTableBelowTail = scalarTableDef("ZERO_CAL_BELOW_TAIL", 0x1FBEF0)
        stockBytes[0x1FBEF0] = 0
        stockBytes[0x1FBEF1] = 0
        val cleanStockBytes = Med17Checksum.fix(stockBytes, preserveCvn = false).bytes
        val cleanStockCvn = zipCrc32CvnOracle(cleanStockBytes, listOf(0x020000 to 0x0FFF6F, 0x180000 to 0x1FBF6F))

        val stockFile = File(tmpDir, "stock.bin").also { it.writeBytes(cleanStockBytes) }
        val workFile = File(tmpDir, "work.bin").also { it.writeBytes(cleanStockBytes) }

        val parsedKrkate = BinParser.parseToList(ByteArrayInputStream(cleanStockBytes), listOf(krkateDef)).single().second

        // 1. Identity no-op write must leave every byte untouched
        val noopStatus = BinWriter.writeBatch(workFile, listOf(krkateDef to Map3d(parsedKrkate)))
        assertEquals(BinWriter.ChecksumWriteStatus.NotApplicable, noopStatus)
        assertArrayEquals(cleanStockBytes, workFile.readBytes())

        // 2. Run 15 sequential calibration writes: must reuse single 8-byte CVN slot 0x1FBF60..0x1FBF67
        // without creeping downward or corrupting zeroTableBelowTail at 0x1FBEF0!
        for (step in 1..15) {
            val newKrkate = Map3d(arrayOf(), arrayOf(), arrayOf(arrayOf(0.0250 + step * 0.0005)))
            val newBoost = Map3d(arrayOf(), arrayOf(), arrayOf(arrayOf(2.1000 + step * 0.0200)))
            val writeStatus = BinWriter.writeBatch(
                workFile,
                listOf(krkateDef to newKrkate, boostDef to newBoost),
                knownDefinitions = listOf(krkateDef, boostDef, zeroTableBelowTail),
            )
            assertTrue(writeStatus is BinWriter.ChecksumWriteStatus.Updated, "Step $step expected Updated, got $writeStatus")
        }

        val afterBytes = workFile.readBytes()
        val afterReport = Med17Checksum.verify(afterBytes)
        assertTrue(afterReport.allValid)
        assertEquals(cleanStockCvn, afterReport.cvnHex)
        assertEquals(cleanStockCvn, zipCrc32CvnOracle(afterBytes, listOf(0x020000 to 0x0FFF6F, 0x180000 to 0x1FBF6F)))

        // Zero-valued map cell at 0x1FBEF0 and erased bytes 0x1FBF00..0x1FBF5F must remain untouched (0x00)!
        assertEquals(0, afterBytes[0x1FBEF0].toInt())
        assertEquals(0, afterBytes[0x1FBEF1].toInt())
        for (off in 0x1FBF30 until 0x1FBF60) {
            assertEquals(0, afterBytes[off].toInt(), "CVN slot must not creep into offset 0x${off.toString(16)}")
        }

        // 3. Every 128-byte RSA-1024 epilog signature must remain byte-for-byte identical to stock
        val cleanSigs = Med17Checksum.verify(cleanStockBytes).sweBlocks.map { blk ->
            cleanStockBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
        }
        afterReport.sweBlocks.forEachIndexed { idx, blk ->
            val afterSig = afterBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
            assertArrayEquals(cleanSigs[idx], afterSig, "128-byte RSA-1024 epilog signature of ${blk.name} must not be overwritten")
        }

        // 4. BinaryDiffHelper confirms zero collateral byte modifications outside written maps and checksum slots
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockFile, workFile, listOf(krkateDef, boostDef))
    }

    @Test
    fun `corrupted sum16LE descriptor complement word is flagged invalid by verify and repaired by fix`() {
        val stock = buildSyntheticFullFlashMed17()
        // 1. Corrupt leading non-contiguous SWE-header entry 0's complement word at 0x18200C
        val damagedLeading = stock.copyOf().also { it[0x18200C] = (it[0x18200C].toInt() xor 0x01).toByte() }
        val leadingReport = Med17Checksum.verify(damagedLeading)
        assertFalse(leadingReport.allValid, "Leading non-contiguous sum16LE entry 0 with damaged complement must not be dropped")
        assertEquals(8, leadingReport.checkableSum16Descriptors.size)
        val repairedLeading = Med17Checksum.fix(damagedLeading, preserveCvn = true, referenceBytes = stock)
        assertTrue(repairedLeading.after.allValid)
        assertEquals(8, repairedLeading.after.checkableSum16Descriptors.size)

        // 2. Corrupt middle entry 3's complement word in the sum16LE table at 0x182000
        val damaged = stock.copyOf()
        val entry3CompOff = 0x182000 + 3 * 16 + 12
        damaged[entry3CompOff] = (damaged[entry3CompOff].toInt() xor 0x01).toByte()

        val brokenReport = Med17Checksum.verify(damaged)
        assertFalse(brokenReport.allValid, "Corrupted sum16LE complement word must fail verification")
        assertEquals(8, brokenReport.checkableSum16Descriptors.size, "All 8 non-sentinel sum16LE descriptors must remain in report")
        // Both entry 3 (damaged complement) and self-covering entry 1 (0x182000..0x18FFFF covering entry 3's bytes) are invalid
        assertEquals(2, brokenReport.invalidSum16Descriptors.size)

        val repaired = Med17Checksum.fix(damaged, preserveCvn = true, referenceBytes = stock)
        assertTrue(repaired.after.allValid)
        assertEquals(8, repaired.after.checkableSum16Descriptors.size)
        assertTrue(repaired.cvnPreserved)
    }

    @Test
    fun `508 KB DS1 slice and 2 MB non-MED17 or dataset-only images return NotApplicable`(@TempDir tmpDir: File) {
        val full = buildSyntheticFullFlashMed17()
        val ds1Slice = full.copyOfRange(0x180000, 0x1FC000)
        assertEquals(507_904, ds1Slice.size)
        assertFalse(Med17Checksum.isFullFlash(ds1Slice))
        assertEquals(Med17Checksum.AutoFixOutcome.NotApplicable, Med17Checksum.autoFixIfSupported(ds1Slice))
        assertTrue(Med17Checksum.checksumByteRanges(ds1Slice).isEmpty())

        // 2 MB MED9-sized image without SWE blocks must NOT be misclassified as full-flash MED17
        val med9Sized = ByteArray(Med17Checksum.MIN_FULL_FLASH_BYTES) { 0x5A }
        val med9File = File(tmpDir, "med9-2mb.bin").also { it.writeBytes(med9Sized) }
        assertFalse(Med17Checksum.isFullFlash(med9Sized))
        assertFalse(Med17Checksum.isFullFlashFile(med9File))
        assertEquals(Med17Checksum.AutoFixOutcome.NotApplicable, Med17Checksum.autoFixIfSupported(med9Sized))

        // 2 MB image containing ONLY a Dataset #0 (0x60) SWE header and zero ASW code blocks (0x10/0x40/0x50/0xA0/0xB0)
        val datasetOnly = full.copyOf().also {
            // Wipe ASW #0's 0xFADECAFE magic at 0x020040 so only Dataset #0 (type 0x60) remains
            it[0x020040] = 0x00
        }
        val datasetOnlyFile = File(tmpDir, "dataset-only-2mb.bin").also { it.writeBytes(datasetOnly) }
        assertFalse(Med17Checksum.isFullFlash(datasetOnly))
        assertFalse(Med17Checksum.isFullFlashFile(datasetOnlyFile))
        assertTrue(Med17Checksum.isFullFlashFile(File(tmpDir, "valid-2mb.bin").also { it.writeBytes(full) }))
    }

    @Test
    fun `unknown SWE algorithm skips cleanly in BinWriter while checksum-slot table overlap is refused`(@TempDir tmpDir: File) {
        val stock = buildSyntheticFullFlashMed17()
        // 1. Overlapping calibration table on ADD16 tail dword (0x1833FC..0x1833FF) is refused by both checkBatch & writeBatch
        val overlappingDef = scalarTableDef("OVERLAPS_ADD16_TAIL", 0x1833FC)
        val normalDef = scalarTableDef("KRKATE", 0x182500)
        val overlapFile = File(tmpDir, "overlap.bin").also { it.writeBytes(stock) }
        val newMap = Map3d(arrayOf(), arrayOf(), arrayOf(arrayOf(0.0400)))
        val checkErr = assertThrows(IllegalArgumentException::class.java) {
            BinWriter.checkBatch(overlapFile, listOf(normalDef to newMap), knownDefinitions = listOf(normalDef, overlappingDef))
        }
        assertTrue(checkErr.message!!.startsWith("Refusing to write 'KRKATE':"), "Must follow Rule W6 prefix: ${checkErr.message}")
        assertTrue(checkErr.message!!.contains("OVERLAPS_ADD16_TAIL"), "Must name overlapped table: ${checkErr.message}")
        val writeErr = assertThrows(IllegalArgumentException::class.java) {
            BinWriter.writeBatch(overlapFile, listOf(normalDef to newMap), knownDefinitions = listOf(normalDef, overlappingDef))
        }
        assertTrue(writeErr.message!!.startsWith("Refusing to write 'KRKATE':"))
        assertTrue(writeErr.message!!.contains("OVERLAPS_ADD16_TAIL"))

        // 2. Unsupported SWE algorithm (0x77) fails closed in Med17Checksum and returns SkippedUnsupported in BinWriter.writeBatch
        val corrupt = stock.copyOf()
        val dsSecondStructAlgoOff = 0x180000 + 0x34 + 32 + 28
        corrupt[dsSecondStructAlgoOff] = 0x77.toByte()

        val report = Med17Checksum.verify(corrupt)
        assertTrue(report.isFullFlash)
        assertFalse(report.supported)
        assertFalse(report.allValid)
        assertTrue(report.unsupportedReason!!.contains("0x77"))

        val outcome = Med17Checksum.autoFixIfSupported(corrupt)
        assertTrue(outcome is Med17Checksum.AutoFixOutcome.SkippedUnsupported)
        assertThrows(IllegalArgumentException::class.java) { Med17Checksum.fix(corrupt) }

        val unsupportedFile = File(tmpDir, "unsupported.bin").also { it.writeBytes(corrupt) }
        val writeStatus = BinWriter.writeBatch(unsupportedFile, listOf(normalDef to newMap))
        assertTrue(writeStatus is BinWriter.ChecksumWriteStatus.SkippedUnsupported)
    }

    @Test
    fun `MCP mxt_checksum and CLI checksum verify and fix full-flash MED17 images while protecting revisions`(@TempDir tmpDir: File) {
        val stock = buildSyntheticFullFlashMed17()
        val stockCvn = zipCrc32CvnOracle(stock, listOf(0x020000 to 0x0FFF6F, 0x180000 to 0x1FBF6F))
        val stockRef = File(tmpDir, "stock-ref.bin").also { it.writeBytes(stock) }

        val revDir = File(tmpDir, "revisions").apply { mkdirs() }
        val dirtyRev = File(revDir, "R1.bin").also {
            val dirty = stock.copyOf()
            dirty[0x1A5000] = (dirty[0x1A5000].toInt() xor 0x3C).toByte()
            it.writeBytes(dirty)
        }
        val fixedOut = File(tmpDir, "R1-fixed.bin")
        val engine = MxTAgentEngine(File(tmpDir, "store"))

        // 1. Verify reports invalid MED17 blocks
        val v1 = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "verify")
            put("bin_path", dirtyRev.absolutePath)
        })
        assertEquals(true, v1["ok"]?.jsonPrimitive?.boolean)
        assertEquals("MED17", v1["platform"]?.jsonPrimitive?.content)
        assertEquals(false, v1["all_valid"]?.jsonPrimitive?.boolean)
        assertTrue((v1["invalid_blocks"]?.jsonPrimitive?.int ?: 0) >= 2)

        // 2. Refuses in-place overwrite of revisions/R1.bin
        val refused = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "fix")
            put("bin_path", dirtyRev.absolutePath)
        })
        assertEquals(false, refused["ok"]?.jsonPrimitive?.boolean)
        assertEquals("immutable_bin", refused["code"]?.jsonPrimitive?.content)

        // 3. Fixes cleanly to output_path while preserving reference Mode 09 CVN
        val fixed = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "fix")
            put("bin_path", dirtyRev.absolutePath)
            put("output_path", fixedOut.absolutePath)
            put("reference_path", stockRef.absolutePath)
        })
        assertEquals(true, fixed["ok"]?.jsonPrimitive?.boolean)
        assertEquals("MED17", fixed["platform"]?.jsonPrimitive?.content)
        assertEquals(true, fixed["all_valid"]?.jsonPrimitive?.boolean)
        assertEquals(0, fixed["invalid_blocks"]?.jsonPrimitive?.int)
        assertEquals(stockCvn, fixed["cvn"]?.jsonPrimitive?.content)
        assertEquals(true, fixed["cvn_preserved"]?.jsonPrimitive?.boolean)

        // 3b. Missing explicit reference_path fails closed instead of silently dropping CVN preservation
        val missingRef = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "fix")
            put("bin_path", dirtyRev.absolutePath)
            put("output_path", File(tmpDir, "bad-ref.bin").absolutePath)
            put("reference_path", File(tmpDir, "does-not-exist.bin").absolutePath)
        })
        assertEquals(false, missingRef["ok"]?.jsonPrimitive?.boolean)
        assertEquals("file_not_found", missingRef["code"]?.jsonPrimitive?.content)

        // 4. CLI `checksum verify --json` works on full-flash MED17 BIN
        val outBuf = ByteArrayOutputStream()
        val prevOut = System.out
        try {
            System.setOut(PrintStream(outBuf))
            runCli(arrayOf("checksum", "verify", fixedOut.absolutePath, "--json"), engine)
        } finally {
            System.setOut(prevOut)
        }
        val cliJson = Json.parseToJsonElement(outBuf.toString().trim()).jsonObject
        assertEquals("MED17", cliJson["platform"]?.jsonPrimitive?.content)
        assertEquals(true, cliJson["all_valid"]?.jsonPrimitive?.boolean)
    }

    @Test
    @Tag("internal-fixture")
    fun `real 4 MB C7_5 Audi S6 MED17_1_1 4G0906014C 0006 and 0009 verify valid and round-trip multiple edits with CVN and RSA preserved`(@TempDir tmpDir: File) {
        val rootProp = System.getProperty("mxt.internal.fixtures")
        val s6Dir = listOfNotNull(
            rootProp?.let { File(it, "med17/4.0T-S6-4G0906014C") },
            File("../me7-internal/med17/4.0T-S6-4G0906014C"),
            File("../../me7-internal/med17/4.0T-S6-4G0906014C"),
        ).firstOrNull { it.isDirectory }
        assertNotNull(s6Dir, "Private 4G0906014C fixture directory missing under mxt.internal.fixtures")

        val bins = listOf("pcmflash_4G0906014C__0006.bin", "pcmflash_4G0906014C__0009.bin")
        for (fileName in bins) {
            val src = File(s6Dir!!, fileName)
            assertTrue(src.isFile, "Missing private MED17 fixture: $fileName")

            val stockBytes = src.readBytes()
            val stockReport = Med17Checksum.verify(stockBytes)
            // Never dump formatSummary() (private flash offsets / CVNs) into public failure logs (Rule T4)
            assertTrue(stockReport.allValid, "$fileName failed stock checksum verification (${stockReport.invalidBlocks} invalid)")
            assertEquals(5, stockReport.sweBlocks.size)
            assertEquals(8, stockReport.sweStructures.size)
            assertEquals(62, stockReport.checkableSum16Descriptors.size)
            assertNotNull(stockReport.cvnInfo)
            val cvnInfo = stockReport.cvnInfo!!
            val expectedOracleCvn = zipCrc32CvnOracle(
                stockBytes,
                cvnInfo.regions.map { it.fileStart to it.fileEndInclusive },
            )
            assertEquals(expectedOracleCvn, stockReport.cvnHex)

            val stockSigs = stockReport.sweBlocks.map { blk ->
                stockBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
            }
            val stockEpkSlice = stockBytes.copyOfRange(0x3FBF08, 0x3FBF3F)

            // Stage 6 sequential calibration edits on a temp copy via BinWriter.writeBatch to verify CVN slot reuse
            val stockCopy = File(tmpDir, "stock-$fileName").also { it.writeBytes(stockBytes) }
            val workCopy = File(tmpDir, "work-$fileName").also { it.writeBytes(stockBytes) }
            val calScalar = scalarTableDef("TEST_CAL_SCALAR", 0x3B5000)
            val currentVal = BinParser.parseToList(ByteArrayInputStream(stockBytes), listOf(calScalar)).single().second.zAxis[0][0]
            for (step in 1..6) {
                val delta = 0.05 * step
                val editedVal = if (currentVal < 1.0) currentVal + delta else currentVal - delta
                val status = BinWriter.writeBatch(workCopy, listOf(calScalar to Map3d(arrayOf(), arrayOf(), arrayOf(arrayOf(editedVal)))))
                assertTrue(status is BinWriter.ChecksumWriteStatus.Updated)
            }

            val afterBytes = workCopy.readBytes()
            val afterReport = Med17Checksum.verify(afterBytes)
            assertTrue(afterReport.allValid, "$fileName failed post-write checksum verification (${afterReport.invalidBlocks} invalid)")
            assertEquals(expectedOracleCvn, afterReport.cvnHex)
            assertArrayEquals(stockEpkSlice, afterBytes.copyOfRange(0x3FBF08, 0x3FBF3F), "EPK bytes must remain untouched across 6 writes")

            afterReport.sweBlocks.forEachIndexed { idx, blk ->
                val afterSig = afterBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
                assertArrayEquals(stockSigs[idx], afterSig)
            }

            BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockCopy, workCopy, listOf(calScalar))
        }
    }
}
