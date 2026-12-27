package data.parser.a2l

import data.generator.A2lToXdfGenerator
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CI coverage for the A2L → XDF pipeline, driven by a small REAL MED9 A2L slice
 * (`src/test/resources/a2l/med9_sample.a2l`): KFMIOP (MAP 16×11), BSGTYP (VALUE),
 * ABKKATTAB (CURVE) with their real RECORD_LAYOUT / COMPU_METHOD closure.
 *
 * Exercises the exact paths PR #95 shipped untested: CHARACTERISTIC/AXIS_DESCR
 * parsing, record-layout offset math, MED9 big-endian, and XDF round-trip.
 */
class A2lToXdfTest {

    private fun sample(): String =
        javaClass.getResource("/a2l/med9_sample.a2l")!!.readText(Charsets.ISO_8859_1)

    private fun defs() = A2lParser.parse(sample()).toTableDefinitions()

    @Test
    fun `parses the real MED9 slice`() {
        val r = A2lParser.parse(sample())
        val names = r.characteristics.map { it.name }
        assertTrue(names.containsAll(listOf("KFMIOP", "BSGTYP", "ABKKATTAB")), "expected maps present, got $names")
        assertTrue(r.compuMethods.isNotEmpty(), "compu methods parsed")
        assertTrue(r.recordLayouts.isNotEmpty(), "record layouts parsed")
    }

    @Test
    fun `KFMIOP resolves as a 16x11 MED9 map at the right offset`() {
        val kfmiop = defs().firstOrNull { it.tableName == "KFMIOP" }
        assertNotNull(kfmiop, "KFMIOP table produced")
        assertNotNull(kfmiop.xAxis, "KFMIOP has an x-axis")
        assertNotNull(kfmiop.yAxis, "KFMIOP has a y-axis")
        assertEquals(16, kfmiop.xAxis!!.indexCount, "x = 16 RPM breakpoints")
        assertEquals(11, kfmiop.yAxis!!.indexCount, "y = 11 load breakpoints")
        // z is 11 rows (load) x 16 cols (rpm)
        assertEquals(11, kfmiop.zAxis.rowCount)
        assertEquals(16, kfmiop.zAxis.columnCount)
        // MED9 is big-endian
        assertTrue(!kfmiop.zAxis.lsbFirst, "MED9 z-data is big-endian")
        // address is a real file offset inside the 2 MB flash
        assertTrue(kfmiop.zAxis.address in 0x1C0000..0x1FFFFF, "z addr in MED9 data region: 0x${kfmiop.zAxis.address.toString(16)}")
    }

    @Test
    fun `BSGTYP is a scalar and ABKKATTAB is a curve`() {
        val d = defs()
        val bsg = d.first { it.tableName == "BSGTYP" }
        assertNull(bsg.xAxis); assertNull(bsg.yAxis)

        val curve = d.first { it.tableName == "ABKKATTAB" }
        assertNotNull(curve.xAxis)
        assertNull(curve.yAxis)
        assertEquals(6, curve.xAxis!!.indexCount, "curve x = 6 breakpoints")
    }

