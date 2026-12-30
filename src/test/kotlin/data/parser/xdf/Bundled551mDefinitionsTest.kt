package data.parser.xdf

import data.parser.bin.BinParser
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.project.MapAssignment
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.kfzw.Me7IatKnockSplit
import data.model.EcuPlatform
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.wdkugdn.WdkugdnSetup
import domain.port.CalibrationMapSlot
import ecu.registry.EcuModules
import replay.RawXdf
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The 551M definitions MxT ships (example/me7), read from the real files against the stock 8D0907551M-0002 BIN
 * (#192, #184, and KLAF for the WDKUGDN model of #161).
 *
 * Expected values are decoded here from the stock BIN's bytes (`xxd`) and Bosch's factors from the DAMOS
 * (C22mb31g.dam: KLAF l.18652 `$814766`, KFMDS l.17516 `$81E302`, KFDZK l.16908 `$81A1B3`, KFSWKFZK l.18004
 * `$81A273`, KFURL `/SPW` 0.3/65536, KUMSRL 1/128000) and the Funktionsrahmen (me7-raw.txt l.118564 KFMDS,
 * l.150967 KFDZK). Nothing is taken from MxT's own output.
 */
class Bundled551mDefinitionsTest {

    private companion object {
        const val XDF_2019 = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val XDF_2019_COPY = "example/me7/8D0907551M-20190711/8D0907551M-20190711.xdf"
        const val XDF_2017 = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"
        const val KP_2019 = "example/me7/kp/8D0907551M-20190711.kp"
        const val STOCK_BIN = "example/me7/bin/8D0907551M-0002.bin"

        val ALL = listOf(XDF_2019, XDF_2019_COPY, XDF_2017)
        val BOSCH_2019 = listOf(XDF_2019, XDF_2019_COPY)
    }

    private val bin: ByteArray by lazy { File(STOCK_BIN).readBytes() }

    private fun definitions(xdf: String): List<TableDefinition> =
        File(xdf).inputStream().use { XdfParser.parseToList(it).second }

    private fun read(xdf: String): List<Pair<TableDefinition, Map3d>> =
        BinParser.parseToList(ByteArrayInputStream(bin), definitions(xdf))

    private fun List<Pair<TableDefinition, Map3d>>.named(name: String) = filter { it.first.tableName == name }

    private fun List<Pair<TableDefinition, Map3d>>.single(name: String): Pair<TableDefinition, Map3d> =
        named(name).also { assertEquals(1, it.size, "$name tables: ${it.map { (d, _) -> d.tableDescription }}") }.single()

    private fun word(at: Int): Int = (bin[at].toInt() and 0xff) or ((bin[at + 1].toInt() and 0xff) shl 8)

    private fun assertClose(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(abs(expected - actual) <= tolerance, "$what: expected $expected, read $actual")

    // FZWWLRLN's description mentions KFZWWLNM, and its table sorts first.
    @Test
    fun `KFZWWLNM and its weight FZWWLRLN are each looked up as themselves`() {
        for (xdf in ALL) {
            val tables = read(xdf).sortedBy { it.first.tableName }
            assertEquals("KFZWWLNM", Me7IatKnockSplit.offsetMap(tables)?.first?.tableName, xdf)
            assertEquals("FZWWLRLN", Me7IatKnockSplit.weightMap(tables)?.first?.tableName, xdf)
        }
    }

    @Test
    fun `the 2019 XDF in the screenshot folder is the same file as the bundled one`() {
        assertTrue(File(XDF_2019).readBytes().contentEquals(File(XDF_2019_COPY).readBytes()))
    }

    // DAMOS l.18652: KLAF $814766, kind 4 (fixed axis), /SPW 74 u16 X/65536, /FKX 501, 0, 500 (raw 500..1000 * 0.001).
    // xxd -s 0x14766: [0] ff ff, [250] (0x1495a) f9 e1, [450] (0x14aea) ec 71, [500] (0x14b4e) cd 0c.
    @Test
    fun `KLAF is defined and read from the stock BIN at 0x14766`() {
        for (xdf in ALL) {
            val (def, map) = read(xdf).single("KLAF")
            assertEquals(0x14766, def.zAxis.address, "$xdf KLAF address")
            assertEquals(16, def.zAxis.sizeBits, xdf)
            assertEquals(501, map.xAxis.size, "$xdf KLAF breakpoints")
            assertEquals(501, map.zAxis.single().size, "$xdf KLAF values")
            assertClose(0.5, map.xAxis[0], 1e-6, "$xdf axis[0]")
            assertClose(0.75, map.xAxis[250], 1e-6, "$xdf axis[250]")
            assertClose(0.95, map.xAxis[450], 1e-6, "$xdf axis[450]")
            assertClose(1.0, map.xAxis[500], 1e-6, "$xdf axis[500]")
            val z = map.zAxis.single()
            assertClose(65535 / 65536.0, z[0], 1e-7, "$xdf KLAF[0]")
            assertClose(57849 / 65536.0, z[250], 1e-7, "$xdf KLAF[250]")
            assertClose(29164 / 65536.0, z[450], 1e-7, "$xdf KLAF[450]")
            assertClose(3277 / 65536.0, z[500], 1e-7, "$xdf KLAF[500]")
        }
    }

    // DAMOS KFURL /SPW: 0.3 / 65536 per count (max 0.2999954 at 65535). The word at 0x1BDCA is 0x5556 = 21846.
    @Test
    fun `KFURL of the 2019 XDF has Bosch's factor`() {
        for (xdf in BOSCH_2019) {
            val boschCopy = read(xdf).named("KFURL").single { !it.first.tableDescription.contains("2x value") }
            val raw = word(0x1BDCA)
            assertEquals(21846, raw)
            assertClose(raw * 0.3 / 65536, boschCopy.second.zAxis[0][0], 1e-9, "$xdf KFURL[0][0]")
            // the cam axis is raw / 512 (the six words at 0x1BDAA)
            val cam = (0 until 6).map { word(0x1BDAA + 2 * it) / 512.0 }
            for (i in cam.indices) assertClose(cam[i], boschCopy.second.yAxis[i], 1e-9, "$xdf KFURL cam[$i]")
        }
    }

    // DAMOS KUMSRL: u8 at 0x10D6C (0x86 = 134), 1/128000 in (kg/h)/(1/min)/%.
    @Test
    fun `KUMSRL in kg per hour has Bosch's factor`() {
        for (xdf in BOSCH_2019) {
            val constants = definitions(xdf).filter { it.tableName == "KUMSRL" && it.zAxis.unit.startsWith("(kg/h)") }
            assertEquals(1, constants.size, xdf)
            val value = BinParser.parseToList(ByteArrayInputStream(bin), constants).single().second.zAxis[0][0]
            assertEquals(134, bin[0x10D6C].toInt() and 0xff)
            assertClose(134 / 128000.0, value, 1e-12, "$xdf KUMSRL")
        }
    }

    // BIN 0x1BD0A: counts 06 00 | 0a 00 = 6 cam rows x 10 speeds (the DAMOS gives the same). The cam axis is raw / 512.
    @Test
    fun `both KFPRG views show all 6 rows`() {
        assertEquals(6, word(0x1BD0A))
        assertEquals(10, word(0x1BD0C))
        for (xdf in BOSCH_2019) {
            val kfprg = read(xdf).named("KFPRG")
            assertEquals(2, kfprg.size, "$xdf KFPRG views")
            for ((def, map) in kfprg) {
                val what = "$xdf ${def.tableDescription.lines().last()}"
                assertEquals(6, def.zAxis.rowCount, "$what rows")
                assertEquals(6, map.zAxis.size, "$what z rows")
                assertEquals(6, map.yAxis.size, "$what cam axis")
                for (i in 0 until 6) assertClose(word(0x1BD0E + 2 * i) / 512.0, map.yAxis[i], 1e-9, "$what cam[$i]")
                // The plain copy is Bosch's exact 1/25.6 (#192); the "1/2 value" copy keeps the 5120-sensor 0.078126.
                assertClose(word(0x1BD2E + 20 * 2) * (if (def.tableDescription.contains("1/2 value")) 0.078126 else 0.0390625),
                    map.zAxis[2][0], 1e-6, "$what [2][0]")
            }
        }
    }

    // DAMOS /SPW 259 "100/65536": u16 100/65536 %. The row 0 words are 4693, 4631, 4536, ... (xxd -s 0x1e302).
    // DAMOS l.17516 $81E302, SPX SNM16OPUW (16 speeds), SPY SRL11OPUW (11 loads): the axes KFMIOP and KFZWOP use.
    @Test
    fun `KFMDS sits on KFMIOP's axes and reads the stock values`() {
        val expectedRow0 = listOf(4693, 4631, 4536, 4468, 4304, 4128, 3991, 3871, 3810, 3765, 3757)
        for (xdf in ALL) {
            val (def, map) = read(xdf).single("KFMDS")
            val kfmiop = definitions(xdf).single { it.tableName == "KFMIOP" }
            assertEquals(0x1E302, def.zAxis.address, xdf)
            assertEquals(16, def.zAxis.sizeBits, xdf)
            assertEquals(16, def.zAxis.rowCount, xdf)
            assertEquals(11, def.zAxis.columnCount, xdf)
            assertEquals(kfmiop.xAxis!!.address, def.xAxis!!.address, "$xdf load axis")
            assertEquals(kfmiop.yAxis!!.address, def.yAxis!!.address, "$xdf rpm axis")
            assertEquals(expectedRow0, (0 until 11).map { word(0x1E302 + 2 * it) })
            for (c in 0 until 11) assertClose(expectedRow0[c] * 100 / 65536.0, map.zAxis[0][c], 1e-6, "$xdf KFMDS[0][$c]")
            assertClose(7.16095, map.zAxis[0][0], 1e-5, "$xdf KFMDS[0][0] in %")
        }
    }

    // DAMOS l.16908 KFDZK $81A1B3, /SPW 442 s8 0.75 "grad KW", SPX SNM16ZUUB, SPY SRL12ZUUB; xxd -s 0x1a1b3: all 00 in row 0.
    // DAMOS l.18004 KFSWKFZK $81A273, /SPW 450 u8, phys = -0.75 * raw; xxd -s 0x1a273: row 0 is 0x80 (128) = -96.
    @Test
    fun `KFDZK and KFSWKFZK sit on KFZW's 8-bit axes and read the stock values`() {
        for (xdf in ALL) {
            val tables = read(xdf)
            val (dzk, dzkMap) = tables.single("KFDZK")
            val (sw, swMap) = tables.single("KFSWKFZK")
            val zwms = definitions(xdf).single { it.tableName == "KFZWMS" } // the other SRL12ZUUB / SNM16ZUUB sharer
            assertEquals(0x1A1B3, dzk.zAxis.address, xdf)
            assertEquals(0x1A273, sw.zAxis.address, xdf)
            for (d in listOf(dzk, sw)) {
                assertEquals(8, d.zAxis.sizeBits, "$xdf ${d.tableName}")
                assertEquals(16, d.zAxis.rowCount, "$xdf ${d.tableName}")
                assertEquals(12, d.zAxis.columnCount, "$xdf ${d.tableName}")
                assertEquals(zwms.xAxis!!.address, d.xAxis!!.address, "$xdf ${d.tableName} load axis")
                assertEquals(zwms.yAxis!!.address, d.yAxis!!.address, "$xdf ${d.tableName} rpm axis")
            }
            assertTrue(dzk.zAxis.isSigned, "$xdf KFDZK is signed (DAMOS /SPW 442 is s8)")
            assertTrue(!sw.zAxis.isSigned, "$xdf KFSWKFZK is unsigned (DAMOS /SPW 450 is u8)")
            for (c in 0 until 12) {
                assertEquals(0, bin[0x1A1B3 + c].toInt(), "KFDZK row 0 byte $c")
                assertClose(0.0, dzkMap.zAxis[0][c], 1e-9, "$xdf KFDZK[0][$c]")
                assertEquals(128, bin[0x1A273 + c].toInt() and 0xff, "KFSWKFZK row 0 byte $c")
                assertClose(-96.0, swMap.zAxis[0][c], 1e-9, "$xdf KFSWKFZK[0][$c]")
            }
        }
    }

    // #184: a write of KFMIOP's axes (or KFZW's) resamples every map on them. The new maps join the group by storage.
    @Test
    fun `the new maps join the shared axis groups`() {
        for (xdf in ALL) {
            val defs = definitions(xdf)
            val kfmiop = defs.first { it.tableName == "KFMIOP" }
            val kfmiopSharers = BinWriter.sharedAxisSiblings(kfmiop, defs).map { it.tableName }.toSet()
            assertTrue("KFMDS" in kfmiopSharers, "$xdf KFMIOP's axes are shared with $kfmiopSharers")
            assertTrue("KFZWOP" in kfmiopSharers, xdf)

            val zwms = defs.first { it.tableName == "KFZWMS" }
            val zwSharers = BinWriter.sharedAxisSiblings(zwms, defs).map { it.tableName }.toSet()
            assertTrue("KFDZK" in zwSharers && "KFSWKFZK" in zwSharers, "$xdf KFZWMS's axes are shared with $zwSharers")
        }
        val defs = definitions(XDF_2019)
        val kfzw8 = defs.first { it.tableName == "KFZW" && it.xAxis!!.address == 0x100FF }
        val sharers = BinWriter.sharedAxisSiblings(kfzw8, defs).map { it.tableName }.toSet()
        assertTrue("KFDZK" in sharers && "KFSWKFZK" in sharers, "the 8-bit KFZW's axes are shared with $sharers")
    }

    /**
     * The 2017 XDFs, the 2019 KP and the 2019 XDF with the 16-bit KFLDHBN take these axes from another place than the
     * ECU's code (the DAMOS, DamosW2Known); the 2019 XDF has them right. In the stock BIN every place here has its count
     * in front (`xxd -s 0x12AB4 -l 18`: 08 00, a0 0f 70 17 40 1f ...), as ME7 reads it.
     */
    private fun assertEcuAxes(tables: List<Pair<TableDefinition, Map3d>>, what: String) = RawXdf.ECU_AXES.forEach { axis ->
        val maps = tables.map { it.first }.filter { it.tableName == axis.name && it.zAxis.address == axis.map }
        assertTrue(maps.isNotEmpty(), "$what has no ${axis.name}")
        for (definition in maps) {
            val places = listOfNotNull(definition.xAxis, definition.yAxis).map { it.address }
            assertTrue(axis.right in places && axis.wrong !in places, "$what: ${axis.name}'s axes are at ${places.map { it.toString(16) }}")
        }
    }

    @Test
    fun `every bundled definition reads its axes where the ECU does`() {
        for (xdf in ALL) assertEcuAxes(read(xdf), xdf)
        assertEcuAxes(BinParser.parseToList(ByteArrayInputStream(bin), KpDefinitionAdapter.toTableDefinitions(KpHintParser.parseFileDefinitions(File(KP_2019)))), KP_2019)
    }

    // DAMOS FZWWLRLN $811DF3: u8, /SPW 63 (1.992 at 255, so X/128), rpm from SNM12ESUB $810096 and load from
    // SRL06ESUB $8100E1 (count, then the bytes: x 40 rpm and x 0.75 %). The ECU weighs KFZWWLNM with it, me7-raw.txt
    // lines 151482 and 151556.
    @Test
    fun `FZWWLRLN weighs KFZWWLNM, on its rpm axis, in every bundled definition`() {
        val xdfs = ALL + "binaries/me7/8D0907551M-0002.xdf" + "binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf"
        val bins = mapOf("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf" to "binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
        assertEquals(12, bin[0x10096].toInt())
        assertEquals(6, bin[0x100E1].toInt())
        for (xdf in xdfs) {
            val bytes = bins[xdf]?.let { File(it).readBytes() } ?: bin
            val tables = BinParser.parseToList(ByteArrayInputStream(bytes), definitions(xdf))
            val (def, map) = tables.single("FZWWLRLN")
            assertEquals(0x11DF3, def.zAxis.address, xdf)
            assertEquals(12, map.zAxis.size, "$xdf rpm rows")
            assertEquals(6, map.zAxis[0].size, "$xdf load columns")
            for (i in 0 until 6) assertClose((bytes[0x100E2 + i].toInt() and 0xff) * 0.75, map.xAxis[i], 1e-9, "$xdf load[$i]")
            for (i in 0 until 12) assertClose((bytes[0x10097 + i].toInt() and 0xff) * 40.0, map.yAxis[i], 1e-9, "$xdf rpm[$i]")
            for (r in 0 until 12) for (c in 0 until 6)
                assertClose((bytes[0x11DF3 + r * 6 + c].toInt() and 0xff) / 128.0, map.zAxis[r][c], 1e-9, "$xdf [$r][$c]")
            // The stock map weighs fully only at its highest load breakpoint, 90 %.
            assertEquals(listOf(0.0, 0.0, 0.0, 0.5, 0.75, 1.0), map.zAxis[0].toList(), xdf)
            assertEquals(90.0, map.xAxis[5], 1e-9, xdf)
            assertEquals(def.yAxis!!.address, tables.single("KFZWWLNM").first.yAxis!!.address, "$xdf shared rpm axis")
        }
    }

    // The words at 0x12AB6 are 4000, 6000, 8000, 10000, 12000, 16000, 20000 and 24000, in quarters of an rpm.
    @Test
    fun `KFTARX of the 2017 XDF is shown at the engine speeds the ECU uses`() {
        assertEquals(listOf(1000.0, 1500.0, 2000.0, 2500.0, 3000.0, 4000.0, 5000.0, 6000.0), read(XDF_2017).single("KFTARX").second.yAxis.toList())
    }

    @Test
    fun `in a BIN of other software the axes stay as the definition has them`() {
        val other = bin.copyOf().also { it[0x10084] = 7 } // the count of the engine speeds at 0x10085
        val kftarx = BinParser.parseToList(ByteArrayInputStream(other), definitions(XDF_2017)).single("KFTARX")
        assertEquals(0x15FD8, kftarx.first.yAxis!!.address)
    }

    /**
     * DAMOS KFURL /SPW is 0.3 / 65536 %/hPa per count, and a definition for the 5120 hPa sensor has half of it: rounded to
     * 0.000003, 31 % high, in the 2019 XDF and to 0.0000025 in the 2017 one, which has no other. The word at 0x1BDCA is 21846.
     */
    @Test
    fun `KFURL has Bosch's factor, or half of it for the 5120 sensor, in every bundled definition`() {
        for (xdf in ALL) for ((definition, map) in read(xdf).named("KFURL")) {
            val doubled = xdf == XDF_2017 || "2x value" in definition.tableDescription
            assertClose((if (doubled) 0.15 else 0.3) / 65536 * 21846, map.zAxis[0][0], 1e-9, "$xdf ${definition.tableDescription}")
        }
    }

    @Test
    fun `Simulate and the Optimizer read the 5120 file's KFURL as 0_1 whichever of the two Setup names`() {
        val file = File("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin").readBytes()
        assertEquals(43692, (file[0x1BDCA].toInt() and 0xff) or ((file[0x1BDCB].toInt() and 0xff) shl 8))
        val tables = BinParser.parseToList(ByteArrayInputStream(file), definitions(XDF_2019))
        val picks = tables.named("KFURL").also { assertEquals(2, it.size) }
        for (pick in picks) {
            val setup = mapOf(CalibrationMapSlot.KFURL.storageKey to MapAssignment(pick.first.tableName, pick.first.tableDescription, pick.first.zAxis.unit))
            val simulated = EcuCalibrationSnapshot.fromMapList(tables, EcuPlatform.ME7, "5120", hack5120 = true, selectedMaps = setup)
            assertClose(43692 * 0.15 / 65536, simulated.kfurl!!.zAxis[0][0], 1e-9, "Simulate, ${pick.first.tableDescription}")
            val optimized = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog.normalizeOptimizerMaps(
                mapList = tables, kfldimxPair = null, kfurlPair = pick, hack5120 = true, selectedMaps = setup
            )
            assertClose(43692 * 0.15 / 65536, optimized.kfurlForAnalysis!!.zAxis[0][0], 1e-9, "Optimizer, ${pick.first.tableDescription}")
        }
    }

    /**
     * The 2017 XDF lists KFURL and KFPRG only for the 5120 hPa sensor, at half and twice the ECU's scale. The stock file's
     * first cells are 21846 and 3456 counts: 21846 x 0.3 / 65536 = 0.1 %/hPa and 3456 x 0.039063 = 135 hPa. In the 5120
     * file they are 43692 and 1728, and the definition's own scale is right.
     */
    @Test
    fun `KFURL and KFPRG listed only for the 5120 sensor are read in the ECU's scale in a stock file`() {
        for ((file, hack5120) in listOf(STOCK_BIN to false, "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin" to true)) {
            val tables = BinParser.parseToList(File(file).inputStream(), definitions(XDF_2017))
            val simulated = EcuCalibrationSnapshot.fromMapList(tables, EcuPlatform.ME7, "car", hack5120 = hack5120)
            val optimized = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog.normalizeOptimizerMaps(
                mapList = tables, kfldimxPair = null, kfurlPair = tables.single("KFURL"), hack5120 = hack5120
            )
            val setup = WdkugdnSetup.resolve(tables, null, null)
            val wdkugdn = setup.inputs(tables.single("WDKUGDN").second, tables.single("KFWDKMSN").second, hack5120)!!
            for ((tool, map) in listOf("Simulate" to simulated.kfurl!!, "Optimizer" to optimized.kfurlForAnalysis!!, "WDKUGDN" to wdkugdn.kfurl))
                assertClose(21846 * 0.3 / 65536, map.zAxis[0][0], 1e-9, "$tool, KFURL of $file")
            for ((tool, map) in listOf("Simulate" to simulated.kfprg!!, "WDKUGDN" to wdkugdn.kfprg))
                assertClose(3456 * 0.039063, map.zAxis[0][0], 1e-9, "$tool, KFPRG of $file")
            assertEquals(1013.0, wdkugdn.referencePvdkHpa, file)
            val listed = tables.single("KFURL").second.zAxis[0][0]
            assertClose(21846 * 0.3 / 65536, optimized.normalizeKfurlScalar(listed, listed), 1e-9, "the Optimizer's one KFURL of $file")
            if (!hack5120) assertClose(0.2, optimized.normalizeKfurlScalar(0.2, listed), 1e-9, "a KFURL typed by hand")
        }
    }

    /** 0.1 %/hPa is 43690.7 counts of 0.15 / 65536, rounded to nearest count 43691. */
    @Test
    fun `a KFURL written through the 5120 definition is stored in Bosch's counts`() {
        val definition = definitions(XDF_2019).single { it.tableName == "KFURL" && "2x value" in it.tableDescription }
        assertClose(43691 * 0.15 / 65536, BinWriter.storedValue(definition.zAxis, 0.1), 1e-12, "0.1 %/hPa")
    }
}
