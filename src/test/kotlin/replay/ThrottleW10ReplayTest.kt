package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.waitUntilExactlyOneExists
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.grid
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.clickWriteAndConfirm
import replay.ThrottleW10.Me7Pair
import replay.ThrottleW10.WdkCase
import replay.ThrottleW10.shownText
import replay.ThrottleW10.u16
import replay.ThrottleW10.words
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlin.math.abs
import kotlin.test.Test
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.untickAllThenCancel
import replay.RevisionLogsInteractions.toolLogsLabel
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * W10, the throttle and MAF maps as a tuner works them: WDKUGDN calculated from the Funktionsrahmen and written (#161),
 * KFVPDKSD calculated from WOT logs and written (with KFVPDKSE, which shares its ratio axis), the BIN reopened,
 * and MLHFM left as it was. Every step goes through the app shell ([MxTApp]) and its real wiring; the only seam
 * is the file picker's answer.
 *
 * Expected values and their derivations are in [ThrottleW10].
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class ThrottleW10ReplayTest {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val ME7_PROFILE = "/profiles/MBox.mxtprofile.json"
        const val MED9_PROFILE = "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json"
        const val WDK_QUESTION = "Are you sure you want to write WDKUGDN to the binary?"
        const val SD_QUESTION = "Are you sure you want to write KFVPDKSD to the binary?"
        const val NO_SUGGESTION = "No data"
        const val NEEDS_BASE_RUN = "Needs the 0 % run"
    }

    @Volatile
    private var currentPlatform: EcuPlatform = EcuPlatform.ME7

    // ── the ME7 session ───────────────────────────────────────────────────

    // One plain test over the pairs in scope (not a factory): scripts/verify-test-catches-bug matches by method name.
    @Test
    fun `ME7 session - WDKUGDN from the FR, KFVPDKSD and KFVPDKSE from logs, write and reopen`() {
        // KFVPDKSD's expectations: ratio = pvdks / pus (#162), open fill 1.0 and the PSPVDKUG note (#164), kept-row note (#165).
        val failures = ThrottleW10.me7InScope.mapNotNull { pair ->
            runCatching { me7Session(pair) }.exceptionOrNull()?.let { pair to it }
        }
        if (failures.isNotEmpty()) {
            throw AssertionError(
                failures.joinToString("\n") { (pair, cause) -> "$pair: ${cause.message}" }, failures.first().second
            )
        }
    }

    private fun me7Session(pair: Me7Pair) = onPlatform(EcuPlatform.ME7) {
        val xdf = PrivateTestData.file(pair.xdfPath)
        val damosFile = PrivateTestData.file(ThrottleW10.DAMOS)
        val logs = logDirectory(ThrottleW10.ME7_LOGS.map(::File))
        openMe7(pair, xdf, PrivateTestData.file(pair.binPath)).use { s ->
            val stock = s.bytes()
            assertEquals(emptyList(), ThrottleW10.premise(stock), "the BIN is not the one the expected values are derived from")
            assertReadPathAgainstDamos(pair, s, damosFile)

            val chooser = FakeFileChooser()
            app(chooser) {
                // ── 1. WDKUGDN from the FR (#161), written and re-read ──
                // Public data only: the pairs over a private definition file or a tuned BIN have no WDKUGDN step (#161).
                openStep(CalibrationStepId.INJECTORS)
                val afterWdkugdn = if (pair.wdkugdn) {
                    assignKfurlAndKfprg()
                    openStep(CalibrationStepId.ALPHA_N)
                    val first = writeWdkugdn(pair, s, stock, ThrottleW10.WDK_FR)
                    // ── 2. The saved result has no second Write ──
                    mainClock.advanceTimeBy(3500) // the success text clears itself after 3 s
                    waitForIdle()
                    onNodeWithText("Write WDKUGDN to Rev. 1").assertDoesNotExist()
                    assertContentEquals(first, s.bytes(), "the saved WDKUGDN result stays byte-identical")
                    first
                } else stock

                // ── 3. KFVPDKSD from the WOT logs ──
                openStep(CalibrationStepId.THROTTLE_HANDOFF)
                onNodeWithTag("kfvpdksd-pill-primary").performClick()
                waitForIdle()
                assertRatioMap("stock KFVPDKSD", ThrottleW10.KFVPDK_X_STOCK, ThrottleW10.KFVPDKSD_STOCK, pair, "kfvpdksd-original")
                importOnTool(chooser, logs.listFiles()!!.toList())
                awaitScreen("a suggested KFVPDKSD after importing ${logs.name} into R0") { exists("kfvpdksd-calculated-cell-11-11") }
                assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles)
                assertEquals(
                    ThrottleW10.KFVPDK_X_SUGGESTED, axisTexts("kfvpdksd-calculated-x", 12), "suggested ratio axis"
                )
                // Read now, checked after the BIN: a wrong fill value is reported as the words that reach the file.
                val suggested = grid("kfvpdksd-calculated", 12, 12)
                val note = textsContaining("no WOT samples")
                val pspvdkugNote = textsContaining("PSPVDKUG is not in")

                // ── 4. Write: KFVPDKSE reads the same ratio axis, so both maps go in one write ──
                onNodeWithText("Write KFVPDKSD to Rev. 1").performClick()
                waitForIdle()
                onNodeWithText(SD_QUESTION).assertExists()
                val warning = if (exists("shared-axis-warning")) tagText("shared-axis-warning") else null
                val listed = if (exists("shared-axis-affected-list")) tagText("shared-axis-affected-list") else null
                onNode(hasText(if (warning == null) "Yes" else "Write anyway") and hasClickAction()).performClick()
                waitForIdle()
                val status = tagText("kfvpdksd-write-status")
                assertEquals("Written successfully", status, "KFVPDKSD write status")
                assertEquals(ThrottleW10.SHARED_AXIS_WARNING, warning, "the confirmation must announce the shared axis")
                assertEquals("• KFVPDKSE", listed, "the confirmation must list the map that is rewritten with it")
                val written = s.bytes()
                assertRatioBytes(afterWdkugdn, written)
                AxisRescalerKfzwSession.assertGrid(
                    "suggested KFVPDKSD", List(12) { r -> List(12) { c -> ThrottleW10.suggestedText(r, c, pair.kfvpdkFactor) } },
                    suggested
                )
                assertEquals(listOf(ThrottleW10.UNSAMPLED_NOTE), note, "the screen must name the rows it did not calculate")
                // #164: the S4 2017 definitions hold PSPVDKUG (0.000031 scale); the 2019 ones do not, so the FR's 0.95 is said to be used.
                val noPspvdkug = pair.kfvpdkFactor > 0.001
                assertEquals(
                    if (noPspvdkug) listOf(ThrottleW10.NO_PSPVDKUG_NOTE) else emptyList(), pspvdkugNote,
                    "the screen must say where its throttled fill value comes from"
                )

                // ── 5. The app's own re-parse: both maps on screen as the BIN holds them ──
                s.awaitShownMatchesDisk(listOf(definition(s, ThrottleW10.KFVPDKSD_Z), definition(s, ThrottleW10.KFVPDKSE_Z)))
                waitForIdle()
                assertRatioMap("KFVPDKSD after re-parse", ThrottleW10.KFVPDK_X_NEW, ThrottleW10.KFVPDKSD_NEW, pair, "kfvpdksd-original")
                assertEquals(listOf(ThrottleW10.UNSAMPLED_NOTE), textsContaining("no WOT samples"), "after the re-parse")
                showKfvpdkse(s)
                assertRatioMap("KFVPDKSE after re-parse", ThrottleW10.KFVPDK_X_NEW, ThrottleW10.KFVPDKSE_NEW, pair, "kfvpdksd-original")
            }

            // ── 6. Reopen the written BIN ──
            val written = s.bytes()
            openMe7(pair, xdf, s.binFile).use { fresh ->
                assertContentEquals(written, fresh.bytes(), "the reopened BIN is the written one")
                app(FakeFileChooser()) {
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()
                    assertRatioMap("KFVPDKSD after reopening", ThrottleW10.KFVPDK_X_NEW, ThrottleW10.KFVPDKSD_NEW, pair, "kfvpdksd-original")
                    showKfvpdkse(fresh)
                    assertRatioMap("KFVPDKSE after reopening", ThrottleW10.KFVPDK_X_NEW, ThrottleW10.KFVPDKSE_NEW, pair, "kfvpdksd-original")
                }
                if (pair.wdkugdn) assertStoredWdkugdn("after reopening", fresh, ThrottleW10.WDK_FR)

                // MLHFM: no screen of this session writes it. The BIN keeps its bytes and the app reads the DAMOS kg/h.
                assertContentEquals(
                    stock.copyOfRange(ThrottleW10.MLHFM, ThrottleW10.MLHFM + 1024),
                    fresh.bytes().copyOfRange(ThrottleW10.MLHFM, ThrottleW10.MLHFM + 1024),
                    "MLHFM bytes after the session"
                )
                val mlhfm = fresh.shown(selected(fresh.fixture.findMap(CalibrationMapSlot.MLHFM)?.first, "MLHFM")).zAxis
                assertEquals(1213.1, mlhfm[511][0], 1e-9, "MLHFM[511]: word 12131 x 0.1 kg/h")
                assertEquals(0.3, mlhfm[5][0], 1e-9, "MLHFM[5]: word 3 x 0.1 kg/h")
            }
        }
    }

    /**
     * Writes WDKUGDN for [case] from the screen and checks the BIN against the hand derivation (#161). The stored map is
     * checked on the maps the app parsed, the calculated one on screen.
     * Returns the BIN after the write.
     */
    private fun ComposeUiTest.writeWdkugdn(
        pair: Me7Pair, s: ReplaySession, before: ByteArray, case: WdkCase, scale: Double = ThrottleW10.WDKUGDN_XDF_SCALE
    ): ByteArray {
        assertWdkugdnOutput("output on screen", case)
        clickWriteAndConfirm("Write WDKUGDN to Rev. 1", WDK_QUESTION)
        assertEquals("Written successfully", tagText("wdkugdn-write-status"), "write status")
        val after = s.bytes()
        val stored = words(after, ThrottleW10.WDKUGDN_Z, 12)
        assertEquals(case.words.toList(), ThrottleW10.WDK_COLUMNS.map { stored[it] }, "WDKUGDN words at 0x14b56")
        assertChangedOnly("WDKUGDN write", before, after, ThrottleW10.WDKUGDN_Z until ThrottleW10.WDKUGDN_Z + 24)
        s.awaitShownMatchesDisk(listOf(definition(s, ThrottleW10.WDKUGDN_Z)))
        waitForIdle()
        assertStoredWdkugdn("after re-parse", s, case, scale)
        assertWdkugdnOutput("output after the re-parse", case)
        return after
    }

    /** The output row against the derived percentages, to the two decimals the grid shows. */
    private fun ComposeUiTest.assertWdkugdnOutput(what: String, case: WdkCase) {
        val shown = grid("wdkugdn-calculated", 1, 12)[0]
        ThrottleW10.WDK_COLUMNS.forEachIndexed { i, column ->
            assertEquals(case.percent[i], shown[column].toDouble(), 0.0051, "$what: WDKUGDN[$column] (shown ${shown[column]})")
        }
    }

    /**
     * The car's setup names the KFURL and KFPRG tables, as the Optimizer needs (OptimizerW9Interactions.assignKfurl). The 551M
     * definitions hold both twice; the plain tables (KFURL 0.3 / 65536, KFPRG 0.039063) suit the stock BIN, the "2x value"
     * and "1/2 value" ones the 5120 BINs. Picked by factor, which XDF and KP both carry in the equation.
     */
    private fun assignKfurlAndKfprg() {
        fun factor(def: TableDefinition) = Regex("^[0-9.eE+-]+").find(def.zAxis.equation.trim())?.value?.toDouble()
            ?: fail("no factor in ${def.zAxis.equation}")
        val fixture = ReplayHarness.currentFixture()
        val maps = fixture.tables.map { it.first }
        val urls = maps.filter { it.tableName.startsWith("KFURL") }
        val prgs = maps.filter { it.tableName.startsWith("KFPRG") }
        fixture.selectMap(CalibrationMapSlot.KFURL, urls.maxByOrNull { factor(it) } ?: fail("no KFURL"))
        fixture.selectMap(CalibrationMapSlot.KFPRG, prgs.minByOrNull { factor(it) } ?: fail("no KFPRG"))
    }

    private fun assertStoredWdkugdn(
        what: String, s: ReplaySession, case: WdkCase, scale: Double = ThrottleW10.WDKUGDN_XDF_SCALE
    ) {
        val z = s.shown(definition(s, ThrottleW10.WDKUGDN_Z)).zAxis[0]
        ThrottleW10.WDK_COLUMNS.forEachIndexed { i, column ->
            assertEquals(case.words[i] * scale, z[column], 1e-9, "$what: WDKUGDN[$column] as the app reads it")
        }
    }

    private fun assertRatioBytes(before: ByteArray, after: ByteArray) {
        assertEquals(
            ThrottleW10.KFVPDK_X_NEW.toList(), words(after, ThrottleW10.KFVPDK_X, 12).toList(), "ratio axis words at 0x12b42"
        )
        val sd = ThrottleW10.grid(after, ThrottleW10.KFVPDKSD_Z)
        val se = ThrottleW10.grid(after, ThrottleW10.KFVPDKSE_Z)
        for (r in 0 until 12) {
            assertEquals(ThrottleW10.KFVPDKSD_NEW[r].toList(), sd[r].toList(), "KFVPDKSD row $r words")
            assertEquals(ThrottleW10.KFVPDKSE_NEW[r].toList(), se[r].toList(), "KFVPDKSE row $r words")
        }
        // Independent of how the logs are summarised: below the median achieved ratio a cell must be throttled
        // (strictly under PSPVDKUG as the BIN holds it), above the maximum it must be open.
        val axis = words(after, ThrottleW10.KFVPDK_X, 12).map { it * 0.000061 }
        val pspvdkug = u16(after, ThrottleW10.PSPVDKUG)
        for ((r, achieved) in ThrottleW10.ACHIEVED) {
            val (median, max) = achieved
            for (c in 0 until 12) {
                if (c == 0 || axis[c] <= median) assertTrue(sd[r][c] < pspvdkug, "row $r col $c (${axis[c]}) must stay under PSPVDKUG")
                else if (axis[c] > max) assertTrue(sd[r][c] > pspvdkug, "row $r col $c (${axis[c]}) is above every achieved ratio")
            }
        }
        assertChangedOnly(
            "KFVPDKSD write", before, after,
            ThrottleW10.KFVPDK_X until ThrottleW10.KFVPDK_X + 24,
            ThrottleW10.KFVPDKSD_Z until ThrottleW10.KFVPDKSD_Z + 288,
            ThrottleW10.KFVPDKSE_Z until ThrottleW10.KFVPDKSE_Z + 288
        )
    }

    /** Addresses and stored scales of the maps this session reads, against Bosch's DAMOS for the same software. */
    private fun assertReadPathAgainstDamos(pair: Me7Pair, s: ReplaySession, dam: File) {
        fun check(name: String, def: TableDefinition, displayPerRatio: Double, tolerance: Double) {
            val entry = ThrottleW10.damos(dam, name)
            assertEquals(entry.offset, def.zAxis.address, "$name: address in the definition vs DAMOS")
            val shown = s.shown(def).zAxis.flatMap { it.toList() }
            val raw = words(s.bytes(), entry.offset, shown.size)
            val bad = shown.indices.firstOrNull {
                val expected = raw[it] * entry.perCount * displayPerRatio
                abs(shown[it] - expected) > abs(expected) * tolerance + 1e-9
            }
            if (bad != null) fail("$name[$bad]: the app reads ${shown[bad]}, DAMOS decodes word ${raw[bad]} x ${entry.perCount}")
        }
        // 0.001526 vs 100/65536: 0.008 % apart.
        check("WDKUGDN", selected(s.fixture.findMap(CalibrationMapSlot.WDKUGDN)?.first, "WDKUGDN"), 1.0, 1e-4)
        // 0.003053 vs 100 x 2/65536: 0.04 % apart. 0.000031 vs 2/65536: 1.6 % apart.
        val display = if (pair.kfvpdkFactor > 0.001) 100.0 else 1.0
        val tolerance = if (pair.kfvpdkFactor > 0.001) 5e-4 else 0.016
        check("KFVPDKSD", selected(s.fixture.findMap(CalibrationMapSlot.KFVPDKSD)?.first, "KFVPDKSD"), display, tolerance)
        check("KFVPDKSE", definition(s, ThrottleW10.KFVPDKSE_Z), display, tolerance)
        check("MLHFM", selected(s.fixture.findMap(CalibrationMapSlot.MLHFM)?.first, "MLHFM"), 1.0, 1e-9)
        assertEquals(ThrottleW10.PSPVDKUG, ThrottleW10.damos(dam, "PSPVDKUG").offset, "PSPVDKUG address")
        assertEquals(0x1BEF6, selected(s.fixture.findMap(CalibrationMapSlot.KFWDKMSN)?.first, "KFWDKMSN").zAxis.address)
    }

    // ── the KP on its own ─────────────────────────────────────────────────

    /**
     * #309 (was: #161's refusal). The 2019 KP names its KFURL "KFURL (RS4 1C2C2)" and its KFPRG "KFPRG (RS4 1C226)"; MxT now offers
     * both under the plain name, at the addresses the DAMOS gives (KFURL z 0x1BDCA, KFPRG z 0x1BD2E: C22mb31g.dam), so with the KP
     * alone WDKUGDN is computed, written and read back. KUMSRL ("(AR 10D97)") and KFWDKMSN are there; KLAF is not and falls back to
     * the isentropic curve. Expected words: derive_wdkugdn_161.py's 2019 KP case ([ThrottleW10.WDK_FR_KP], from the stock bytes and
     * the KP's equations: KFURL 0.3/65536, which the KP has cut to 5.0E-6, KFPRG 0.039063), no MxT code.
     */
    @Test
    fun `ME7 session on the 2019 KP alone - WDKUGDN is computed from the KFURL and KFPRG the KP offers, written and reopened`() =
        onPlatform(EcuPlatform.ME7) {
            ConfigurationW6.withOwnPreferences {
                val pair = ThrottleW10.KP_PAIR
                val kp = ReplayFixtures.file(pair.xdfPath)
                val dam = PrivateTestData.file(ThrottleW10.DAMOS)
                ConfigurationW6.openKp(kp, PrivateTestData.file(pair.binPath), family = EcuPlatform.ME7).use { s ->
                    s.applyBundledProfile(ME7_PROFILE)
                    val stock = s.bytes()
                    assertEquals(emptyList(), ThrottleW10.premise(stock), "the BIN is not the one the expected values are derived from")
                    val wdkugdn = ThrottleW10.damos(dam, "WDKUGDN")
                    assertEquals(wdkugdn.offset, selected(s.fixture.findMap(CalibrationMapSlot.WDKUGDN)?.first, "WDKUGDN").zAxis.address)
                    assertEquals(0x1BEF6, selected(s.fixture.findMap(CalibrationMapSlot.KFWDKMSN)?.first, "KFWDKMSN").zAxis.address)
                    // The RS4-noted maps, at the DAMOS's addresses and the stock scales (the 5120 copies of the names are not offered).
                    val kfurl = s.shown.map { it.first }.single { it.tableName == "KFURL" }
                    val kfprg = s.shown.map { it.first }.single { it.tableName == "KFPRG" }
                    // The DAMOS's /SPZ address is the start of the stored structure: two count words, the y axis, the x axis, then the
                    // cells (KFURL 0x1BDA6, KFPRG 0x1BD0A; the stock BIN holds 6 y and 10 x points at both). The KP's z is after those.
                    fun damosZ(name: String): Int {
                        val start = ThrottleW10.damos(dam, name).offset
                        return start + 4 + 2 * (u16(stock, start) + u16(stock, start + 2))
                    }
                    assertEquals(damosZ("KFURL"), kfurl.zAxis.address, "KFURL: cells in the KP vs DAMOS")
                    assertEquals(damosZ("KFPRG"), kfprg.zAxis.address, "KFPRG: cells in the KP vs DAMOS")
                    assertEquals(0x1BDCA, kfurl.zAxis.address)
                    assertEquals(0x1BD2E, kfprg.zAxis.address)

                    var written = stock
                    app(FakeFileChooser()) {
                        assignKfurlAndKfprg()
                        openStep(CalibrationStepId.ALPHA_N)
                        assertTrue(!exists("wdkugdn-refusal"), "WDKUGDN is refused although the KP offers KFURL and KFPRG")
                        val first = writeWdkugdn(pair, s, stock, ThrottleW10.WDK_FR_KP, ThrottleW10.WDKUGDN_KP_SCALE)
                        // The saved result has no second Write.
                        mainClock.advanceTimeBy(3500) // the success text clears itself after 3 s
                        waitForIdle()
                        onNodeWithText("Write WDKUGDN to Rev. 1").assertDoesNotExist()
                        written = s.bytes()
                        assertContentEquals(first, written, "the saved WDKUGDN result stays byte-identical")
                    }

                    // Reopened on the KP alone: the written words are what the app reads, and the tab computes the same.
                    ConfigurationW6.openKp(kp, s.binFile).use { fresh ->
                        assertContentEquals(written, fresh.bytes(), "the reopened BIN is the written one")
                        assertStoredWdkugdn("after reopening", fresh, ThrottleW10.WDK_FR_KP, ThrottleW10.WDKUGDN_KP_SCALE)
                    }
                }
            }
        }

    // ── logs that cannot be used ──────────────────────────────────────────

    @Test
    fun `KFVPDKSD logs without usable data say why and offer nothing to write`() {
        onPlatform(EcuPlatform.ME7) {
            val pair = ThrottleW10.me7InScope.first { it.xdfPath == ThrottleW10.ME7_XDF }
            val good = logDirectory(ThrottleW10.ME7_LOGS.map(::File))
            val foreign = logDirectory(listOf(File(ThrottleW10.ZEITRONIX)))
            val noWdkba = withoutColumn(File(ThrottleW10.ME7_LOGS[0]), "wdkba")
            openMe7(pair, PrivateTestData.file(pair.xdfPath), PrivateTestData.file(pair.binPath)).use { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()

                    // Nothing imported: the revision has no log, the screen says so, offers nothing to write.
                    awaitScreen("the empty tool") { toolLogsLabel() == "No logs yet" }
                    assertEquals("No logs yet", toolLogsLabel(), "a revision without logs")
                    assertTrue(textExists(NEEDS_BASE_RUN), "empty state must show '$NEEDS_BASE_RUN'")
                    onNodeWithText("Write KFVPDKSD to Rev. 1").assertDoesNotExist()

                    // A Zeitronix export is a log of the car that KFVPDKSD does not read: the screen names the file,
                    // what it is and what KFVPDKSD reads, and offers nothing to write.
                    importOnTool(chooser, foreign.listFiles()!!.toList())
                    val notRead = "No logs in Rev. 0 that Throttle Handoff reads. Not read: zeitronix.csv (Zeitronix). " +
                        "Throttle Handoff reads ME7Logger CSV, MxT Logger CSV."
                    awaitScreen("the reason for the Zeitronix log") { toolLogsLabel() == notRead }
                    assertEquals(notRead, toolLogsLabel(), "why the Zeitronix log is not read")
                    assertTrue(textExists(NEEDS_BASE_RUN), "empty state must show '$NEEDS_BASE_RUN'")
                    onNodeWithText("Write KFVPDKSD to Rev. 1").assertDoesNotExist()

                    // Good logs afterwards: a suggestion appears.
                    importOnTool(chooser, good.listFiles()!!.toList())
                    awaitScreen("a suggestion from the good logs") { exists("kfvpdksd-calculated-cell-11-11") }
                    onNodeWithText("No usable log data", substring = true).assertDoesNotExist()

                    // Every log unticked: Apply is off, so the suggestion of the logs read stays what the screen shows.
                    untickAllThenCancel()
                    assertTrue(exists("kfvpdksd-calculated-cell-11-11"), "cancelling leaves the suggestion of the logs read")

                    // An ME7Logger log without the wdkba column: the screen names the file and the column.
                    importOnTool(chooser, listOf(noWdkba))
                    keepOnly(noWdkba.name)
                    assertRefusedLogs(ThrottleW10.noColumnsReason("1 log from Rev. 0", noWdkba.name, "wdkba"))
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    /** What the screen must show once the tool read logs that give nothing: the reason, no suggestion, no write. */
    private fun SkikoComposeUiTest.assertRefusedLogs(reason: String) {
        val shown = waitFor(30_000) { textExists(reason) }
        assertTrue(
            shown,
            "the screen must say why the logs cannot be used: \"$reason\". Instead: " +
                "\"Loading logs...\" shown=${textExists("Loading logs...")}, " +
                "suggestion shown=${exists("kfvpdksd-calculated-cell-0-0")}, reason shown=${textsContaining("No usable log data")}"
        )
        onNodeWithText("Loading logs...").assertDoesNotExist()
        onNodeWithText(NO_SUGGESTION).assertExists()
        onNodeWithText("Write KFVPDKSD to Rev. 1").assertIsNotEnabled()
    }

    @Test
    fun `KFVPDKSD logs without a usable WOT sample give no suggestion and nothing to write`() {
        onPlatform(EcuPlatform.ME7) {
            val pair = ThrottleW10.me7InScope.first { it.xdfPath == ThrottleW10.ME7_XDF }
            val good = logDirectory(ThrottleW10.ME7_LOGS.map(::File))
            val partLoad = partThrottleOnly(File(ThrottleW10.ME7_LOGS[1]))
            openMe7(pair, PrivateTestData.file(pair.xdfPath), PrivateTestData.file(pair.binPath)).use { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()
                    importOnTool(chooser, good.listFiles()!!.toList())
                    awaitScreen("a suggestion from the good logs") { exists("kfvpdksd-calculated-cell-11-11") }

                    importOnTool(chooser, partLoad.listFiles()!!.toList())
                    keepOnly(partLoad.listFiles()!!.single().name)
                    assertRefusedLogs(ThrottleW10.NO_WOT_REASON)
                    // #165: the old wording is gone, and the kept rows are not named once nothing is calculated
                    assertEquals(emptyList(), textsContaining("resampled onto the new ratio axis"))
                    assertEquals(emptyList(), textsContaining("left unchanged"))
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    /** [log] with the [column] of its names row renamed, so the log no longer carries it. */
    private fun withoutColumn(log: File, column: String): File {
        ReplayFixtures.require(log)
        val lines = log.readLines(Charsets.ISO_8859_1).toMutableList()
        val header = lines.indexOfFirst { it.startsWith("TimeStamp") }
        lines[header] = lines[header].split(",").joinToString(",") { if (it.trim() == column) "${column}_x" else it }
        val dir = logDirectory(emptyList())
        return File(dir, "no-$column-${log.name}").apply { writeText(lines.joinToString("\n"), Charsets.ISO_8859_1) }.also { it.deleteOnExit() }
    }

    /** A public ME7Logger log with every full-throttle row (wdkba above 80) removed. */
    private fun partThrottleOnly(log: File): File {
        ReplayFixtures.require(log)
        val lines = log.readLines(Charsets.ISO_8859_1)
        val header = lines.indexOfFirst { it.startsWith("TimeStamp") }
        val throttle = lines[header].split(",").indexOfFirst { it.trim() == "wdkba" }
        val kept = lines.take(header + 3) + lines.drop(header + 3).filter { row ->
            (row.split(",").getOrNull(throttle)?.trim()?.toDoubleOrNull() ?: 100.0) <= 80.0
        }
        assertTrue(kept.size > header + 100, "the log must still hold part-throttle rows")
        val dir = logDirectory(emptyList())
        File(dir, "part-throttle-${log.name}").apply { writeText(kept.joinToString("\n"), Charsets.ISO_8859_1) }.deleteOnExit()
        return dir
    }

    // ── the map picked on the screen (#211) ───────────────────────────────

    @Test
    fun `KFVPDKSD screen follows a map picked on it without re-entering the tab and reads the logs for it`() {
        onPlatform(EcuPlatform.ME7) {
            val pair = ThrottleW10.me7InScope.first { it.xdfPath == ThrottleW10.ME7_XDF }
            val logs = logDirectory(ThrottleW10.ME7_LOGS.map(::File))
            openMe7(pair, PrivateTestData.file(pair.xdfPath), PrivateTestData.file(pair.binPath)).use { s ->
                val stock = s.bytes()
                s.fixture.clearMap(CalibrationMapSlot.KFVPDKSD) // the screen opens with nothing selected
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()
                    assertTrue(exists("kfvpdksd-missing-map"), "nothing is selected yet")
                    assertTrue(!exists("kfvpdksd-original-cell-1-1"), "no current table without a map")

                    // KFVPDKSE: a valid layout with other values (row 1 column 1: 31228, KFVPDKSD's is 31293).
                    pickOnScreen(definition(s, ThrottleW10.KFVPDKSE_Z), "KFVPDKSE")
                    assertTrue(!exists("kfvpdksd-missing-map"), "the screen counts the picked map as configured")
                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()
                    assertEquals(shownText(31228 * pair.kfvpdkFactor), tagText("kfvpdksd-original-cell-1-1"), "KFVPDKSE's table")

                    // The logs imported after the pick are read for the picked map.
                    importOnTool(chooser, logs.listFiles()!!.toList())
                    awaitScreen("a suggestion for the picked map") { exists("kfvpdksd-calculated-cell-11-11") }

                    // Back to KFVPDKSD: the table follows, the suggestion is calculated for the same axes again.
                    pickOnScreen(definition(s, ThrottleW10.KFVPDKSD_Z), "KFVPDKSD")
                    assertEquals(shownText(31293 * pair.kfvpdkFactor), tagText("kfvpdksd-original-cell-1-1"), "KFVPDKSD's table")
                    assertTrue(exists("kfvpdksd-calculated-cell-11-11"), "the suggestion stays")
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    // ── fill values (#164) ────────────────────────────────────────────────

    @Test
    fun `KFVPDKSD refuses a 16-bit map whose count is not 2 over 65536 and writes nothing`() {
        onPlatform(EcuPlatform.ME7) {
            val pair = ThrottleW10.me7InScope.first { it.xdfPath == ThrottleW10.ME7_XDF }
            val logs = logDirectory(ThrottleW10.ME7_LOGS.map(::File))
            openMe7(pair, PrivateTestData.file(pair.xdfPath), PrivateTestData.file(pair.binPath)).use { s ->
                val stock = s.bytes()
                // KFMIOP: unsigned 16-bit, 16 x 11 at 0x16186, `0.001526 * X` in the 2019 XDF. It passes a storage-only check.
                val kfmiop = definition(s, 0x16186)
                assertEquals("KFMIOP", kfmiop.tableName)
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()
                    pickOnScreen(kfmiop, "KFMIOP")
                    importOnTool(chooser, logs.listFiles()!!.toList())
                    awaitScreen("the end of the log load") { !textExists("Loading logs...") }
                    Thread.sleep(2000) // time for a suggestion to appear, if the screen were still to make one
                    val refusal = textsContaining("'KFMIOP' is not a KFVPDKSD layout: one count is 0.001526")
                    assertEquals(1, refusal.size, "the screen must refuse the map and name its count")
                    assertTrue(refusal.single().endsWith("nothing is written."), refusal.single())
                    assertTrue(!exists("kfvpdksd-calculated-cell-0-0"), "no suggestion for a map that is not KFVPDKSD")
                    onNodeWithText("Write KFVPDKSD to Rev. 1").assertIsNotEnabled()
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    /** PSPVDKUG patched to 0.940002 (30802): the FR forbids exceeding it, so the fill is 30801 (an old constant 31129 overshoots). */
    @Test
    fun `KFVPDKSD throttled fill value is one below a PSPVDKUG the BIN holds`() = fillFollowsPspvdkug(30802, 30801)

    /** The control: stock PSPVDKUG 31130 (0.950012) gives 31129. */
    @Test
    fun `KFVPDKSD throttled fill value is 31129 for the stock PSPVDKUG`() = fillFollowsPspvdkug(ThrottleW10.PSPVDKUG_RAW, 31129)

    private fun fillFollowsPspvdkug(pspvdkug: Int, throttled: Int) = onPlatform(EcuPlatform.ME7) {
        val logs = logDirectory(ThrottleW10.ME7_LOGS.map(::File))
        val bin = Files.createTempFile("mxt-w10-pspvdkug", ".bin").toFile().also { it.deleteOnExit() }
        val patched = PrivateTestData.file(ThrottleW10.STOCK).readBytes()
        patched[ThrottleW10.PSPVDKUG] = (pspvdkug and 0xff).toByte()
        patched[ThrottleW10.PSPVDKUG + 1] = (pspvdkug shr 8).toByte()
        bin.writeBytes(patched)
        // The premise: only PSPVDKUG differs from the stock bytes the other expected values are derived from.
        val differs = ThrottleW10.premise(patched)
        assertEquals(if (pspvdkug == ThrottleW10.PSPVDKUG_RAW) emptyList() else listOf("premise: PSPVDKUG differs from the stock 0002 bytes"), differs)
        val pair = Me7Pair("PSPVDKUG $pspvdkug", ThrottleW10.PSPVDKUG_XDF, bin.path, 0.000031, quick = true)
        openMe7(pair, PrivateTestData.file(pair.xdfPath), bin).use { s ->
            val chooser = FakeFileChooser()
            app(chooser) {
                openStep(CalibrationStepId.THROTTLE_HANDOFF)
                onNodeWithTag("kfvpdksd-pill-primary").performClick()
                waitForIdle()
                importOnTool(chooser, logs.listFiles()!!.toList())
                awaitScreen("a suggestion") { exists("kfvpdksd-calculated-cell-11-11") }
                assertEquals(emptyList(), textsContaining("PSPVDKUG is not in"), "this definition has PSPVDKUG")
                onNodeWithText("Write KFVPDKSD to Rev. 1").performClick()
                waitForIdle()
                onNodeWithText(SD_QUESTION).assertExists()
                onNode(hasText("Write anyway") and hasClickAction()).performClick()
                waitForIdle()
                assertEquals("Written successfully", tagText("kfvpdksd-write-status"))
            }
            val after = s.bytes()
            assertEquals(pspvdkug, u16(after, ThrottleW10.PSPVDKUG), "PSPVDKUG is read, never written")
            val sd = ThrottleW10.grid(after, ThrottleW10.KFVPDKSD_Z)
            ThrottleW10.KFVPDKSD_PATTERN.forEachIndexed { i, pattern ->
                val expected = pattern.map { if (it == 'T') throttled else ThrottleW10.OPEN }
                assertEquals(expected, sd[i + 3].toList(), "KFVPDKSD row ${i + 3} with PSPVDKUG $pspvdkug")
            }
        }
    }

    // ── the 0 % run ───────────────────────────────────────────────────────

    /** 131032 has 777 full-throttle rows and none at or below 5 % duty; all 800 of 101420 are at 0 %. */
    @Test
    fun `KFVPDKSD logs without a base-boost run need the 0 percent run until Use these logs is taken`() {
        onPlatform(EcuPlatform.ME7) {
            val pair = ThrottleW10.me7InScope.first { it.xdfPath == ThrottleW10.ME7_XDF }
            val boosted = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
            val base = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
            val logs = logDirectory(listOf(boosted, base))
            openMe7(pair, PrivateTestData.file(pair.xdfPath), PrivateTestData.file(pair.binPath)).use { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()
                    importOnTool(chooser, listOf(File(logs, boosted.name)))
                    awaitScreen("the end of the boosted log's load") { exists("kfvpdksd-use-these-logs") }
                    assertTrue(textExists(NEEDS_BASE_RUN), "no base-boost run in the boosted log")
                    assertTrue(!exists("kfvpdksd-calculated-cell-11-11"), "nothing is calculated yet")
                    assertTrue(!exists("kfvpdksd-wgdc-warning"), "the warning comes with the calculation")
                    onNodeWithText("Write KFVPDKSD to Rev. 1").assertDoesNotExist()

                    onNodeWithTag("kfvpdksd-use-these-logs").performClick()
                    awaitScreen("the table from the boosted log") { exists("kfvpdksd-calculated-cell-11-11") }
                    assertEquals(1, textsContaining("Active WGDC detected at WOT").size, "today's active-duty warning")
                    assertTrue(!textExists(NEEDS_BASE_RUN), "the empty state is gone")
                    onNodeWithText("Write KFVPDKSD to Rev. 1").assertIsEnabled()

                    // Leaving the page keeps the choice for the same logs.
                    openStep(CalibrationStepId.ALPHA_N)
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()
                    awaitScreen("the table again after leaving the page") { exists("kfvpdksd-calculated-cell-11-11") }
                    assertTrue(!textExists(NEEDS_BASE_RUN), "the choice stays")

                    // A log that is 0 % duty throughout calculates on its own, with no warning.
                    importOnTool(chooser, listOf(File(logs, base.name)))
                    keepOnly(base.name)
                    awaitScreen("the table from the 0 % log") {
                        exists("kfvpdksd-calculated-cell-11-11") && !exists("kfvpdksd-wgdc-warning")
                    }
                    assertTrue(!textExists(NEEDS_BASE_RUN), "the 0 % run is there")

                    // Picking the boosted log again is a new selection: the earlier choice does not carry over.
                    keepOnly(boosted.name)
                    awaitScreen("the empty state for the new selection") { exists("kfvpdksd-use-these-logs") }
                    assertTrue(!exists("kfvpdksd-calculated-cell-11-11"), "nothing is calculated again")
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    /** #293: the 2019 XDF has no PSPVDKUG, so the tuner types it; the page keeps it for the car. */
    @Test
    fun `KFVPDKSD keeps a typed PSPVDKUG when the tuner leaves the page and comes back`() {
        onPlatform(EcuPlatform.ME7) {
            val pair = ThrottleW10.me7InScope.first { it.xdfPath == ThrottleW10.ME7_XDF }
            val logs = logDirectory(ThrottleW10.ME7_LOGS.map(::File))
            openMe7(pair, PrivateTestData.file(pair.xdfPath), PrivateTestData.file(pair.binPath)).use { s ->
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    importOnTool(chooser, logs.listFiles()!!.toList())
                    awaitScreen("the PSPVDKUG field") { exists("kfvpdksd-pspvdkug-input") }
                    onNodeWithTag("kfvpdksd-pspvdkug-input").performTextReplacement("0.90")
                    waitForIdle()

                    openStep(CalibrationStepId.ALPHA_N)
                    openStep(CalibrationStepId.THROTTLE_HANDOFF)
                    awaitScreen("the note for the typed ratio") {
                        textsContaining("Using entered PSPVDKUG (stored 29490).").isNotEmpty()
                    }
                }
            }
        }
    }

    // ── MED9 ──────────────────────────────────────────────────────────────

    @Test
    fun `MED9 WDKUGDN names the maps the definition lacks, shows the file's map read-only and writes nothing`() = med9 { s ->
        val stock = s.bytes()
        app(FakeFileChooser()) {
            openStep(CalibrationStepId.ALPHA_N)
            onNodeWithText("KFURL, KFPRG, KUMSRL and KFWDKMSN are not in this definition").assertExists()
            onNodeWithTag("wdkugdn-inputs-open-setup").assertExists()
            onNodeWithTag("wdkugdn-original-root").assertExists()
            onNodeWithTag("wdkugdn-calculated-root").assertDoesNotExist()
            onNodeWithText("Write WDKUGDN to Rev. 1").assertIsNotEnabled()
        }
        assertContentEquals(stock, s.bytes(), "nothing was written")
    }

    @Test
    fun `MED9 KFVPDKLD is refused as not a KFVPDKSD layout and cannot be written`() = med9 { s ->
        val stock = s.bytes()
        val logs = logDirectory(listOf(File(ThrottleW10.MED9_LOG)))
        val chooser = FakeFileChooser()
        app(chooser) {
            openStep(CalibrationStepId.THROTTLE_HANDOFF)
            importOnTool(chooser, logs.listFiles()!!.toList())
            awaitScreen("the end of the log load") { !textExists("Loading logs...") }
            Thread.sleep(2000) // time for a suggestion to appear, if the screen were still to make one
            onNodeWithTag("kfvpdksd-pill-primary").performClick()
            waitForIdle()
            assertTrue(
                textExists(ThrottleW10.MED9_REFUSAL),
                "the screen must refuse KFVPDKLD: \"${ThrottleW10.MED9_REFUSAL}\". Instead a suggestion is shown=" +
                    exists("kfvpdksd-calculated-cell-0-0")
            )
            onNodeWithText(NO_SUGGESTION).assertExists()
            onNodeWithText("Write KFVPDKLD to Rev. 1").assertIsNotEnabled()
        }
        assertContentEquals(stock, s.bytes(), "nothing was written")
    }

    private fun med9(session: (ReplaySession) -> Unit) = onPlatform(EcuPlatform.MED9) {
        open(File(ThrottleW10.MED9_XDF), File(ThrottleW10.MED9_BIN), MED9_PROFILE).use(session)
    }

    // ── opening and driving the app ───────────────────────────────────────

    private fun onPlatform(platform: EcuPlatform, block: () -> Unit) {
        val previous = currentPlatform
        currentPlatform = platform
        try {
            block()
        } finally {
            currentPlatform = previous
        }
    }

    /** Opens an isolated store-backed session for [currentPlatform], then applies [profile]. */
    private fun open(xdf: File, bin: File, profile: String, ready: (ReplaySession) -> Boolean = { true }): ReplaySession {
        val s = DraftSessions.open(xdf, bin, family = currentPlatform)
        assertTrue(s.xdfLoaded, "the app never finished loading ${xdf.name}")
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (!ready(s)) {
            assertTrue(System.currentTimeMillis() < deadline, "the app never parsed ${xdf.name}'s own definitions")
            Thread.sleep(50)
        }
        s.awaitShownMatchesDisk()
        s.applyBundledProfile(profile)
        return s
    }

    /** Two ME7 definitions can list the same table names, so wait for this one's KFVPDKSD scale. */
    private fun openMe7(pair: Me7Pair, xdf: File, bin: File): ReplaySession {
        val scale = String.format(Locale.ROOT, "%.6f", pair.kfvpdkFactor)
        return open(xdf, bin, ME7_PROFILE) { s ->
            s.definitions.any { it.tableName == "KFVPDKSD" && it.zAxis.equation.startsWith(scale) }
        }
    }

    private fun app(chooser: FakeFileChooser, test: SkikoComposeUiTest.() -> Unit) {
        val navState = NavigationState() // after the platform preference, which it reads once
        runReplayUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides chooser
                ) { MxTAppWithCar(navState) }
            }
            waitForIdle()
            test()
        }
    }

    private fun logDirectory(logs: List<File>): File {
        val dir = Files.createTempDirectory("mxt-w10-logs").toFile().also { it.deleteOnExit() }
        for (log in logs) {
            ReplayFixtures.require(log)
            log.copyTo(File(dir, log.name)).deleteOnExit()
        }
        return dir
    }

    private fun selected(def: TableDefinition?, name: String): TableDefinition =
        def ?: fail("the profile selected no $name map")

    private fun definition(s: ReplaySession, zAddress: Int): TableDefinition =
        s.shown.firstOrNull { it.first.zAxis.address == zAddress }?.first
            ?: fail("no map with z at 0x${zAddress.toString(16)} in the app's map list")

    private fun ComposeUiTest.exists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.textExists(text: String): Boolean =
        onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.textsContaining(part: String): List<String> =
        onAllNodes(hasText(part, substring = true), useUnmergedTree = true).fetchSemanticsNodes()
            .map { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text } }

    /** Waits for work on the app's background threads to reach the screen. */
    private fun ComposeUiTest.waitFor(timeoutMs: Long, condition: ComposeUiTest.() -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            if (condition()) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun ComposeUiTest.awaitScreen(what: String, condition: ComposeUiTest.() -> Boolean) {
        assertTrue(waitFor(120_000, condition), "the screen never showed $what")
    }

    private fun ComposeUiTest.axisTexts(prefix: String, count: Int): List<String> = List(count) { tagText("$prefix-$it") }

    /** The 12 x 12 table under [prefix] and its ratio axis, as the definition displays the stored words. */
    private fun ComposeUiTest.assertRatioMap(what: String, x: IntArray, z: List<IntArray>, pair: Me7Pair, prefix: String) {
        val expected = z.map { row -> row.map { shownText(it * pair.kfvpdkFactor) } }
        AxisRescalerKfzwSession.assertGrid(what, expected, grid(prefix, 12, 12))
        assertEquals(x.map { shownText(it * 0.000061) }, axisTexts("$prefix-x", 12), "$what: ratio axis")
    }

    /** Selects KFVPDKSE in the screen's own map picker; the table follows without re-entering the tab (#211). */
    private fun ComposeUiTest.showKfvpdkse(s: ReplaySession) = pickOnScreen(definition(s, ThrottleW10.KFVPDKSE_Z), "KFVPDKSE")

    /** Selects [def] in the KFVPDKSD screen's own map picker. */
    private fun ComposeUiTest.pickOnScreen(def: TableDefinition, filter: String) {
        onNode(hasText("Select Map") and hasClickAction()).performClick()
        waitForIdle()
        onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(filter)
        waitForIdle()
        onNode(hasText(def.toString()) and hasClickAction()).performClick()
        onNode(hasText("Set") and hasClickAction()).performClick()
        waitForIdle()
    }

    private fun assertChangedOnly(what: String, before: ByteArray, after: ByteArray, vararg allowed: IntRange) {
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { at -> allowed.none { at in it } }
        assertTrue(outside.isEmpty(), "$what changed ${outside.size} bytes elsewhere, first at 0x${outside.firstOrNull()?.toString(16)}")
    }
}
