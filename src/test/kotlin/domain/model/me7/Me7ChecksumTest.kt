package domain.model.me7

import agent.MxTAgentEngine
import cli.runCli
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.PrintStream

class Me7ChecksumTest {

    private val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
    private val nyet5120Bin = File("example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin")
    private val kfzw16Bin = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val stock5120Bin = File("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")
    private val brokenRef16Bin = File("example/me7/xdf/8D0907551M-0002 (stock MAP 5120 16Bit KFZW).bin")

    @Test
    fun `OEM stock and known-good ME7 1M binaries verify 73 of 73 checksums with zero drift`() {
        for (bin in listOf(stockBin, nyet5120Bin, kfzw16Bin, stock5120Bin)) {
            assertTrue(bin.isFile, "Missing test fixture: ${bin.path}")
            val report = Me7Checksum.verifyFile(bin)
            assertTrue(report.supported, "${bin.name} must be supported: ${report.unsupportedReason}")
            assertTrue(report.allValid, "${bin.name} should pass all checksums:\n${report.formatSummary()}")
            assertEquals(3, report.crcBlocks.size, "${bin.name} should dynamically discover 3 CRC32 blocks")
            assertNotNull(report.mainChecksum, "${bin.name} should discover Main ROM checksum")
            assertEquals(64, report.multipointBlocks.size, "${bin.name} should discover 64 multipoint blocks")
            assertEquals(73, report.totalBlocks)
            assertEquals(0, report.invalidBlocks)
            val summary = report.formatSummary()
            assertTrue(summary.contains("ROMSYS blocks    : 3/3 valid"), "${bin.name} summary missing 3/3 ROMSYS:\n$summary")
            assertTrue(summary.contains("Multipoint #1 UM : 2/2 valid"), "${bin.name} summary missing 2/2 MP#1:\n$summary")

            // Re-running fix() on an already-valid BIN must be a 0-byte no-op
            val orig = bin.readBytes()
            val fixed = Me7Checksum.fix(orig)
            assertEquals(0, fixed.bytesModified, "${bin.name}: fix() must not change any byte on a valid BIN")
            assertEquals(0, fixed.fixedBlocks)
            assertArrayEquals(orig, fixed.bytes)
        }
    }

    @Test
    fun `wiping all 73 checksum slots and fixing reproduces OEM and me7sum binaries byte-for-byte`() {
        for (bin in listOf(stockBin, nyet5120Bin, kfzw16Bin)) {
            val orig = bin.readBytes()
            val report = Me7Checksum.verify(orig)
            assertTrue(report.allValid)

            val wiped = orig.copyOf()
            val deadbeef = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
            for (slot in Me7Checksum.checksumByteRanges(orig)) {
                var off = slot.first
                while (off + 3 <= slot.last) {
                    System.arraycopy(deadbeef, 0, wiped, off, 4)
                    off += 4
                }
            }

            val badReport = Me7Checksum.verify(wiped)
            assertFalse(badReport.allValid)
            assertEquals(73, badReport.invalidBlocks, "All 73 blocks should report invalid after wipe")

            val rebuilt = Me7Checksum.fix(wiped)
            assertTrue(rebuilt.after.allValid)
            assertEquals(73, rebuilt.fixedBlocks)
            assertArrayEquals(orig, rebuilt.bytes, "${bin.name}: rebuilt BIN must match OEM/me7sum byte-for-byte!")
        }
    }

