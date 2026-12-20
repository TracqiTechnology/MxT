package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import org.junit.jupiter.api.Assumptions.assumeTrue
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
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
 * (through `TestCarFixture` / `StoreCalibrationRepository`); the XDF is generated through
 * the screen's button and then opened through `StoreCalibrationRepository`.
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
    private var a2lFixture: TestCarFixture? = null

    private fun tempDir(): File = File.createTempFile("mxt-w12-", "").also { it.delete(); it.mkdirs(); temps += it }

    /** A copy of [source] named [name] in its own temp dir, so file names on screen are the real ones. */
    private fun tempCopy(source: File, name: String = source.name): File {
        assertTrue(source.isFile, "Fixture missing: ${source.absolutePath}")
        return File(tempDir(), name).also { source.copyTo(it, overwrite = true) }
    }

    private fun openA2lFixture(a2l: File): TestCarFixture {
        a2lFixture?.close()
        val f = TestCarFixture()
        a2lFixture = f
        ReplayHarness.setActiveFixture(f)
        f.openCar(
            family = EcuPlatform.MED9,
            bin = null,
            a2l = a2l,
            awaitParse = false,
            awaitDefinitions = false,
        )
        return f
    }

    @AfterTest
    fun releaseA2l() {
        a2lFixture?.let { f ->
            if (ReplayHarness.activeFixture === f) ReplayHarness.setActiveFixture(null)
            f.close()
        }
        a2lFixture = null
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

    /** [x], [y], [z] = hand-computed table addresses (A2L KFMIOP address + 4, + 32, + 22), see the class KDoc. */
    private class Kfmiop(val file: String, val characteristics: Int, val maps: Int, val a2l: Long, val x: Long, val y: Long, val z: Long)

    private fun assertKfmiopAxes(k: Kfmiop, axes: Map<String, AxisFacts>) {
        val xa = axes.getValue("x"); val ya = axes.getValue("y"); val za = axes.getValue("z")
        // x: nmot_w, 16 UWORD at A2L address + 4, flags 0 (unsigned, big-endian, row-major), factor 0.25
        assertEquals("0x%X 16bit 1x16 flags 0x00".format(k.x), xa.describe(), "KFMIOP x axis of ${k.file}")
        assertEquals(0.25, xa.factor, 1e-12)
        // y: rl_w, 11 UWORD at x + 32, factor 0.75/32
        assertEquals("0x%X 16bit 1x11 flags 0x00".format(k.y), ya.describe(), "KFMIOP y axis of ${k.file}")
        assertEquals(0.0234375, ya.factor, 1e-12)
        // z: 11 rows (y) × 16 cols (x) UWORD at y + 22, column-major (0x04), factor 100/65536
        assertEquals("0x%X 16bit 11x16 flags 0x04".format(k.z), za.describe(), "KFMIOP z values of ${k.file}")
        assertEquals(100.0 / 65536.0, za.factor, 1e-12)
    }

    /**
     * Load [k]'s A2L as Configuration does, generate the XDF through the screen, check the written
     * KFMIOP against the A2L, then open that XDF in the app and check what the app parsed.
     */
    private fun generateAndReopen(k: Kfmiop, a2l: File) {
        val xdfName = File(k.file).nameWithoutExtension + ".xdf"
        val xdfOut = File(tempDir(), xdfName)
        val chooser = FakeFileChooser(saveAnswers = listOf(xdfOut))

        val f = openA2lFixture(a2l)
        awaitFlow(f.calibration.state, "A2L definitions of ${a2l.name} (KFMIOP)", 150_000) { state ->
            state.a2lDefinitions.any { it.tableName == "KFMIOP" }
        }

        runComposeUiTest(testTimeout = 5.minutes) {
            setContentWithChooser(chooser) { A2lToXdfScreen() }
            assertShows("${k.characteristics} CHARACTERISTICs → ${k.maps} calibration maps")
            click("Generate & Save XDF")
            awaitText("Saved $xdfName — ${k.maps} maps written.", timeoutMs = 120_000)
        }
        assertEquals(listOf<String?>(a2l.nameWithoutExtension + ".xdf"), chooser.saveSuggestions, "suggested file name")
        assertTrue(xdfOut.length() > 0, "The XDF was not written")

        // On disk, against the A2L (see class KDoc).
        assertKfmiopAxes(k, kfmiopAxes(xdfOut))

        // Open the generated XDF the way the XDF picker does and read what the app parsed.
        val opened = File(tempDir(), "opened.xdf").also { xdfOut.copyTo(it) }
        val defs = TestCarFixture().use { xdfFixture ->
            xdfFixture.openCar(
                family = EcuPlatform.MED9,
                bin = null,
                xdf = opened,
                awaitParse = false,
                awaitDefinitions = false,
            )
            awaitFlow(xdfFixture.calibration.state, "XDF definitions of the generated XDF", 150_000) { state ->
                state.xdfDefinitions.any { it.tableName == "KFMIOP" && it.zAxis.address == k.z.toInt() }
            }.xdfDefinitions
        }
        val kfmiop = defs.first { it.tableName == "KFMIOP" }
        assertEquals(k.maps, defs.size, "tables the app parsed from the generated XDF")
        assertEquals(listOf(k.x.toInt(), 16, 16), listOf(kfmiop.xAxis!!.address, kfmiop.xAxis!!.sizeBits, kfmiop.xAxis!!.indexCount))
        assertEquals(listOf(k.y.toInt(), 16, 11), listOf(kfmiop.yAxis!!.address, kfmiop.yAxis!!.sizeBits, kfmiop.yAxis!!.indexCount))
        assertEquals<List<Any>>(listOf(k.z.toInt(), 16, 176, true), listOf(kfmiop.zAxis.address, kfmiop.zAxis.sizeBits, kfmiop.zAxis.indexCount, kfmiop.zAxis.isColumnMajor))
        assertTrue(!kfmiop.zAxis.lsbFirst && !kfmiop.xAxis!!.lsbFirst, "MED9 axes must be big-endian")
    }

    @Test
    fun generatedXdfHoldsKfmiopAtTheA2lAddressesAndOpensInTheApp() {
        generateAndReopen(Kfmiop("D915A_N43J050.A2L", 9471, 8087, 0x1CD66A, 0x1CD66E, 0x1CD68E, 0x1CD6A4), tempCopy(a2lSource))
    }

    /**
     * Full scope: the other parseable MED9 DAMOS A2Ls (contributed fixtures). Same record layout
     * (`KfAxUwAyUwSstxUwSstyUwWUw`) and COMPU_METHODs as the class KDoc; only the KFMIOP address and
     * the counts differ (script over the A2L text: `/begin CHARACTERISTIC` count and the
     * VALUE + CURVE + MAP total, as in the KDoc):
     *   D915A_41W200            KFMIOP 0x1CC39A → x 0x1CC39E, y 0x1CC3BE, z 0x1CC3D4   8850 CHARACTERISTICs, 7517 maps
     *   D9156_1K0907115_0070    KFMIOP 0x1CC336 → x 0x1CC33A, y 0x1CC35A, z 0x1CC370   8889 CHARACTERISTICs, 7572 maps
     *   D915E_1K8907115F_0040   KFMIOP 0x1CDE40 → x 0x1CDE44, y 0x1CDE64, z 0x1CDE7A   10383 CHARACTERISTICs, 8820 maps
     */
    @Test
    fun otherMed9A2lsGenerateTheirOwnKfmiopAndOpenInTheApp() {
        assumeTrue(BinSweepPairs.full, "full scope only (-PsweepScope=full)")
        val cases = listOf(
            Kfmiop("D915A_41W200.a2l", 8850, 7517, 0x1CC39A, 0x1CC39E, 0x1CC3BE, 0x1CC3D4),
            Kfmiop("D9156_1K0907115_0070.a2l", 8889, 7572, 0x1CC336, 0x1CC33A, 0x1CC35A, 0x1CC370),
            Kfmiop("D915E_1K8907115F_0040.A2L", 10383, 8820, 0x1CDE40, 0x1CDE44, 0x1CDE64, 0x1CDE7A),
        )
        for (k in cases) {
            try {
                generateAndReopen(k, tempCopy(contributedA2l("med9/${k.file}")))
            } finally {
                releaseA2l()
            }
        }
    }

    /** Full scope: `D915C_N46A510.a2l` is a WinOLS KP in A2L clothing; the screen must say so and refuse to generate. */
    @Test
    fun theContributedKpDisguisedAsAnA2lIsRefused() {
        assumeTrue(BinSweepPairs.full, "full scope only (-PsweepScope=full)")
        val f = openA2lFixture(tempCopy(contributedA2l("med9/D915C_N46A510.a2l")))
        awaitFlow(f.calibration.state, "parse error of D915C_N46A510.a2l") { it.a2lParseError != null }
        runComposeUiTest {
            setContentWithChooser(FakeFileChooser()) { A2lToXdfScreen() }
            assertShows("Parse error: This is a WinOLS KP file, not an A2L. Import it through the KP map-pack workflow.")
            onNodeWithText("Generate & Save XDF").assertIsNotEnabled()
        }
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
        val f = openA2lFixture(disguised)
        awaitFlow(f.calibration.state, "parse error of ${disguised.name}") { it.a2lParseError != null }

        runComposeUiTest {
            setContentWithChooser(FakeFileChooser()) { A2lToXdfScreen() }
            assertShows("Parse error: This is a WinOLS KP file, not an A2L. Import it through the KP map-pack workflow.")
            onNodeWithText("Generate & Save XDF").assertIsNotEnabled()
        }
    }
}
