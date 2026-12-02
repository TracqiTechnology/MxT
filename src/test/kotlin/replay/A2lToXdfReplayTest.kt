package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import data.parser.a2l.A2lCalibrationParser
import data.parser.xdf.XdfParser
import data.preferences.a2l.A2lFilePreferences
import data.preferences.xdf.XdfFilePreferences
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.screens.a2ltoxdf.A2lToXdfScreen
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * A2L → XDF on the MED9 DAMOS A2L `example/med9/a2l/D915A_N43J050.A2L` (0261S02469, private).
 * The A2L is loaded the way Configuration → "A2L Calibration File" loads it
 * ([A2lFilePreferences] → the app's own [A2lCalibrationParser]); the XDF is generated through
 * the screen's button and then opened through [XdfFilePreferences] / [XdfParser].
 *
 * Counts (A2L text, script that also accepts `""` escaped quotes in descriptions):
 *   `/begin CHARACTERISTIC` = 9471, all unique: VALUE 6346, CURVE 1051 (1 AXIS_DESCR each),
 *   MAP 690 (2 each), VAL_BLK 1373 and ASCII 11 (not converted) → 6346 + 1051 + 690 = **8087 maps**.
 *
 * KFMIOP (A2L text):
 * ```
 * /begin CHARACTERISTIC KFMIOP "Kennfeld optimales Motormoment" MAP 0x1CD66A
 *     KfAxUwAyUwSstxUwSstyUwWUw 99.99847 rel_uw_b100 0.00 99.99847
 *   AXIS_DESCR STD_AXIS nmot_w         nmot_uw_q0p25   16 pts   0 … 16383.75
 *   AXIS_DESCR STD_AXIS rl_w           rel_uw_q0p0234  11 pts   0 … 1535.977
 * RECORD_LAYOUT KfAxUwAyUwSstxUwSstyUwWUw: NO_AXIS_PTS_X 1 UWORD, NO_AXIS_PTS_Y 2 UWORD,
 *   AXIS_PTS_X 3 UWORD, AXIS_PTS_Y 4 UWORD, FNC_VALUES 5 UWORD COLUMN_DIR   (big-endian)
 * COMPU_METHODs (RAT_FUNC COEFFS a b c d e f → P = (f·INT − c)/b when a = d = e = 0):
 *   nmot_uw_q0p25   0 1 0 0 0 0.25    → P = 0.25·INT
 *   rel_uw_q0p0234  0 32 0 0 0 0.75   → P = 0.75/32·INT = 0.0234375·INT
 *   rel_uw_b100     0 65536 0 0 0 100 → P = 100/65536·INT = 0.00152587890625·INT
 * ```
 * Layout from 0x1CD66A: counts UWORD+UWORD = 4 bytes → x axis 0x1CD66E (16 × 2 = 32 bytes) →
 * y axis 0x1CD68E (11 × 2 = 22 bytes) → z values 0x1CD6A4 (16 × 11 × 2 = 352 bytes);
 * 4 + 32 + 22 + 352 = 410 = the A2L's own `IF_DATA … 0x5CD66A 410`. Column-major z → flag 0x04.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class A2lToXdfReplayTest : ReplayTestBase() {

    private val temps = mutableListOf<File>()

    private fun tempDir(): File = File.createTempFile("mxt-w12-", "").also { it.delete(); it.mkdirs(); temps += it }

    /** A copy of [source] named [name] in its own temp dir, so file names on screen are the real ones. */
    private fun tempCopy(source: File, name: String = source.name): File {
        assertTrue(source.isFile, "Fixture missing: ${source.absolutePath}")
        return File(tempDir(), name).also { source.copyTo(it, overwrite = true) }
    }

    @AfterTest
    fun releaseA2l() {
        // The A2L's definitions would otherwise stay merged into BinParser.mapList for every
        // later test in this JVM (the A2L parser has no stop hook).
        A2lFilePreferences.clear()
        XdfFilePreferences.clear()
        awaitFlow(A2lCalibrationParser.tableDefinitions, "A2L definitions released") { it.isEmpty() }
        temps.forEach { it.deleteRecursively() }; temps.clear()
    }

    private val a2lSource get() = PrivateTestData.file("example/med9/a2l/D915A_N43J050.A2L")

    private class AxisFacts(val id: String, val address: Long, val bits: Int, val rows: Int, val cols: Int, val flags: Int, val factor: Double) {
        fun describe() = "0x%X %dbit %dx%d flags 0x%02X".format(address, bits, rows, cols, flags)
    }

    /** KFMIOP's three axes as written in a generated XDF (our own XML read, not MxT's XDF parser). */
    private fun kfmiopAxes(xdf: File): Map<String, AxisFacts> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xdf)
        val tables = doc.getElementsByTagName("XDFTABLE")
        for (i in 0 until tables.length) {
            val table = tables.item(i) as org.w3c.dom.Element
            if (table.getElementsByTagName("title").item(0).textContent != "KFMIOP") continue
            val out = linkedMapOf<String, AxisFacts>()
            val axes = table.getElementsByTagName("XDFAXIS")
            for (j in 0 until axes.length) {
                val ax = axes.item(j) as org.w3c.dom.Element
                val data = ax.getElementsByTagName("EMBEDDEDDATA").item(0) as org.w3c.dom.Element
                val eq = (ax.getElementsByTagName("MATH").item(0) as org.w3c.dom.Element).getAttribute("equation")
                // Equations are linear: "X", "X * f" (compared numerically, not as strings).
                val factor = if (eq.trim() == "X") 1.0 else Regex("""^X \* ([0-9.eE+-]+)$""").find(eq.trim())?.groupValues?.get(1)?.toDouble()
                    ?: fail("Unexpected equation \"$eq\"")
                out[ax.getAttribute("id")] = AxisFacts(
                    ax.getAttribute("id"),
                    data.getAttribute("mmedaddress").removePrefix("0x").toLong(16),
                    data.getAttribute("mmedelementsizebits").toInt(),
                    data.getAttribute("mmedrowcount").toInt(),
                    data.getAttribute("mmedcolcount").toInt(),
                    data.getAttribute("mmedtypeflags").removePrefix("0x").toInt(16),
                    factor
                )
            }
            return out
        }
        fail("No KFMIOP table in ${xdf.name}")
    }

    private fun assertKfmiopAxes(axes: Map<String, AxisFacts>) {
        val x = axes.getValue("x"); val y = axes.getValue("y"); val z = axes.getValue("z")
        // x: nmot_w, 16 UWORD at 0x1CD66A + 4, flags 0 (unsigned, big-endian, row-major), factor 0.25
        assertEquals("0x1CD66E 16bit 1x16 flags 0x00", x.describe(), "KFMIOP x axis")
        assertEquals(0.25, x.factor, 1e-12)
        // y: rl_w, 11 UWORD at 0x1CD66E + 32, factor 0.75/32
        assertEquals("0x1CD68E 16bit 1x11 flags 0x00", y.describe(), "KFMIOP y axis")
        assertEquals(0.0234375, y.factor, 1e-12)
        // z: 11 rows (y) × 16 cols (x) UWORD at 0x1CD68E + 22, column-major (0x04), factor 100/65536
        assertEquals("0x1CD6A4 16bit 11x16 flags 0x04", z.describe(), "KFMIOP z values")
        assertEquals(100.0 / 65536.0, z.factor, 1e-12)
    }

    @Test
    fun generatedXdfHoldsKfmiopAtTheA2lAddressesAndOpensInTheApp() {
        val a2l = tempCopy(a2lSource)
        val xdfOut = File(tempDir(), "D915A_N43J050.xdf")
        val chooser = FakeFileChooser(saveAnswers = listOf(xdfOut))

        A2lFilePreferences.setFile(a2l)
        awaitFlow(A2lCalibrationParser.tableDefinitions, "A2L definitions of ${a2l.name} (KFMIOP)", 150_000) { defs ->
            defs.any { it.tableName == "KFMIOP" }
        }

        runComposeUiTest(testTimeout = 5.minutes) {
            setContentWithChooser(chooser) { A2lToXdfScreen() }
            assertShows("9471 CHARACTERISTICs → 8087 calibration maps")
            click("Generate & Save XDF")
            awaitText("Saved D915A_N43J050.xdf — 8087 maps written.", timeoutMs = 120_000)
        }
        assertEquals(listOf<String?>("D915A_N43J050.xdf"), chooser.saveSuggestions, "suggested file name")
        assertTrue(xdfOut.length() > 0, "The XDF was not written")

        // On disk, against the A2L (see class KDoc).
        assertKfmiopAxes(kfmiopAxes(xdfOut))

        // Open the generated XDF the way the XDF picker does and read what the app parsed.
        val opened = File(tempDir(), "opened.xdf").also { xdfOut.copyTo(it) }
        XdfFilePreferences.setFile(opened)
        val defs = awaitFlow(XdfParser.tableDefinitions, "XdfParser definitions of the generated XDF", 150_000) { d ->
            d.any { it.tableName == "KFMIOP" && it.zAxis.address == 0x1CD6A4 }
        }
        val kfmiop = defs.first { it.tableName == "KFMIOP" }
        assertEquals(8087, defs.size, "tables the app parsed from the generated XDF")
        assertEquals(listOf(0x1CD66E, 16, 16), listOf(kfmiop.xAxis!!.address, kfmiop.xAxis!!.sizeBits, kfmiop.xAxis!!.indexCount))
        assertEquals(listOf(0x1CD68E, 16, 11), listOf(kfmiop.yAxis!!.address, kfmiop.yAxis!!.sizeBits, kfmiop.yAxis!!.indexCount))
        assertEquals<List<Any>>(listOf(0x1CD6A4, 16, 176, true), listOf(kfmiop.zAxis.address, kfmiop.zAxis.sizeBits, kfmiop.zAxis.indexCount, kfmiop.zAxis.isColumnMajor))
        assertTrue(!kfmiop.zAxis.lsbFirst && !kfmiop.xAxis!!.lsbFirst, "MED9 axes must be big-endian")
    }

    /**
     * What a pair must satisfy before the A2L's addresses can be trusted on a BIN:
     * the A2L's `EPK` string sits in the BIN at the A2L's `ADDR_EPK`, and the BIN holds KFMIOP's
     * axis counts (`00 10 00 0b` = 16 x-points, 11 y-points) at KFMIOP's A2L address.
     * Returns the reasons the pair does not match (empty = it matches).
     */
    private fun a2lBinMismatches(a2l: File, bin: File): List<String> {
        val text = a2l.readText(Charsets.ISO_8859_1)
        val epkAddr = Regex("""ADDR_EPK\s+(0x[0-9A-Fa-f]+)""").find(text)?.groupValues?.get(1)?.let { java.lang.Long.decode(it) }
            ?: return listOf("A2L has no ADDR_EPK")
        val epk = Regex("""\bEPK\s+"([^"]*)"""").find(text)?.groupValues?.get(1) ?: return listOf("A2L has no EPK")
        val kfmiop = Regex("""/begin CHARACTERISTIC\s+KFMIOP\s+"[^"]*"\s+MAP\s+(0x[0-9A-Fa-f]+)""").find(text)?.groupValues?.get(1)
            ?.let { java.lang.Long.decode(it) } ?: return listOf("A2L has no KFMIOP MAP")
        val problems = mutableListOf<String>()
        val inBin = String(readBinBytes(bin, epkAddr, 80), Charsets.ISO_8859_1).substringBefore('\u0000')
        if (inBin != epk) problems += "EPK at 0x%X: A2L \"%s\" but BIN \"%s\"".format(epkAddr, epk, inBin)
        val counts = readBinBytes(bin, kfmiop, 4).joinToString(" ") { "%02x".format(it) }
        if (counts != "00 10 00 0b") problems += "KFMIOP axis counts at 0x%X: expected 00 10 00 0b but BIN has %s".format(kfmiop, counts)
        return problems
    }

    /**
     * Open item: no BIN in the repo matches an available A2L. The only MED9 BIN
     * (`example/med9/MED9_STOCK.bin`) is software D915A_44D000 (EPK at 0x1C21F0 is
     * `55/1/MED91/5/4420.01//D915A_44D000/D915A_44D000/220607/`), the A2L is D915A_N43J050
     * (`57/1/MED91/5/4420.01//D915A_N43J050/D915A_N43J050/060906/`), and
     * `xxd -s 0x1CD66A -l 8 MED9_STOCK.bin` is `0000 0000 0010 000b`: the axis counts sit 4 bytes
     * later, at 0x1CD66E. The check must say so; when a matching pair exists, add it as one more
     * case that first passes [a2lBinMismatches] and then reads KFMIOP through the generated XDF.
     */
    @Test
    fun theA2lAndTheMed9BinAreReportedAsAMismatchedPair() {
        val problems = a2lBinMismatches(a2lSource, File(PROJECT_ROOT, "example/med9/MED9_STOCK.bin"))
        assertEquals(
            listOf(
                "EPK at 0x1C21F0: A2L \"57/1/MED91/5/4420.01//D915A_N43J050/D915A_N43J050/060906/\" but BIN \"55/1/MED91/5/4420.01//D915A_44D000/D915A_44D000/220607/\"",
                "KFMIOP axis counts at 0x1CD66A: expected 00 10 00 0b but BIN has 00 00 00 00"
            ),
            problems
        )
    }

    @Test
    fun aWinolsKpAsTheA2lShowsItsParseErrorAndCannotGenerate() {
        // `xxd -l 16 example/me7/kp/8D0907551M-20190711.kp` = 0b00 0000 5769 6e4f 4c53 2046 696c 6500 = "WinOLS File"
        val disguised = tempCopy(File(PROJECT_ROOT, "example/me7/kp/8D0907551M-20190711.kp"), "not_an_a2l.a2l")
        A2lFilePreferences.setFile(disguised)
        awaitFlow(A2lCalibrationParser.parseError, "parse error of ${disguised.name}") { it != null }

        runComposeUiTest {
            setContentWithChooser(FakeFileChooser()) { A2lToXdfScreen() }
            assertShows("Parse error: This is a WinOLS KP file, not an A2L. Import it through the KP map-pack workflow.")
            onNodeWithText("Generate & Save XDF").assertIsNotEnabled()
        }
    }
}