    @Test
    fun `single-byte edits in each calibration region and code space are detected and cleanly fixed`() {
        val stock = stockBin.readBytes()

        // 1. Calibration block 1 (0x10500): breaks CRC1 + MP[0x1FC12]; fixing also updates Main ROM + MP[0x1FDB2]
        val modCal1 = stock.copyOf().also { it[0x10500] = (it[0x10500].toInt() xor 0x5A).toByte() }
        val r1 = Me7Checksum.verify(modCal1)
        assertFalse(r1.allValid)
        assertEquals(1, r1.invalidCrcBlocks.size)
        assertEquals(1, r1.invalidMultipointBlocks.size)
        assertTrue(r1.mainChecksum!!.valid, "Calibration edit alone does not invalidate Main ROM before CRC update")
        val f1 = Me7Checksum.fix(modCal1)
        assertTrue(f1.after.allValid)
        assertTrue(Me7Checksum.verify(f1.bytes).allValid)
        assertNotEquals(
            Me7Checksum.verify(stock).mainChecksum!!.stored,
            f1.after.mainChecksum!!.stored,
            "Updating CRC1 in code space must also update Main ROM checksum!"
        )

        // 2. Calibration blocks 2, 3, 4 (0x14500, 0x19000, 0x1C500) + code space (0x50BF4)
        for (addr in intArrayOf(0x14500, 0x19000, 0x1C500, 0x50BF4)) {
            val mutated = stock.copyOf().also { it[addr] = (it[addr].toInt() xor 0x33).toByte() }
            assertFalse(Me7Checksum.verify(mutated).allValid, "Mutation at 0x${addr.toString(16)} must fail verify")
            val fixed = Me7Checksum.fix(mutated)
            assertTrue(fixed.after.allValid, "Mutation at 0x${addr.toString(16)} must pass after fix")
            assertEquals(mutated[addr], fixed.bytes[addr], "Fix must preserve user calibration/code byte")
        }

        // 3. Un-rechecksummed ref16 binary (known broken CRC1, Main ROM, and 2 MP entries) fixes cleanly to 73/73
        val refReport = Me7Checksum.verifyFile(brokenRef16Bin)
        assertFalse(refReport.allValid, "Un-rechecksummed ref16 fixture should report invalid blocks")
        val refFixed = Me7Checksum.fix(brokenRef16Bin.readBytes())
        assertTrue(refFixed.after.allValid)
        assertEquals(0, refFixed.after.invalidBlocks)
    }

    @Test
    fun `fail-closed safety rejects unsupported sizes, missing tables, and RSA-signed images`() {
        // Wrong size
        val tiny = Me7Checksum.verify(ByteArray(65536))
        assertFalse(tiny.supported)
        assertFalse(tiny.allValid)
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(ByteArray(65536)) }