    @Test
    fun `generated XDF round-trips through the project XdfParser`() {
        val defs = defs()
        val xdf = A2lToXdfGenerator.generate(defs)
        assertTrue(xdf.contains("<XDFFORMAT"), "valid XDF envelope")
        assertTrue(xdf.contains("""lsbfirst="0""""), "MED9 default big-endian")
        val (_, reparsed) = XdfParser.parseToList(ByteArrayInputStream(xdf.toByteArray()))
        assertEquals(defs.size, reparsed.size, "every A2L table survives the XDF round-trip")
        assertTrue(reparsed.any { it.tableName == "KFMIOP" }, "KFMIOP present after round-trip")
    }

    @Test
    fun `KFMIOP read from the stock MED9 bin yields sane load percentages`() {
        val bin = File("example/med9/MED9_STOCK.bin")
        if (!bin.exists()) return
        val kfmiop = defs().first { it.tableName == "KFMIOP" }
        val map = BinParser.parseToList(FileInputStream(bin), listOf(kfmiop)).single().second
        val flat = map.zAxis.flatMap { it.toList() }
        assertEquals(11, map.zAxis.size)
        assertEquals(16, map.zAxis.first().size)
        assertTrue(flat.isNotEmpty() && flat.all { it.isFinite() }, "finite values")
        assertTrue(flat.all { it in -10.0..200.0 }, "KFMIOP is a load/torque % map — sane range, got ${flat.min()}..${flat.max()}")
        assertTrue(flat.toSet().size > 1, "real, non-constant calibration data")
    }

    @Test
    fun `comment stripping tolerates a commented-out block terminator`() {
        val withComments = """
            /begin COMPU_METHOD CM "x" RAT_FUNC "%1" "%" COEFFS 0 1 0 0 0 1 /end COMPU_METHOD
            // /end CHARACTERISTIC   <- commented-out terminator must NOT end the block early
            /* block comment with /begin CHARACTERISTIC decoy */
            /begin CHARACTERISTIC REAL "d" VALUE 0x1D0000 KwUb 0 CM 0 100 /end CHARACTERISTIC
        """.trimIndent()
        val r = A2lParser.parse(withComments)
        assertEquals(1, r.characteristics.size, "decoys in comments ignored; the real one parses")
        assertEquals("REAL", r.characteristics.first().name)
    }

    @Test
    fun `TriCore MOD_PAR ADDRESS_MAPPING translates flash CHARACTERISTICs and AXIS_PTS while preserving RAM MEASUREMENTs`() {
        val tricoreA2l = """
            ASAP2_VERSION 1 60
            /begin PROJECT MED17_TEST ""
              /begin MODULE DIM ""
                /begin MOD_PAR "MED17.1.62"
                  CPU_TYPE "TriCore"
                  /begin MEMORY_SEGMENT Dst80980000 "" DATA FLASH INTERN 0x80980000 0x7FE74 -1 -1 -1 -1 -1
                    /begin IF_DATA ETK
                      ADDRESS_MAPPING 0x80980000 0x80980000 0x7FE74
                    /end IF_DATA
                    /begin IF_DATA ASAP1B_KWP2000
                      ADDRESS_MAPPING 0x80980000 0x380000 0x7FE74
                    /end IF_DATA
                  /end MEMORY_SEGMENT
                  /begin MEMORY_SEGMENT RamBF004000 "" CALIBRATION_VARIABLES RAM INTERN 0xBF004000 0x4000 -1 -1 -1 -1 -1
                    /begin IF_DATA ASAP1B_KWP2000
                      ADDRESS_MAPPING 0xBF004000 0x504000 0x4000
                    /end IF_DATA
                  /end MEMORY_SEGMENT
                /end MOD_PAR
                /begin MOD_COMMON ""
                  BYTE_ORDER MSB_LAST
                  ALIGNMENT_BYTE 1
                  ALIGNMENT_WORD 2
                  ALIGNMENT_LONG 4
                /end MOD_COMMON
                /begin COMPU_METHOD CM_IDENT "" RAT_FUNC "%4.2" "%" COEFFS 0 1 0 0 0 1 /end COMPU_METHOD
                /begin RECORD_LAYOUT KwU16 FNC_VALUES 1 UWORD ROW_DIR /end RECORD_LAYOUT
                /begin RECORD_LAYOUT SstU16 NO_AXIS_PTS_X 1 UWORD AXIS_PTS_X 2 UWORD INDEX_INCR DIRECT /end RECORD_LAYOUT
                /begin RECORD_LAYOUT KfMap
                  NO_AXIS_PTS_X 1 UWORD
                  NO_AXIS_PTS_Y 2 UWORD
                  AXIS_PTS_X 3 UWORD INDEX_INCR DIRECT
                  AXIS_PTS_Y 4 UWORD INDEX_INCR DIRECT
                  FNC_VALUES 5 UWORD COLUMN_DIR
                /end RECORD_LAYOUT
                /begin AXIS_PTS SNM16 "" 0x809B2400 nmot_w SstU16 0 CM_IDENT 4 0 8000 /end AXIS_PTS
                /begin CHARACTERISTIC KRKATE "Umrechnung rel. Kraftstoffmasse" VALUE 0x80982500 KwU16 0 CM_IDENT 0 1 /end CHARACTERISTIC
                /begin CHARACTERISTIC KFMIOP "Optimales Motormoment" MAP 0xA0990000 KfMap 0 CM_IDENT 0 100
                  /begin AXIS_DESCR STD_AXIS nmot_w CM_IDENT 4 0 8000 /end AXIS_DESCR
                  /begin AXIS_DESCR STD_AXIS rl_w CM_IDENT 3 0 200 /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC KL_SHARED "Curve on shared axis" CURVE 0x80991000 KwU16 0 CM_IDENT 0 100
                  /begin AXIS_DESCR COM_AXIS nmot_w CM_IDENT 4 0 8000 AXIS_PTS_REF SNM16 /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC SvbbEtas_RamOnly "Volatile EmuRAM point" VALUE 0xBF004100 KwU16 0 CM_IDENT 0 1 /end CHARACTERISTIC
                /begin MEASUREMENT nmot_w "Motordrehzahl" UWORD CM_IDENT 0 0 0 8000 ECU_ADDRESS 0xD0001234 /end MEASUREMENT
              /end MODULE
            /end PROJECT
        """.trimIndent()

        val parsed = A2lParser.parse(tricoreA2l)
        // RAM MEASUREMENT address must NOT be masked or remapped
        assertEquals(0xD0001234L, parsed.measurements.single().ecuAddress)

        val defs = parsed.toTableDefinitions()
        // EmuRAM CHARACTERISTIC at 0xBF004100 is excluded from flash XDF tables
        assertEquals(setOf("KRKATE", "KFMIOP", "KL_SHARED"), defs.map { it.tableName }.toSet())

        val krkate = defs.first { it.tableName == "KRKATE" }
        assertEquals(0x382500, krkate.zAxis.address, "0x80982500 maps via ASAP1B_KWP2000 (skipping ETK identity) to 0x382500")
        assertTrue(krkate.zAxis.lsbFirst, "TriCore MSB_LAST sets lsbFirst=true")

        // Uncached 0xA0990000 alias canonicalizes to 0x80990000 -> 0x390000; layout: noX(2) + noY(2) + x(8) + y(6) = +18 (0x12)
        val kfmiop = defs.first { it.tableName == "KFMIOP" }
        assertEquals(0x390004, kfmiop.xAxis!!.address)
        assertEquals(0x39000C, kfmiop.yAxis!!.address)
        assertEquals(0x390012, kfmiop.zAxis.address)

        // COM_AXIS AXIS_PTS at 0x809B2400 -> 0x3B2400 + 2 (UWORD count) = 0x3B2402
        val curve = defs.first { it.tableName == "KL_SHARED" }
        assertEquals(0x3B2402, curve.xAxis!!.address)
        assertEquals(0x391000, curve.zAxis.address)

        val xdf = A2lToXdfGenerator.generate(defs, title = "MED17 — test")
        assertTrue(xdf.contains("""lsbfirst="1""""), "MED17 XDF header defaults to little-endian")
        val (_, reparsed) = XdfParser.parseToList(ByteArrayInputStream(xdf.toByteArray()))
        assertEquals(3, reparsed.size)
        assertEquals(0x382500, reparsed.first { it.tableName == "KRKATE" }.zAxis.address)
    }

    @Test
    fun `TriCore fallback strips 0x80 and 0xA0 on TC1797 and maps unmapped TC1793 PFLASH1 while excluding 0xA RAM segments and ETK overlays`() {
        val tc1797And1793A2l = """
            /begin MOD_PAR "MED17"
              CPU_TYPE "TriCore"
              /begin MEMORY_SEGMENT EmuRamAF004000 "" CALIBRATION_VARIABLES RAM INTERN 0xAF004000 0x4000 -1 -1 -1 -1 -1
              /end MEMORY_SEGMENT
            /end MOD_PAR
            /begin MOD_COMMON ""
              BYTE_ORDER MSB_LAST
              ALIGNMENT_WORD 2
            /end MOD_COMMON
            /begin COMPU_METHOD CM "" RAT_FUNC "%1" "-" COEFFS 0 1 0 0 0 1 /end COMPU_METHOD
            /begin RECORD_LAYOUT KwU16 FNC_VALUES 1 UWORD ROW_DIR /end RECORD_LAYOUT
            /begin RECORD_LAYOUT SstU16 NO_AXIS_PTS_X 1 UWORD AXIS_PTS_X 2 UWORD INDEX_INCR DIRECT /end RECORD_LAYOUT
            /begin AXIS_PTS RAM_AXIS_A_SEG "" 0xAF004200 nmot_w SstU16 0 CM 4 0 8000 /end AXIS_PTS
            /begin CHARACTERISTIC KRKATE "" VALUE 0x80384120 KwU16 0 CM 0 1 /end CHARACTERISTIC
            /begin CHARACTERISTIC CW_UNCACHED "" VALUE 0xA0390002 KwU16 0 CM 0 1 /end CHARACTERISTIC
            /begin CHARACTERISTIC TC1793_UNMAPPED "" VALUE 0x80982500 KwU16 0 CM 0 1 /end CHARACTERISTIC
            /begin CHARACTERISTIC EMURAM_A_SEG "" VALUE 0xAF004100 KwU16 0 CM 0 1 /end CHARACTERISTIC
            /begin CHARACTERISTIC CURVE_WITH_RAM_AXIS "" CURVE 0x80384200 KwU16 0 CM 0 1
              /begin AXIS_DESCR COM_AXIS nmot_w CM 4 0 8000 AXIS_PTS_REF RAM_AXIS_A_SEG /end AXIS_DESCR
            /end CHARACTERISTIC
        """.trimIndent()

        val parsed = A2lParser.parse(tc1797And1793A2l)
        assertTrue(parsed.modCommon.isRamCharacteristic(0xAF004100L), "MOD_PAR RAM MEMORY_SEGMENT at 0xAF004000 must be recognized by isRamCharacteristic")
        assertTrue(parsed.modCommon.isRamCharacteristic(0xAF004200L))
        val defs = parsed.toTableDefinitions()
        assertEquals(setOf("KRKATE", "CW_UNCACHED", "TC1793_UNMAPPED"), defs.map { it.tableName }.toSet())
        assertEquals(0x384120, defs.first { it.tableName == "KRKATE" }.zAxis.address)
        assertEquals(0x390002, defs.first { it.tableName == "CW_UNCACHED" }.zAxis.address)
        assertEquals(0x382500, defs.first { it.tableName == "TC1793_UNMAPPED" }.zAxis.address)

        // Non-identity ETK emulation-RAM overlay (0x500000) placed ahead of ASAP1B_KWP2000 (0x380000) must be ignored
        val etkOverlayA2l = """
            /begin MOD_PAR "MED17.1.62"
              CPU_TYPE "TriCore"
              /begin MEMORY_SEGMENT Dst80980000 "" DATA FLASH INTERN 0x80980000 0x7FE74 -1 -1 -1 -1 -1
                /begin IF_DATA ETK
                  ADDRESS_MAPPING 0x80980000 0x500000 0x7FE74
                /end IF_DATA
                /begin IF_DATA ASAP1B_KWP2000
                  ADDRESS_MAPPING 0x80980000 0x380000 0x7FE74
                /end IF_DATA
              /end MEMORY_SEGMENT
            /end MOD_PAR
            /begin MOD_COMMON "" BYTE_ORDER MSB_LAST ALIGNMENT_WORD 2 /end MOD_COMMON
            /begin COMPU_METHOD CM "" RAT_FUNC "%1" "-" COEFFS 0 1 0 0 0 1 /end COMPU_METHOD
            /begin RECORD_LAYOUT KwU16 FNC_VALUES 1 UWORD ROW_DIR /end RECORD_LAYOUT
            /begin CHARACTERISTIC KRKATE "" VALUE 0x80982500 KwU16 0 CM 0 1 /end CHARACTERISTIC
        """.trimIndent()
        assertEquals(0x382500, A2lParser.parse(etkOverlayA2l).toTableDefinitions().single().zAxis.address)
    }
}
