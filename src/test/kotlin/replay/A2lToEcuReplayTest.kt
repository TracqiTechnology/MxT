package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.fixtures.ContributedFixtures
import data.model.EcuPlatform
import data.project.CarContext
import replay.LoggerInteractions.tableRow
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import org.junit.jupiter.api.Assumptions.assumeTrue
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.navigation.LocalCarContext
import ui.screens.logger.LoggerScreen
import java.io.File
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * A2L → ECU on the MED9 DAMOS A2L `example/med9/a2l/D915A_N43J050.A2L` (0261S02469, private
 * fixture), then the generated `.ecu` / `.cfg` opened in the Logger.
 *
 * Every expected value is read from the A2L text (Latin-1), not from MxT's parser:
 *
 *  - `grep -c '/begin MEASUREMENT'` = 15270 blocks, every one with an ECU_ADDRESS and a unique
 *    name (checked with a script that also accepts `""` escaped quotes in descriptions; 78
 *    descriptions contain them, e.g. `B_adshs "… Adernschluß ""setzen"" bei …"`). Four array
 *    signals are expanded to per-cylinder entries by the generator's documented rule
 *    (dwkrz ARRAY_SIZE 8, rkrn_w 4, fzabgzyl_w 4, prista_w 4 → 4 elements each, i.e. +3 each):
 *    15270 + 12 = **15282 MEASUREMENTs**. `/begin COMPU_METHOD` = **620**, all unique.
 *  - The generator keeps 1- and 2-byte variables (UBYTE/SBYTE/UWORD/SWORD) whose COMPU_METHOD
 *    exists: 14971 of the 15282 (the rest are ULONG 290 / SLONG 19 / FLOAT32 2, expanded array
 *    elements included).
 *
 * Signals (A2L text → expected screen / .ecu fields):
 *  - `nmot_w` UWORD, `nmot_uw_q0p25` = RAT_FUNC "1/min" COEFFS 0 1 0 0 0 0.25, ECU_ADDRESS 0x7FD82C.
 *    INT = (1·P + 0)/0.25 → P = 0.25·INT: factor 0.25, offset 0, size 2.
 *  - `ub` UBYTE, `spg_ubatt_sy` "V" COEFFS 0 10.6113989637306 0 0 0 1, ECU_ADDRESS 0x7FC69A.
 *    INT = 10.6113989637306·P → P = INT/10.6113989637306 = 0.0942382812… (= 193/2048).
 *  - `tmot` UBYTE, `temp_ub_q0p75_o48` "Grad C" COEFFS 0 1 48 0 0 0.75, ECU_ADDRESS 0x7FC720.
 *    INT = (P + 48)/0.75 → P = 0.75·INT − 48: factor 0.75, offset 48 (the .ecu says phys = Factor·raw − Offset).
 *  - `fzdash` UBYTE, `rfak_q0p5` "-" COEFFS 0 0 128 0 1 0, ECU_ADDRESS 0x7FC78B.
 *    INT = 128/(1·P) → P = 128/INT: inverse entry, factor 128 (screen "1/128").
 *  - `B_adshs` UBYTE, `B_TRUE` (TAB_VERB, no COEFFS), ECU_ADDRESS 0x7FC53C — a description with `""`.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class A2lToEcuReplayTest : ReplayTestBase() {

    private val temps = mutableListOf<File>()

    private fun tempCopy(source: File, suffix: String): File {
        assertTrue(source.isFile, "Fixture missing: ${source.absolutePath}")
        return File.createTempFile("mxt-w12-", suffix).also { temps += it; source.copyTo(it, overwrite = true) }
    }

    private fun tempDir(): File = File.createTempFile("mxt-w12-", "").also { it.delete(); it.mkdirs(); temps += it }

    @AfterTest
    fun cleanTemps() { temps.forEach { it.deleteRecursively() }; temps.clear() }

    private val a2lSource get() = PrivateTestData.file("example/med9/a2l/D915A_N43J050.A2L")

    private fun androidx.compose.ui.test.ComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.awaitTag(tag: String, text: String, timeoutMs: Long = 30_000L) {
        waitUntil(timeoutMillis = timeoutMs) { textUnderTag(tag) == text }
        assertEquals(text, textUnderTag(tag), tag)
    }

    /** The MED9 Logger, then Edit signals and "Make from an A2L". */
    private fun androidx.compose.ui.test.ComposeUiTest.openA2lPage(chooser: FakeFileChooser) {
        setContentWithChooser(chooser) {
            CompositionLocalProvider(LocalCarContext provides CarContext.forPlatform(EcuPlatform.MED9, null)) {
                LoggerScreen(EcuPlatform.MED9)
            }
        }
        press("logger-edit-signals")
        press("logger-ecu-from-a2l")
    }

    private fun androidx.compose.ui.test.ComposeUiTest.chooseA2l() {
        press("a2l-ecu-source")
        press("a2l-ecu-source-choose")
    }

    /** Chooses the A2L and waits for the page's count of what it read. */
    private fun androidx.compose.ui.test.ComposeUiTest.loadA2l(compuMethods: String = "620", measurements: String = "15,282") {
        chooseA2l()
        awaitTag("a2l-ecu-parsed", "$compuMethods COMPU_METHODs · $measurements MEASUREMENTs", timeoutMs = 120_000)
    }

    /** Name, Alias, Address, Size, Unit, Factor, Description of a signal's row. */
    private fun androidx.compose.ui.test.ComposeUiTest.signalRow(name: String): List<String> {
        onNodeWithTag("a2l-ecu-filter").performTextReplacement(name)
        waitForIdle()
        return tableRow("a2l-ecu-row-$name")
    }

    /** Name, Alias, Address, Size, Unit of a variable's row in the Logger. */
    private fun androidx.compose.ui.test.ComposeUiTest.loggerRow(name: String): List<String> {
        onNodeWithTag("logger-variables-filter").performTextReplacement(name)
        waitForIdle()
        return tableRow("logger-variable-$name").take(5)
    }

    private fun cfgNames(cfg: File): List<String> {
        assertTrue(cfg.isFile, "${cfg.name} missing")
        return cfg.readLines(Charsets.ISO_8859_1).dropWhile { it.trim() != "[LogVariables]" }.drop(1)
            .filter { it.isNotBlank() && !it.startsWith(";") }.map { it.trim().split(Regex("[\\s;]"))[0] }
    }

    @Test
    fun loadingTheA2lListsEverySignalWithItsAddressAndConversion() {
        val a2l = tempCopy(a2lSource, ".A2L")
        runReplayUiTest(testTimeout = 5.minutes) {
            openA2lPage(FakeFileChooser(openAnswers = listOf(a2l)))
            loadA2l()
            // 14,971 of them are 1-2 byte variables, the ones that go into an .ecu.
            assertEquals("14,971 variables", textUnderTag("a2l-ecu-count"))

            val nmot = signalRow("nmot_w")
            assertEquals(listOf("nmot_w", "0x7FD82C", "2", "1/min", "0.25", "Motordrehzahl"),
                listOf(nmot[0], nmot[2], nmot[3], nmot[4], nmot[5], nmot[6]))

            val ub = signalRow("ub")
            assertEquals(listOf("ub", "0x7FC69A", "1", "V", "Batteriespannung"),
                listOf(ub[0], ub[2], ub[3], ub[4], ub[6]))
            assertEquals(193.0 / 2048.0, ub[5].toDouble(), 1e-9, "ub factor on screen: ${ub[5]}")

            val tmot = signalRow("tmot")
            assertEquals(listOf("tmot", "0x7FC720", "1", "Grad C", "0.75"),
                listOf(tmot[0], tmot[2], tmot[3], tmot[4], tmot[5]))

            val fzdash = signalRow("fzdash")
            assertEquals(listOf("fzdash", "0x7FC78B", "1", "-", "1/128"),
                listOf(fzdash[0], fzdash[2], fzdash[3], fzdash[4], fzdash[5]))

            // A description with escaped quotes must not drop the signal.
            val flag = signalRow("B_adshs")
            assertEquals(listOf("B_adshs", "0x7FC53C", "1", "1"), listOf(flag[0], flag[2], flag[3], flag[5]))
        }
    }

    @Test
    fun savedEcuAndCfgCarryTheA2lValuesAndOpenInTheLogger() {
        val a2l = tempCopy(a2lSource, ".A2L")
        val outDir = tempDir()
        val ecuOut = File(outDir, "MED9_0261S02469.ecu")
        val chooser = FakeFileChooser(openAnswers = listOf(a2l), saveAnswers = listOf(ecuOut))
        runReplayUiTest(testTimeout = 5.minutes) {
            openA2lPage(chooser)
            loadA2l()
            // Save writes the files and goes back to Variables, which lists the new .ecu with its _basic.cfg ticked.
            press("a2l-ecu-save")
            awaitTag("logger-variables-count", "14,971 variables · 18 logged", timeoutMs = 120_000)
            assertEquals(listOf("nmot_w", "EngineSpeed", "0x7FD82C", "2", "1/min"), loggerRow("nmot_w"))
        }

        // On disk: entry lines are `name, {alias}, 0xADDR, size, 0xMASK, {unit}, signed, inverse, factor, offset, {comment}`.
        val entry = Regex("""^(\S+)\s*,\s*\{[^}]*\}\s*,\s*0x([0-9A-Fa-f]+),\s*(\d+),\s*0x[0-9A-Fa-f]+,\s*\{([^}]*)\}\s*,\s*(\d+),\s*(\d+),\s*(\S+),\s*(\S+),""")
        val lines = ecuOut.readLines(Charsets.ISO_8859_1).mapNotNull { entry.find(it) }.associateBy { it.groupValues[1] }
        assertEquals(14971, lines.size, "entry lines in the written .ecu")
        fun fields(name: String) = lines.getValue(name).groupValues.drop(2)   // addr, size, unit, signed, inverse, factor, offset
        assertEquals(listOf("7FD82C", "2", "1/min", "0", "0", "0.25", "0"), fields("nmot_w"))
        assertEquals(listOf("7FC720", "1", "Grad C", "0", "0", "0.75", "48"), fields("tmot"))
        assertEquals(listOf("7FC78B", "1", "-", "0", "1", "128", "0"), fields("fzdash"))
        assertEquals(193.0 / 2048.0, fields("ub")[5].toDouble(), 1e-9)
        // FLOAT32_IEEE measurements (nmot_f, seglcnvf_f in the A2L) are 4 bytes: ME7-Logger cannot log them.
        assertTrue("nmot_f" !in lines && "seglcnvf_f" !in lines, "4-byte floats leaked into the .ecu")

        val basic = cfgNames(File(outDir, "MED9_0261S02469_basic.cfg"))
        assertEquals(18, basic.size, "variables in the generated _basic.cfg")
        assertTrue("nmot_w" in basic && "rl_w" in basic, "basic.cfg names: $basic")
        assertEquals(13, cfgNames(File(outDir, "MED9_0261S02469_ldrpid.cfg")).size, "variables in the generated _ldrpid.cfg")
    }

    @Test
    fun aWinolsKpIsRefusedWithItsReason() {
        // example/me7/kp/8D0907551M-20190711.kp starts `xxd -l 16`: 0b00 0000 5769 6e4f 4c53 2046 696c 6500
        // = 0x0B 00 00 00 "WinOLS File" 00 — what the contributed D915C_N46A510.a2l also is.
        val kp = File(PROJECT_ROOT, "example/me7/kp/8D0907551M-20190711.kp")
        val disguised = tempCopy(kp, ".a2l")
        runReplayUiTest {
            openA2lPage(FakeFileChooser(openAnswers = listOf(disguised)))
            chooseA2l()
            awaitTag("a2l-ecu-error", "This is a WinOLS KP file, not an A2L. Import it through the KP map-pack workflow.")
            assertTrue(!tagExists("a2l-ecu-parsed"))
            onNodeWithTag("a2l-ecu-save").assertIsNotEnabled()
        }
    }

    /**
     * Full scope: the other MED9 DAMOS A2Ls (contributed fixtures). Counts and the nmot_w / tmot / ub
     * rows come from the A2L text with the same hand rules as the class KDoc (script over the file:
     * COMPU_METHODs, MEASUREMENT blocks incl. the 4 array expansions, 1-2 byte types with a COMPU_METHOD).
     * Each case is then saved and the written files are read back from disk and opened in the Logger.
     */
    @Test
    fun otherMed9A2lsLoadSaveAndOpenInTheLoggerWithTheirOwnAddresses() {
        assumeTrue(BinSweepPairs.full, "full scope only (-PsweepScope=full)")
        class Case(val file: String, val compu: Int, val meas: Int, val entries: Int, val nmot: String, val tmot: String, val ub: String)
        val cases = listOf(
            Case("med9/D915A_41W200.a2l", 614, 14726, 14409, "0x8035DC", "0x802600", "0x80258A"),
            Case("med9/D9156_1K0907115_0070.a2l", 616, 14821, 14495, "0x803628", "0x802640", "0x8025CA"),
            Case("med9/D915E_1K8907115F_0040.A2L", 688, 16716, 16395, "0x7FD9A6", "0x7FC7F0", "0x7FC76C"),
        )
        for (c in cases) {
            val a2l = tempCopy(contributedA2l(c.file), ".a2l")
            val stem = "MED9_" + File(c.file).nameWithoutExtension
            val outDir = tempDir()
            val ecuOut = File(outDir, "$stem.ecu")
            var logged = -1
            runReplayUiTest(testTimeout = 5.minutes) {
                openA2lPage(FakeFileChooser(openAnswers = listOf(a2l), saveAnswers = listOf(ecuOut)))
                loadA2l("%,d".format(Locale.US, c.compu), "%,d".format(Locale.US, c.meas))
                val entries = "%,d".format(Locale.US, c.entries)
                assertEquals("$entries variables", textUnderTag("a2l-ecu-count"))
                assertEquals(listOf(c.nmot, "2", "1/min", "0.25"), signalRow("nmot_w").slice(2..5), "${c.file} nmot_w")
                assertEquals(listOf(c.tmot, "1", "Grad C", "0.75"), signalRow("tmot").slice(2..5), "${c.file} tmot")
                assertEquals(listOf(c.ub, "1", "V"), signalRow("ub").slice(2..4), "${c.file} ub")

                press("a2l-ecu-save")
                waitUntil(timeoutMillis = 120_000) {
                    val count = textUnderTag("logger-variables-count")
                    count != null && count.startsWith("$entries variables") && !count.endsWith("· 0 logged")
                }
                logged = textUnderTag("logger-variables-count")!!.substringAfter("· ").substringBefore(" ").toInt()
                assertEquals(listOf("nmot_w", "EngineSpeed", c.nmot, "2", "1/min"), loggerRow("nmot_w"), "${c.file} Variables row")
            }

            // On disk: entry lines `name, {alias}, 0xADDR, size, 0xMASK, {unit}, signed, inverse, factor, offset, {comment}`.
            val entry = Regex("""^(\S+)\s*,\s*\{[^}]*\}\s*,\s*0x([0-9A-Fa-f]+),\s*(\d+),\s*0x[0-9A-Fa-f]+,\s*\{([^}]*)\}\s*,\s*(\d+),\s*(\d+),\s*(\S+),\s*(\S+),""")
            val lines = ecuOut.readLines(Charsets.ISO_8859_1).mapNotNull { entry.find(it) }.associateBy { it.groupValues[1] }
            assertEquals(c.entries, lines.size, "entry lines in $stem.ecu")
            fun fields(name: String) = lines.getValue(name).groupValues.drop(2)   // addr, size, unit, signed, inverse, factor, offset
            assertEquals(listOf(c.nmot.removePrefix("0x"), "2", "1/min", "0", "0", "0.25", "0"), fields("nmot_w"), "${c.file} nmot_w on disk")
            assertEquals(listOf(c.tmot.removePrefix("0x"), "1", "Grad C", "0", "0", "0.75", "48"), fields("tmot"), "${c.file} tmot on disk")

            // The _basic.cfg is read as text: its [LogVariables] names are what the Logger ticks.
            val names = cfgNames(File(outDir, "${stem}_basic.cfg"))
            assertTrue("nmot_w" in names, "${c.file} basic.cfg names: $names")
            assertEquals(names.size, logged, "${c.file}: the Logger ticks what the _basic.cfg names")
        }
    }

    /** Full scope: `D915C_N46A510.a2l` is a WinOLS KP in A2L clothing; the screen must say so. */
    @Test
    fun theContributedKpDisguisedAsAnA2lIsRefused() {
        assumeTrue(BinSweepPairs.full, "full scope only (-PsweepScope=full)")
        val disguised = tempCopy(contributedA2l("med9/D915C_N46A510.a2l"), ".a2l")
        runReplayUiTest {
            openA2lPage(FakeFileChooser(openAnswers = listOf(disguised)))
            chooseA2l()
            awaitTag("a2l-ecu-error", "This is a WinOLS KP file, not an A2L. Import it through the KP map-pack workflow.")
            assertTrue(!tagExists("a2l-ecu-parsed"))
            onNodeWithTag("a2l-ecu-save").assertIsNotEnabled()
        }
    }
}

/**
 * A contributed fixture by its manifest path (`med9/...`), checksum-verified. A file that is not there fails with the
 * way to supply it instead of a bare FileNotFoundException; a file that is there with other bytes still fails on its
 * checksum ([ContributedFixtures.file]).
 */
internal fun contributedA2l(path: String): File {
    val root = System.getenv("MXT_CONTRIBUTED_FIXTURES") ?: "build/contributed-fixtures"
    val expected = File(root, path)
    if (!expected.isFile) {
        throw AssertionError(
            "Contributed fixture $path is missing at ${expected.path}. Fetch the hash-pinned public fixtures with " +
                "`python tools/fixtures/fetch_contributed.py`, or point MXT_CONTRIBUTED_FIXTURES at a directory that holds $path.",
        )
    }
    return ContributedFixtures.file(path)
}
