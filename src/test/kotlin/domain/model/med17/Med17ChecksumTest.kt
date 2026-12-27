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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ui.screens.med17.BinaryDiffHelper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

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
                0x8018_2000L to 0x8018_FFFFL,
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

    @Test
    fun `table-driven SWE CRC32 matches independent bit-by-bit TriCore oracle`() {
        val sample = ByteArray(1024) { ((it * 73 + 9) and 0xFF).toByte() }
        val expected = bitwiseSweCrc32Oracle(sample, 16, 1007, 0xFADE_CAFEL)
        val actual = Med17Checksum.calculateSweCrc32(sample, 16, 1007, 0xFADE_CAFEL)
        assertEquals(expected, actual)
    }

    @Test
    fun `BinWriter updates SWE ADD16 ADD32 CRC32 sum16LE and preserves Mode 09 CVN and 128-byte RSA signatures`(@TempDir tmpDir: File) {
        val stockBytes = buildSyntheticFullFlashMed17()
        val initialReport = Med17Checksum.verify(stockBytes)
        assertTrue(initialReport.allValid, "Synthetic baseline must verify valid:\n${initialReport.formatSummary()}")
        assertEquals(4, initialReport.sweStructures.size)
        assertEquals(7, initialReport.checkableSum16Descriptors.size)
        assertNotNull(initialReport.cvnHex)
        val stockCvn = initialReport.cvnHex!!

        val stockSigs = initialReport.sweBlocks.map { blk ->
            stockBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
        }

        // Define two calibration scalars in Dataset #0: one inside ADD16 range (0x182500) and one in map space (0x1A4000)
        val krkateDef = scalarTableDef("KRKATE", 0x182500)
        val boostDef = scalarTableDef("PVDSRXABS", 0x1A4000)

        val stockFile = File(tmpDir, "stock.bin").also { it.writeBytes(stockBytes) }
        val workFile = File(tmpDir, "work.bin").also { it.writeBytes(stockBytes) }

        val parsedKrkate = BinParser.parseToList(ByteArrayInputStream(stockBytes), listOf(krkateDef)).single().second

        // 1. Identity no-op write must leave every byte untouched
        val noopStatus = BinWriter.writeBatch(workFile, listOf(krkateDef to Map3d(parsedKrkate)))
        assertEquals(BinWriter.ChecksumWriteStatus.NotApplicable, noopStatus)
        assertArrayEquals(stockBytes, workFile.readBytes())

        // 2. Real calibration edit across both ADD16 and sum16LE/CRC32/CVN regions
        val newKrkate = Map3d(arrayOf(), arrayOf(), arrayOf(arrayOf(0.0325)))
        val newBoost = Map3d(arrayOf(), arrayOf(), arrayOf(arrayOf(2.4500)))
        val writeStatus = BinWriter.writeBatch(workFile, listOf(krkateDef to newKrkate, boostDef to newBoost))
        assertTrue(writeStatus is BinWriter.ChecksumWriteStatus.Updated, "Expected ChecksumWriteStatus.Updated, got $writeStatus")

        val afterBytes = workFile.readBytes()
        val afterReport = Med17Checksum.verify(afterBytes)
        assertTrue(afterReport.allValid, "All SWE + sum16LE checksums must verify valid after BinWriter.writeBatch:\n${afterReport.formatSummary()}")
        assertEquals(stockCvn, afterReport.cvnHex, "Mode 09 CVN must be preserved across calibration map writes")

        // 3. Every 128-byte RSA-1024 epilog signature must remain byte-for-byte identical to stock
        afterReport.sweBlocks.forEachIndexed { idx, blk ->
            val afterSig = afterBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
            assertArrayEquals(stockSigs[idx], afterSig, "128-byte RSA-1024 epilog signature of ${blk.name} must not be overwritten")
        }

        // 4. BinaryDiffHelper confirms zero collateral byte modifications outside written maps and checksum slots
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockFile, workFile, listOf(krkateDef, boostDef))
    }

    @Test
    fun `508 KB DS1 calibration slice returns NotApplicable even when Dataset 0 SWE header is present`() {
        val full = buildSyntheticFullFlashMed17()
        // Slice out the 507,904-byte (0x7C000) Dataset #0 partition (exact size of a DS1 calibration export)
        val ds1Slice = full.copyOfRange(0x180000, 0x1FC000)
        assertEquals(507_904, ds1Slice.size)

        assertFalse(Med17Checksum.isFullFlash(ds1Slice))
        assertEquals(Med17Checksum.AutoFixOutcome.NotApplicable, Med17Checksum.autoFixIfSupported(ds1Slice))
        assertTrue(Med17Checksum.checksumByteRanges(ds1Slice).isEmpty())
    }

    @Test
    fun `unknown SWE checksum algorithm fails closed without writing partial checksums`() {
        val corrupt = buildSyntheticFullFlashMed17()
        // Corrupt Dataset #0's second checksum structure algorithm byte from ADD16 (0x10) to 0x77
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
    }

    @Test
    fun `MCP mxt_checksum and CLI checksum verify and fix full-flash MED17 images while protecting revisions`(@TempDir tmpDir: File) {
        val stock = buildSyntheticFullFlashMed17()
        val stockCvn = Med17Checksum.verify(stock).cvnHex!!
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
    fun `real 4 MB C7_5 Audi S6 MED17_1_1 4G0906014C 0006 and 0009 verify valid and round-trip edits with CVN and RSA preserved`(@TempDir tmpDir: File) {
        val candidates = listOfNotNull(
            System.getProperty("mxt.internal.fixtures")?.let { File(it, "med17/4.0T-S6-4G0906014C") },
            File("../me7-internal/med17/4.0T-S6-4G0906014C"),
            File("../../me7-internal/med17/4.0T-S6-4G0906014C"),
            File(System.getProperty("user.home"), "Projects/me7-internal/med17/4.0T-S6-4G0906014C"),
        )
        val s6Dir = candidates.firstOrNull { it.isDirectory }
        assumeTrue(s6Dir != null, "Private 4G0906014C corpus not present — skipping real S6 4 MB validation")

        val bins = listOf("pcmflash_4G0906014C__0006.bin", "pcmflash_4G0906014C__0009.bin")
        for (fileName in bins) {
            val src = File(s6Dir!!, fileName)
            assumeTrue(src.isFile, "Missing $fileName")

            val stockBytes = src.readBytes()
            val stockReport = Med17Checksum.verify(stockBytes)
            assertTrue(stockReport.allValid, "$fileName must verify 100% valid:\n${stockReport.formatSummary()}")
            assertEquals(5, stockReport.sweBlocks.size, "$fileName has 5 Bosch SWE blocks")
            assertEquals(8, stockReport.sweStructures.size, "$fileName has 8 SWE checksum structures")
            assertEquals(62, stockReport.checkableSum16Descriptors.size, "$fileName has 62 non-sentinel sum16LE blocks")
            assertNotNull(stockReport.cvnHex, "$fileName Mode 09 CVN must be discovered")
            val stockCvn = stockReport.cvnHex!!

            val stockSigs = stockReport.sweBlocks.map { blk ->
                stockBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
            }

            // Stage a calibration edit on a temp copy via BinWriter.writeBatch (never touching me7-internal!)
            val stockCopy = File(tmpDir, "stock-$fileName").also { it.writeBytes(stockBytes) }
            val workCopy = File(tmpDir, "work-$fileName").also { it.writeBytes(stockBytes) }
            val calScalar = scalarTableDef("TEST_CAL_SCALAR", 0x3B5000)
            val currentVal = BinParser.parseToList(ByteArrayInputStream(stockBytes), listOf(calScalar)).single().second.zAxis[0][0]
            val editedVal = if (currentVal < 1.0) currentVal + 0.25 else currentVal - 0.25

            val status = BinWriter.writeBatch(workCopy, listOf(calScalar to Map3d(arrayOf(), arrayOf(), arrayOf(arrayOf(editedVal)))))
            assertTrue(status is BinWriter.ChecksumWriteStatus.Updated, "$fileName expected Updated status, got $status")

            val afterBytes = workCopy.readBytes()
            val afterReport = Med17Checksum.verify(afterBytes)
            assertTrue(afterReport.allValid, "$fileName must verify 70/70 valid after write:\n${afterReport.formatSummary()}")
            assertEquals(stockCvn, afterReport.cvnHex, "$fileName stock Mode 09 CVN must be preserved")

            afterReport.sweBlocks.forEachIndexed { idx, blk ->
                val afterSig = afterBytes.copyOfRange(blk.signatureRange.first, blk.signatureRange.last + 1)
                assertArrayEquals(stockSigs[idx], afterSig, "$fileName ${blk.name} 128-byte RSA signature must be preserved")
            }

            BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockCopy, workCopy, listOf(calScalar))
        }
    }
}