        // Blank 1MB image (no multipoint table)
        val blank = Me7Checksum.verify(ByteArray(1_048_576) { 0xFF.toByte() })
        assertFalse(blank.supported)
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(ByteArray(1_048_576) { 0xFF.toByte() }) }

        // Synthetic RSA signature block at 0x1F800..0x1F87F must trigger fail-closed refusal
        val rsaSim = stockBin.readBytes()
        for (i in 0x1F800 until 0x1F880) rsaSim[i] = ((i * 37) and 0x7F).toByte()
        val rsaReport = Me7Checksum.verify(rsaSim)
        assertFalse(rsaReport.supported, "RSA block must be refused fail-closed")
        assertTrue(rsaReport.unsupportedReason!!.contains("RSA", ignoreCase = true))
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(rsaSim) }
        val autoOutcome = Me7Checksum.autoFixIfSupported(rsaSim)
        assertTrue(autoOutcome is Me7Checksum.AutoFixOutcome.SkippedUnsupported, "RSA ME7 image must report SkippedUnsupported, got $autoOutcome")

        // Synthetic 512 KB ME7 image with valid multipoint table + RSA signature at 0x7F800..0x7F87F
        val rsa512 = ByteArray(524_288) { 0xFF.toByte() }
        val mpBase = 0x1FC00
        for (blk in 0 until 32) {
            val s = 0x0080_0000L + blk * 0x4000L
            val e = s + 0x3FFFL
            val off = mpBase + blk * 16
            for (k in 0..3) {
                rsa512[off + k] = ((s ushr (k * 8)) and 0xFFL).toByte()
                rsa512[off + 4 + k] = ((e ushr (k * 8)) and 0xFFL).toByte()
            }
        }
        for (i in 0x7F800 until 0x7F880) rsa512[i] = ((i * 53) and 0x7F).toByte()
        val rsa512Report = Me7Checksum.verify(rsa512)
        assertFalse(rsa512Report.supported, "512 KB RSA block at 0x7F800 must be refused fail-closed")
        assertTrue(rsa512Report.unsupportedReason!!.contains("0x7F800", ignoreCase = true))
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(rsa512) }

        // Secondary Bosch (sum, ~sum) checksum in 0x1FFE0..0x1FFEF footer tail must be refused fail-closed
        val secCs = stockBin.readBytes()
        val v = 0x12345678L
        val inv = v xor 0xFFFF_FFFFL
        for (k in 0..3) {
            secCs[0x1FFE0 + k] = ((v ushr (k * 8)) and 0xFFL).toByte()
            secCs[0x1FFE4 + k] = ((inv ushr (k * 8)) and 0xFFL).toByte()
        }
        val secReport = Me7Checksum.verify(secCs)
        assertFalse(secReport.supported, "Unmanaged secondary checksum pair in 0x1FFE0..0x1FFFD must fail closed")
        assertTrue(secReport.unsupportedReason!!.contains("Secondary checksum", ignoreCase = true))
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(secCs) }

        // Overlapping / non-monotonic multipoint table entry must be refused fail-closed
        val badMp = stockBin.readBytes()
        val mpOff = Me7Checksum.verify(stockBin.readBytes()).multipointTableOffset!!
        // Overwrite entry #2's start address to overlap entry #1 (0x0080_2000 < 0x0080_3FFF)
        val overlapStart = 0x0080_2000L
        for (k in 0..3) {
            badMp[mpOff + 16 + k] = ((overlapStart ushr (k * 8)) and 0xFFL).toByte()
        }
        val badMpReport = Me7Checksum.verify(badMp)
        assertFalse(badMpReport.supported, "Overlapping multipoint entry must fail closed")
        assertTrue(badMpReport.unsupportedReason!!.contains("overlapping", ignoreCase = true))
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(badMp) }

        // Extra unmatched Bosch CRC32 compare call in the CRC routine window must be refused fail-closed
        val extraCrc = stockBin.readBytes()
        // Inject a 4th `E6 F4 <lo> E6 F5 <hi> DA 00 D8 7E` compare call right after the 3rd compare site (0x7ADC0)
        // pointing to a valid flash address (0x0081_0000) with no matching setup state.
        val injectAt = 0x7ADF0
        val callStub = byteArrayOf(
            0xE6.toByte(), 0xF4.toByte(), 0x00, 0x00,
            0xE6.toByte(), 0xF5.toByte(), 0x81.toByte(), 0x00,
            0xDA.toByte(), 0x00, 0xD8.toByte(), 0x7E
        )
        System.arraycopy(callStub, 0, extraCrc, injectAt, callStub.size)
        val extraCrcReport = Me7Checksum.verify(extraCrc)
        assertFalse(extraCrcReport.supported, "Unmatched extra CRC32 compare call must fail closed")
        assertTrue(
            extraCrcReport.unsupportedReason!!.contains("CRC32 compare calls", ignoreCase = true),
            "Expected CRC32 compare call completeness refusal, got: ${extraCrcReport.unsupportedReason}"
        )
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(extraCrc) }
    }

    @Test
    fun `MCP mxt_checksum and CLI checksum command verify, protect revisions, and fix drafts`(@TempDir tmpDir: File) {
        val revDir = File(tmpDir, "revisions").apply { mkdirs() }
        val immutableRev = File(revDir, "R1.bin").also {
            val b = stockBin.readBytes()
            b[0x14500] = (b[0x14500].toInt() xor 0x11).toByte()
            it.writeBytes(b)
        }
        val fixedOut = File(tmpDir, "R1-fixed.bin")
        val engine = MxTAgentEngine(File(tmpDir, "store"))

        // 1. Verify reports invalid
        val v1 = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "verify")
            put("bin_path", immutableRev.absolutePath)
        })
        assertEquals(true, v1["ok"]?.jsonPrimitive?.boolean)
        assertEquals(false, v1["all_valid"]?.jsonPrimitive?.boolean)
        assertEquals(2, v1["invalid_blocks"]?.jsonPrimitive?.int)

        // 2. Refuses in-place overwrite of revisions/R1.bin
        val refused = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "fix")
            put("bin_path", immutableRev.absolutePath)
        })
        assertEquals(false, refused["ok"]?.jsonPrimitive?.boolean)
        assertEquals("immutable_bin", refused["code"]?.jsonPrimitive?.content)

        // 3. Succeeds when writing to explicit output_path
        val fixed = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "fix")
            put("bin_path", immutableRev.absolutePath)
            put("output_path", fixedOut.absolutePath)
        })
        assertEquals(true, fixed["ok"]?.jsonPrimitive?.boolean)
        assertEquals(true, fixed["all_valid"]?.jsonPrimitive?.boolean)
        assertEquals(73, fixed["total_blocks"]?.jsonPrimitive?.int)
        assertEquals(0, fixed["invalid_blocks"]?.jsonPrimitive?.int)
        assertEquals("0x14224", fixed["monitoring_multipoint_table_offset"]?.jsonPrimitive?.content)
        assertEquals(2, fixed["monitoring_multipoint"]?.jsonObject?.get("valid")?.jsonPrimitive?.int)
        assertEquals(3, fixed["romsys"]?.jsonObject?.get("valid")?.jsonPrimitive?.int)
        assertTrue(Me7Checksum.verifyFile(fixedOut).allValid)

        // 4. CLI `checksum verify --json` works cleanly
        val outBuf = ByteArrayOutputStream()
        val prevOut = System.out
        try {
            System.setOut(PrintStream(outBuf))
            runCli(arrayOf("checksum", "verify", fixedOut.absolutePath, "--json"), engine)
        } finally {
            System.setOut(prevOut)
        }
        val cliJson = Json.parseToJsonElement(outBuf.toString().trim()).jsonObject
        assertEquals(true, cliJson["all_valid"]?.jsonPrimitive?.boolean)
        assertEquals(73, cliJson["total_blocks"]?.jsonPrimitive?.int)
    }

    @Test
    fun `BinWriter automatically recalculates ME7 checksums on every map write and preserves no-op identity`(@TempDir tmpDir: File) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        assertTrue(xdf.isFile, "Missing XDF fixture: ${xdf.path}")
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        val krkteDef = defs.first { it.tableName.equals("KRKTE", ignoreCase = true) }

        val workBin = File(tmpDir, "work.bin").also { it.writeBytes(stockBin.readBytes()) }
        val origBytes = workBin.readBytes()
        val parsed = BinParser.parseToList(ByteArrayInputStream(origBytes), listOf(krkteDef)).single().second

        // 1. Identity write must not touch a single byte
        BinWriter.write(workBin, krkteDef, Map3d(parsed))
        assertArrayEquals(origBytes, workBin.readBytes(), "Identity write must stay 0-byte change")

        // 2. Real edit via BinWriter.write must automatically leave ALL 73 ME7 checksums valid!
        val edited = Map3d(parsed).apply { zAxis[0][0] = parsed.zAxis[0][0] * 0.85 }
        BinWriter.write(workBin, krkteDef, edited)
        val after = workBin.readBytes()
        val report = Me7Checksum.verify(after)
        assertTrue(report.allValid, "BinWriter.write must leave all 73 ME7 checksums valid:\n${report.formatSummary()}")
        assertEquals(73, report.totalBlocks)
        val status = BinWriter.lastChecksumStatus.value
        assertTrue(status is BinWriter.ChecksumWriteStatus.Updated, "Expected Updated checksum status, got $status")
        assertTrue((status as BinWriter.ChecksumWriteStatus.Updated).fixedBlocks > 0)

        // 3. Only KRKTE bytes + ME7 checksum slots may have changed
        val csRanges = Me7Checksum.checksumByteRanges(after)
        val krkteRange = krkteDef.zAxis.address until (krkteDef.zAxis.address + (krkteDef.zAxis.sizeBits / 8))
        val unexpectedDiffs = origBytes.indices.filter { i ->
            origBytes[i] != after[i] && i !in krkteRange && csRanges.none { i in it }
        }
        assertTrue(unexpectedDiffs.isEmpty(), "Unexpected byte diffs outside KRKTE & ME7 checksums: $unexpectedDiffs")
    }

    @Test
    fun `KFMI_UM and KFZW_UM edits break and recalculate Multipoint 1 monitoring checksum at 0x1423C`(@TempDir tmpDir: File) {
        val stock = stockBin.readBytes()

        fun u32Le(buf: ByteArray, off: Int): Long =
            (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24)

        fun independentMp1Sum(buf: ByteArray, start: Int, endIncl: Int, selfOff: Int): Long {
            var sum = 0L
            var i = start
            while (i + 1 <= endIncl) {
                if (i == selfOff + 8) {
                    sum = (sum + 0x0001_FFFEL) and 0xFFFF_FFFFL
                    i += 8
                    continue
                }
                val w = (buf[i].toInt() and 0xFF) or ((buf[i + 1].toInt() and 0xFF) shl 8)
                sum = (sum + w.toLong()) and 0xFFFF_FFFFL
                i += 2
            }
            return sum
        }

        // 1. Direct edit inside Level-2 monitoring region (KFMI_UM @ 0x14098, KFZW_UM @ 0x140F1):
        //    Sits between CRC1 (..0x13FFE) and CRC2 (0x14252..), protected by Multipoint #1 <0x14234>
        //    (0x014000..0x014243) and Multipoint #2 (0x014000..0x017FFF).
        val mutated = stock.copyOf().also {
            it[0x14098] = (it[0x14098].toInt() xor 0x10).toByte()
            it[0x140F1] = (it[0x140F1].toInt() xor 0x04).toByte()
        }
        val expectedMp1Sum = independentMp1Sum(mutated, 0x14000, 0x14243, 0x14234)
        assertNotEquals(0x0054_0FE9L, expectedMp1Sum, "Sanity: mutation must change MP#1 expected checksum")

        val bad = Me7Checksum.verify(mutated)
        assertFalse(bad.allValid)
        assertEquals(
            2,
            bad.invalidBlocks,
            "Editing KFMI_UM/KFZW_UM must fail BOTH Multipoint #1 (<0x14234>) and Multipoint #2 (0x14000..0x17FFF), got:\n${bad.formatSummary()}"
        )

        val fixed = Me7Checksum.fix(mutated)
        assertTrue(fixed.after.allValid)
        assertEquals(
            expectedMp1Sum,
            u32Le(fixed.bytes, 0x1423C),
            "Multipoint #1 stored sum at 0x1423C must be recalculated for 0x014000..0x014243"
        )
        assertEquals(
            expectedMp1Sum xor 0xFFFF_FFFFL,
            u32Le(fixed.bytes, 0x14240),
            "Multipoint #1 stored complement at 0x14240 must match ~sum"
        )

        // 2. End-to-end BinWriter.write on KFMI_UM and KFZW_UM must update 0x1423C..0x14243 and keep MP#1 slots in checksumByteRanges
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        val kfmiUmDef = defs.first { it.tableName.equals("KFMI_UM", ignoreCase = true) }
        val kfzwUmDef = defs.first { it.tableName.equals("KFZW_UM", ignoreCase = true) }

        val workBin = File(tmpDir, "um-work.bin").also { it.writeBytes(stock) }
        val parsedKfmi = BinParser.parseToList(ByteArrayInputStream(stock), listOf(kfmiUmDef)).single().second
        val editedKfmi = Map3d(parsedKfmi).apply { zAxis[0][0] = (parsedKfmi.zAxis[0][0] + 5.0).coerceAtMost(99.0) }
        BinWriter.write(workBin, kfmiUmDef, editedKfmi)

        val midBytes = workBin.readBytes()
        val parsedKfzw = BinParser.parseToList(ByteArrayInputStream(midBytes), listOf(kfzwUmDef)).single().second
        val editedKfzw = Map3d(parsedKfzw).apply { zAxis[0][0] = parsedKfzw.zAxis[0][0] + 1.5 }
        BinWriter.write(workBin, kfzwUmDef, editedKfzw)

        val afterBytes = workBin.readBytes()
        val afterExpectedMp1 = independentMp1Sum(afterBytes, 0x14000, 0x14243, 0x14234)
        assertEquals(afterExpectedMp1, u32Le(afterBytes, 0x1423C), "BinWriter must update MP#1 sum at 0x1423C")
        assertEquals(afterExpectedMp1 xor 0xFFFF_FFFFL, u32Le(afterBytes, 0x14240), "BinWriter must update MP#1 ~sum at 0x14240")
        assertTrue(Me7Checksum.verify(afterBytes).allValid)

        val csRanges = Me7Checksum.checksumByteRanges(afterBytes)
        assertTrue(csRanges.any { 0x1422C in it && 0x14233 in it }, "checksumByteRanges must include MP#1 entry #1 slot 0x1422C..0x14233")
        assertTrue(csRanges.any { 0x1423C in it && 0x14243 in it }, "checksumByteRanges must include MP#1 entry #2 slot 0x1423C..0x14243")
    }

    @Test
    fun `Multipoint 1 code block and ROMSYS word-sums update in strict dependency order and fail closed on header mismatch`() {
        val stock = stockBin.readBytes()

        // 1. Mutate code space inside MP#1 entry #1 (0x024000..0x02658D):
        //    must break MP#1 <0x14224>, Main ROM, and MP#2 (0x024000..0x027FFF), and fix cleanly to 73/73.
        val modCode = stock.copyOf().also { it[0x24100] = (it[0x24100].toInt() xor 0x22).toByte() }
        val rCode = Me7Checksum.verify(modCode)
        assertFalse(rCode.allValid)
        assertEquals(3, rCode.invalidBlocks, "Code edit in 0x24000..0x2658D must fail MP#1, Main ROM, and MP#2:\n${rCode.formatSummary()}")
        assertTrue(rCode.formatSummary().contains("[BAD MP#1]  @ 0x14224"), "Expected BAD MP#1 @ 0x14224:\n${rCode.formatSummary()}")
        assertFalse(rCode.mainChecksum!!.valid)
        val fCode = Me7Checksum.fix(modCode)
        assertTrue(fCode.after.allValid)
        assertEquals(73, fCode.after.totalBlocks)

        // 2. Mutate 0x10000 (first word of calibration space):
        //    breaks ROMSYS All param page (@0x1B9B0), which lives inside CRC3 (0x18192..0x1FBB0) & MP#2!
        val modParam = stock.copyOf().also { it[0x10000] = (it[0x10000].toInt() xor 0x01).toByte() }
        val rParam = Me7Checksum.verify(modParam)
        assertFalse(rParam.allValid)
        assertTrue(
            rParam.formatSummary().contains("[BAD ROMSYS] All param page @ 0x1B9B0"),
            "0x10000 edit must invalidate ROMSYS All param page:\n${rParam.formatSummary()}"
        )
        val fParam = Me7Checksum.fix(modParam)
        assertTrue(fParam.after.allValid)
        assertEquals(73, fParam.after.totalBlocks)
        assertNotEquals(
            Me7Checksum.verify(stock).crcBlocks.last().stored,
            fParam.after.crcBlocks.last().stored,
            "Updating ROMSYS All param page at 0x1B9B0 must also update CRC3!"
        )

        // 3. Mutate 0x08000 (ROMSYS first word):
        //    breaks ROMSYS Startup (@0x8038), ROMSYS Program pages (@0x803C), Main ROM, and MP#2!
        val modStartup = stock.copyOf().also { it[0x8000] = (it[0x8000].toInt() xor 0x01).toByte() }
        val rStartup = Me7Checksum.verify(modStartup)
        assertFalse(rStartup.allValid)
        assertTrue(rStartup.formatSummary().contains("[BAD ROMSYS] Startup @ 0x08038"), rStartup.formatSummary())
        assertTrue(rStartup.formatSummary().contains("[BAD ROMSYS] Program pages @ 0x0803C"), rStartup.formatSummary())
        val fStartup = Me7Checksum.fix(modStartup)
        assertTrue(fStartup.after.allValid)
        assertEquals(73, fStartup.after.totalBlocks)

        // 4. Fail-closed: corrupting ROMSYS header sections_off at 0x8008 must refuse to fix
        val badRomsys = stock.copyOf().also { it[0x8008] = 0x24.toByte() }
        val badRomsysReport = Me7Checksum.verify(badRomsys)
        assertFalse(badRomsysReport.supported)
        assertTrue(badRomsysReport.unsupportedReason!!.contains("ROMSYS", ignoreCase = true))
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(badRomsys) }

        // 5. Fail-closed: duplicate Multipoint #1 descriptor table in 0x10000..0x1FFFF must refuse ambiguous fix
        val dupMp1 = stock.copyOf()
        System.arraycopy(stock, 0x14224, dupMp1, 0x1F500, 40) // 2 descriptors + 0xFFFFFFFF 0xFFFFFFFF
        val dupMp1Report = Me7Checksum.verify(dupMp1)
        assertFalse(dupMp1Report.supported)
        assertTrue(dupMp1Report.unsupportedReason!!.contains("Multipoint #1", ignoreCase = true))
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(dupMp1) }

        // 6. Fail-closed: Multipoint #1 table moved inside CRC2 range (0x14252..0x17F4E) must fail closed
        val mp1InCrc = stock.copyOf()
        for (i in 0x14224 until 0x1424C) mp1InCrc[i] = 0xFF.toByte()
        System.arraycopy(stock, 0x14224, mp1InCrc, 0x14300, 40)
        val mp1InCrcReport = Me7Checksum.verify(mp1InCrc)
        assertFalse(mp1InCrcReport.supported)
        assertTrue(mp1InCrcReport.unsupportedReason!!.contains("CRC32 range", ignoreCase = true))
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(mp1InCrc) }
    }

    private val unreadable = "Monitoring block unreadable. Its checksum was neither checked nor corrected."

    private fun ByteArray.putU32(off: Int, value: Long) {
        for (k in 0..3) this[off + k] = (value ushr (k * 8)).toByte()
    }

    /** Stock holds u32 0x00824000 at 0x14224, the first start of its Multipoint #1 table. */
    private fun brokenStock(): ByteArray = stockBin.readBytes().apply { putU32(0x14224, 0x0082_4002L) }

    /** A Multipoint #1 table of [rows] blocks at [at]: one code block, one calibration block, then filler blocks. */
    private fun ByteArray.putMonitoringTable(at: Int, firstStart: Long, rows: Int) {
        val blocks = listOf(firstStart to firstStart + 0x258D, 0x0081_4000L to 0x0081_4243L) +
            (2 until rows).map { (0x0083_0000L + it * 0x100L) to (0x0083_00FFL + it * 0x100L) }
        blocks.forEachIndexed { i, (start, end) ->
            putU32(at + i * 16, start)
            putU32(at + i * 16 + 4, end)
        }
        putU32(at + rows * 16, 0xFFFF_FFFFL)
        putU32(at + rows * 16 + 4, 0xFFFF_FFFFL)
    }

    @Test
    fun `a monitoring table that does not parse is reported and the other checksums are still fixed`() {
        val stock = stockBin.readBytes()
        assertEquals(listOf<Byte>(0x00, 0x40, 0x82.toByte(), 0x00), stock.slice(0x14224..0x14227))
        fun changed(change: ByteArray.() -> Unit) = stock.copyOf().apply(change)

        val cases = buildMap {
            put("start moved by two bytes", brokenStock())
            for (start in listOf(0x0082_3FFEL, 0x0082_3FFFL, 0x0082_4001L, 0x0083_3FFEL, 0x0083_4002L)) {
                // The block keeps the stock length, 0x258E bytes.
                put("start 0x${start.toString(16)}", changed {
                    putU32(0x14224, start)
                    putU32(0x14228, (start and 0xFFFF_0000L) + 0x658D)
                })
            }
            for (start in listOf(0x0082_4000L, 0x0083_4000L)) {
                val name = "0x${start.toString(16)}"
                put("$name, odd-length block", changed { putU32(0x14224, start); putU32(0x14228, start + 0x258C) })
                put("$name, 17 rows", changed { putMonitoringTable(0x14224, start, rows = 17) })
            }
            put("first block damaged", changed { putU32(0x14228, 0L) })
            put("second block damaged", changed { putU32(0x14238, 0L) })
            put("no terminator", changed { putU32(0x14244, 0L) })
        }

        for ((name, bytes) in cases) {
            val report = Me7Checksum.verify(bytes)
            assertEquals(listOf(unreadable), report.warnings, name)
            assertTrue(report.supported, name)
            assertTrue(report.monitoringMultipointBlocks.isEmpty(), name)
            assertEquals(71, report.totalBlocks, name)
            assertTrue(report.formatSummary().startsWith("ME7 Checksum: INCOMPLETE"), "$name: ${report.formatSummary()}")
            assertTrue(unreadable in report.formatSummary(), name)

            val fixed = Me7Checksum.fix(bytes)
            assertEquals(listOf(unreadable), fixed.before.warnings, name)
            assertEquals(listOf(unreadable), fixed.after.warnings, name)
            assertEquals(0, fixed.after.invalidBlocks, name)
            assertEquals(listOf(unreadable), Me7Checksum.verify(fixed.bytes).warnings, name)
            assertEquals(0, Me7Checksum.fix(fixed.bytes).bytesModified, name)
        }
    }

    @Test
    fun `the monitoring maps stay writable while their block is unreadable`(@TempDir tmpDir: File) {
        val broken = brokenStock()
        val (_, defs) = XdfParser.parseToList(FileInputStream(File("example/me7/xdf/8D0907551M-20190711.xdf")))
        val workBin = File(tmpDir, "broken.bin").also { it.writeBytes(broken) }

        for ((map, step) in listOf("KFMI_UM" to 5.0, "KFZW_UM" to 1.5)) {
            val definition = defs.first { it.tableName.equals(map, ignoreCase = true) }
            fun read() = BinParser.parseToList(ByteArrayInputStream(workBin.readBytes()), listOf(definition)).single().second
            val before = read()
            val wanted = before.zAxis[0][0] + step
            BinWriter.write(workBin, definition, Map3d(before).apply { zAxis[0][0] = wanted })
            val after = read().zAxis[0][0]
            assertNotEquals(before.zAxis[0][0], after, "$map must be written")
            assertEquals(wanted, after, 1.0, map)
        }

        val written = workBin.readBytes()
        for (slot in listOf(0x1422C..0x14233, 0x1423C..0x14243)) {
            assertEquals(broken.slice(slot), written.slice(slot), "a suspected checksum slot is never repaired")
        }
        val report = Me7Checksum.verify(written)
        assertTrue(report.invalidMultipointBlocks.isEmpty(), report.formatSummary())
        assertEquals(0, report.invalidBlocks, report.formatSummary())
        assertEquals(listOf(unreadable), report.warnings)
    }

    @Test
    fun `MCP and CLI say the monitoring block could not be read`(@TempDir tmpDir: File) {
        val engine = MxTAgentEngine(File(tmpDir, "store"))
        val broken = File(tmpDir, "broken.bin").also { it.writeBytes(brokenStock()) }
        val fixedOut = File(tmpDir, "fixed.bin")
        fun call(action: String, bin: File, out: File? = null) = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", action)
            put("bin_path", bin.absolutePath)
            out?.let { put("output_path", it.absolutePath) }
        })
        fun assertIncomplete(result: JsonObject, invalid: Int) {
            assertEquals(true, result["ok"]?.jsonPrimitive?.boolean, "$result")
            assertEquals(false, result["all_valid"]?.jsonPrimitive?.boolean, "$result")
            assertEquals(invalid, result["invalid_blocks"]?.jsonPrimitive?.int)
            assertEquals(listOf(unreadable), result["warnings"]?.jsonArray?.map { it.jsonPrimitive.content })
            val summary = result.getValue("summary").jsonPrimitive.content
            assertTrue(summary.startsWith("ME7 Checksum: INCOMPLETE") && unreadable in summary, summary)
        }

        // The changed word lies in one full-ROM block, 0x14000..0x17FFF.
        assertIncomplete(call("check", broken), invalid = 1)
        assertIncomplete(call("fix", broken, fixedOut), invalid = 0)
        assertIncomplete(call("verify", fixedOut), invalid = 0)

        fun cli(vararg args: String): String {
            val out = ByteArrayOutputStream()
            val previous = System.out
            try {
                System.setOut(PrintStream(out))
                runCli(arrayOf("checksum", *args), engine)
            } finally {
                System.setOut(previous)
            }
            return out.toString().trim()
        }
        assertIncomplete(Json.parseToJsonElement(cli("verify", fixedOut.absolutePath, "--json")).jsonObject, invalid = 0)
        assertTrue(unreadable in cli("verify", fixedOut.absolutePath))

        val intact = call("check", stockBin)
        assertEquals(true, intact["all_valid"]?.jsonPrimitive?.boolean)
        assertNull(intact["warnings"])
    }

    @Test
    fun intactAndAbsent() {
        val stock = stockBin.readBytes()
        fun changed(change: ByteArray.() -> Unit) = stock.copyOf().apply(change)
        /** Stock without its Multipoint #1 table, then [change]. */
        fun without(change: ByteArray.() -> Unit = {}) = changed { fill(0xFF.toByte(), 0x14224, 0x1424C); change() }
        fun ByteArray.pair(at: Int, start: Long, end: Long) {
            putU32(at, start)
            putU32(at + 4, end)
        }

        val quiet = mapOf(
            "no table" to without(),
            "a known start on its own" to without { putU32(0x14224, 0x0082_4000L) },
            "one block and no terminator" to without {
                pair(0x14224, 0x0082_4000L, 0x0082_658DL)
                fill(0, 0x14234, 0x1424C)
            },
            "nearby start, second block outside calibration" to without {
                pair(0x14224, 0x0082_4002L, 0x0082_658DL)
                pair(0x14234, 0x0083_0000L, 0x0083_00FFL)
            },
            "nearby start, no terminator" to without {
                pair(0x14224, 0x0082_4002L, 0x0082_658DL)
                pair(0x14234, 0x0081_4000L, 0x0081_4243L)
                putU32(0x14244, 0L)
            },
            "nearby start, first block damaged" to without {
                pair(0x14224, 0x0082_4002L, 0L)
                pair(0x14234, 0x0081_4000L, 0x0081_4243L)
            },
            "start two words away" to without {
                pair(0x14224, 0x0082_4004L, 0x0082_658DL)
                pair(0x14234, 0x0081_4000L, 0x0081_4243L)
            },
        )
        for ((name, bytes) in quiet) {
            val report = Me7Checksum.verify(bytes)
            assertTrue(report.supported, "$name: ${report.unsupportedReason}")
            assertEquals(emptyList<String>(), report.warnings, name)
        }

        val alternate = Me7Checksum.verify(changed { pair(0x14224, 0x0083_4000L, 0x0083_658DL) })
        assertEquals(2, alternate.monitoringMultipointBlocks.size)
        assertEquals(emptyList<String>(), alternate.warnings)

        // 0x17F50 lies between the second and third CRC32 ranges.
        val sixteen = Me7Checksum.verify(without { putMonitoringTable(0x17F50, 0x0082_4000L, rows = 16) })
        assertEquals(16, sixteen.monitoringMultipointBlocks.size, sixteen.unsupportedReason)
        assertEquals(emptyList<String>(), sixteen.warnings)

        val signed = Me7Checksum.verify(changed {
            putU32(0x14224, 0x0082_4002L)
            for (i in 0x1F800 until 0x1F880) this[i] = ((i * 37) and 0x7F).toByte()
        })
        assertFalse(signed.supported)
        assertEquals(emptyList<String>(), signed.warnings)
    }

    @Test
    fun publicImages() {
        val images = listOf(
            File("binaries/me7/8D0907551M-0002.bin"),
            File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin"),
            stockBin,
            nyet5120Bin,
            kfzw16Bin,
            stock5120Bin,
            brokenRef16Bin,
        )
        val reports = images.map { Me7Checksum.verifyFile(it) }
        assertEquals(7, reports.count { it.supported && it.monitoringMultipointBlocks.size == 2 })
        assertEquals(0, reports.count { it.warnings.isNotEmpty() })
    }
}
