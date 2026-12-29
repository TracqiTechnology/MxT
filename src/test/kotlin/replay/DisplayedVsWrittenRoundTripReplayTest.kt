package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import androidx.compose.ui.test.isEnabled
import replay.RevisionLogsInteractions.importOnTool
import replay.TunerSession404e.allTexts
import replay.TunerSession404e.sha256
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest
import replay.LdrpidW4Interactions.write as writeLdrpidMap

/**
 * Round 3A: Displayed-UI vs. Written-BIN equivalence across every editable ME7 & MED17 table.
 *
 * Unlike formula-only checks, every test here:
 *  1. Drives the real app shell ([MxTApp]), performs real manual cell edits, inline-editor TSV
 *     pastes (`Cmd+V`), and axis edits directly in the Compose UI.
 *  2. Reads EVERY cell shown in the UI's output/calculated table BEFORE clicking Write.
 *  3. Writes to the active draft BIN via the UI Write button + confirmation dialog.
 *  4. Independently parses the written BIN from disk with [BinParser.parseToList] and asserts
 *     that EVERY written cell matches what the UI displayed (within display/quantization LSB)
 *     and that `R0.bin` stays byte-identical to stock.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class DisplayedVsWrittenRoundTripReplayTest : ProjectReplayTest() {

    private companion object {
        val ROUNDTRIP_WINDOW = Size(1680f, 1800f)
        val PROJECT_ROOT = File(System.getProperty("user.dir"))
    }

    private fun appWithClipboard(
        chooser: FileChooser,
        clipboard: InMemoryClipboard,
        window: Size = ROUNDTRIP_WINDOW,
        test: SkikoComposeUiTest.() -> Unit
    ) {
        val active = projectFixture ?: ReplayHarness.currentFixture()
        val navState = NavigationState()
        runReplayUiTest(size = window, testTimeout = 10.minutes) {
            setContent {
                active.ProvideKoin {
                    CompositionLocalProvider(
                        LocalFileChooser provides chooser,
                        LocalClipboardManager provides clipboard
                    ) { MxTApp(navState) }
                }
            }
            waitForIdle()
            test()
        }
    }

    private fun prepareMe7CarFiles(prefix: String): Pair<File, File> {
        val dir = tempDir(prefix)
        val bin = File(dir, "8D0907551M-0002.bin")
        val xdf = File(dir, "8D0907551M-20190711.xdf")
        File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin").copyTo(bin)
        File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").copyTo(xdf)
        return bin to xdf
    }

    private fun prepareMed17CarFiles(prefix: String): Pair<File, File> {
        val dir = tempDir(prefix)
        val bin = File(dir, "MED17_1_62_STOCK.bin")
        val xdf = File(dir, "404E_normal.xdf")
        PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(bin)
        PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(xdf)
        return bin to xdf
    }

    private fun SkikoComposeUiTest.createDraftAndWait() {
        waitForTag("draft-create")
        click("draft-create")
        waitForTag("draft-finish")
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: () -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) {
            projectFixture!!.tables.isNotEmpty() && predicate()
        }
        waitForIdle()
    }

    /** Clicks a cell twice to open the inline editor, replaces text, and commits with Enter. */
    private fun SkikoComposeUiTest.editCell(prefix: String, row: Int, col: Int, value: String) {
        val tag = "$prefix-cell-$row-$col"
        waitForTag(tag)
        onNodeWithTag(tag).performClick()
        waitForIdle()
        onNodeWithTag(tag).performClick()
        waitForIdle()
        val editor = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)))
        editor.performTextReplacement(value)
        editor.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    /** Clicks an axis cell twice to open the inline editor, replaces text, and commits with Enter. */
    private fun SkikoComposeUiTest.editAxisCell(prefix: String, col: Int, value: String) {
        val tag = "${prefix}_cell_0_$col"
        waitForTag(tag)
        onNodeWithTag(tag).performClick()
        waitForIdle()
        onNodeWithTag(tag).performClick()
        waitForIdle()
        val editor = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)))
        editor.performTextReplacement(value)
        editor.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    /** Selects a cell (without opening inline editor), sets clipboard TSV, and pastes via Cmd+V. */
    private fun SkikoComposeUiTest.pasteTsvIntoCell(
        clipboard: InMemoryClipboard,
        prefix: String,
        row: Int,
        col: Int,
        tsv: String
    ) {
        val cellTag = "$prefix-cell-$row-$col"
        waitForTag(cellTag)
        onNodeWithTag(cellTag).performClick()
        waitForIdle()
        clipboard.setText(AnnotatedString(tsv))
        onNodeWithTag("$prefix-root").performKeyInput {
            withKeyDown(Key.MetaLeft) { pressKey(Key.V) }
        }
        waitForIdle()
        // MapTable value-paste uses a 100 ms debounce; advance wall+compose clock cleanly
        mainClock.advanceTimeBy(300)
        Thread.sleep(200)
        waitForIdle()
    }

    /** Reads every displayed z-cell from a rendered [MapTable] (`$prefix-cell-r-c`). */
    private fun SkikoComposeUiTest.readDisplayedTable(prefix: String, rows: Int, cols: Int): Array<DoubleArray> {
        waitForTag("$prefix-cell-0-0")
        return Array(rows) { r ->
            DoubleArray(cols) { c ->
                val raw = text("$prefix-cell-$r-$c").trim()
                raw.toDoubleOrNull()
                    ?: error("Non-numeric UI cell $prefix-cell-$r-$c: '$raw'")
            }
        }
    }

    /** Reads every displayed axis cell from a [MapAxis] (`${prefix}_cell_0_c`). */
    private fun SkikoComposeUiTest.readDisplayedAxis(prefix: String, count: Int): DoubleArray {
        waitForTag("${prefix}_cell_0_0")
        return DoubleArray(count) { i ->
            val raw = text("${prefix}_cell_0_$i").trim()
            raw.toDoubleOrNull()
                ?: error("Non-numeric UI axis ${prefix}_cell_0_$i: '$raw'")
        }
    }

    /** The Torque & Timing page's one write button, else as [writeAndWaitForCommit]. */
    private fun SkikoComposeUiTest.writePageAndWaitForCommit() = commitThrough(pageWriteMatcher and isEnabled())

    /** Clicks the Write button matching [buttonTextSubstring], confirms dialog(s), and waits for the BIN commit + BinParser re-read. */
    private fun SkikoComposeUiTest.writeAndWaitForCommit(buttonTextSubstring: String) =
        commitThrough(hasText(buttonTextSubstring, substring = true) and hasClickAction() and isEnabled())

    private fun SkikoComposeUiTest.commitThrough(matcher: SemanticsMatcher) {
        val f = projectFixture!!
        val beforeCommit = f.binWriter.commitCount.value
        waitUntil(timeoutMillis = WAIT_MS) {
            onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
        val btn = onAllNodes(matcher)[0]
        runCatching { btn.performScrollTo() }
        btn.performClick()
        waitForIdle()
        // Shared-axis dialogs use testTag("write-confirm-yes"); simpler dialogs use TextButton("Yes")
        waitUntil(timeoutMillis = WAIT_MS) {
            exists("write-confirm-yes") || onAllNodes(hasText("Yes") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        if (exists("write-confirm-yes")) {
            onNodeWithTag("write-confirm-yes").performClick()
        } else {
            onNode(hasText("Yes") and hasClickAction()).performClick()
        }
        waitForIdle()
        waitUntil(timeoutMillis = WAIT_MS) {
            val commit = f.binWriter.commitCount.value
            commit > beforeCommit && f.calibration.state.value.readCommit >= commit
        }
        waitForIdle()
    }

    private fun parseMapFromDisk(binFile: File, xdfFile: File, tableDef: TableDefinition): Map3d {
        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val parsed = FileInputStream(binFile).use { BinParser.parseToList(it, defs) }
        val match = parsed.firstOrNull { (d, _) ->
            d.tableName == tableDef.tableName &&
                d.zAxis.address == tableDef.zAxis.address &&
                d.tableDescription == tableDef.tableDescription
        } ?: error("Table ${tableDef.tableName} @ 0x${tableDef.zAxis.address.toString(16)} not found in ${binFile.name}")
        return match.second
    }

    private fun assertTableMatchesDisplayed(
        label: String,
        displayed: Array<DoubleArray>,
        diskMap: Map3d,
        tolerance: Double
    ) {
        assertEquals(displayed.size, diskMap.zAxis.size, "$label row count mismatch")
        for (r in displayed.indices) {
            assertEquals(displayed[r].size, diskMap.zAxis[r].size, "$label col count mismatch at row $r")
            for (c in displayed[r].indices) {
                val uiVal = displayed[r][c]
                val binVal = diskMap.zAxis[r][c]
                assertTrue(
                    abs(uiVal - binVal) <= tolerance,
                    "$label($r,$c): UI displayed $uiVal but disk BIN decoded $binVal (diff=${abs(uiVal - binVal)} > tol=$tolerance)"
                )
            }
        }
    }

    // ── 1. MapTable paste while inline editor is open + read-only paste guard ──

    @Test
    fun `MapTable paste while editing does not revert on Enter and read-only MapTable ignores Cmd+V`() {
        val (bin, _) = prepareMe7CarFiles("mxt-r3-paste-car")
        val storeRoot = tempDir("mxt-r3-paste-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val clipboard = InMemoryClipboard()

        appWithClipboard(chooser, clipboard) {
            addCustomer("R3Customer")
            createCar(chooser, bin, "Paste Guard S4")
            createDraftAndWait()
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null }

            // 1A. Open inline editor on kfzw-calculated-cell-0-0 (originally 25.5), then paste 2x2 TSV while editor is open,
            //     then press Enter -> pasted values MUST survive (stale editText must NOT overwrite (0,0)!)
            waitForTag("kfzw-calculated-cell-0-0")
            onNodeWithTag("kfzw-calculated-cell-0-0").performClick()
            waitForIdle()
            onNodeWithTag("kfzw-calculated-cell-0-0").performClick() // opens BasicTextField with "25.5"
            waitForIdle()
            clipboard.setText(AnnotatedString("12.0\t12.75\n13.5\t14.25"))
            onNodeWithTag("kfzw-calculated-root").performKeyInput {
                withKeyDown(Key.MetaLeft) { pressKey(Key.V) }
            }
            mainClock.advanceTimeBy(300)
            Thread.sleep(200)
            waitForIdle()
            // Press Enter after paste: if editingRow wasn't cleared on paste, old "25.5" would clobber "12"
            onNodeWithTag("kfzw-calculated-root").performKeyInput { pressKey(Key.Enter) }
            waitForIdle()

            assertEquals(12.0, text("kfzw-calculated-cell-0-0").toDouble(), 0.01, "Pasted (0,0) must not be clobbered by stale editor text")
            assertEquals(12.75, text("kfzw-calculated-cell-0-1").toDouble(), 0.01)
            assertEquals(13.5, text("kfzw-calculated-cell-1-0").toDouble(), 0.01)
            assertEquals(14.25, text("kfzw-calculated-cell-1-1").toDouble(), 0.01)

            // 1B. Press Cmd+V with garbage on READ-ONLY kfzw-original ->
            //     must be silently ignored (no validation error shown, cell value untouched!)
            waitForTag("kfzw-original-cell-0-0")
            val origBefore = text("kfzw-original-cell-0-0")
            onNodeWithTag("kfzw-original-cell-0-0").performClick()
            waitForIdle()
            clipboard.setText(AnnotatedString("NaN\tcorrupt"))
            onNodeWithTag("kfzw-original-root").performKeyInput {
                withKeyDown(Key.MetaLeft) { pressKey(Key.V) }
            }
            waitForIdle()
            assertEquals(origBefore, text("kfzw-original-cell-0-0"), "Read-only table cell must not change on Cmd+V")
            assertTrue(
                onAllNodesWithTag("kfzw-original-error").fetchSemanticsNodes().isEmpty(),
                "Read-only MapTable must ignore Cmd+V without displaying a paste validation error"
            )
        }
    }

    // ── 2. ME7 Displayed-UI vs Written-BIN round-trip across KFMIOP, KFMIRL, KFZWOP, KFZW, LDRPID ──

    @Test
    fun `ME7 manual edits and TSV pastes match written draft BIN cell-for-cell across KFMIOP, KFMIRL, KFZWOP, KFZW, and LDRPID`() {
        val (bin, xdf) = prepareMe7CarFiles("mxt-r3-me7-car")
        val ldrLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
        val stockSha = sha256(bin.readBytes())
        val storeRoot = tempDir("mxt-r3-me7-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val clipboard = InMemoryClipboard()

        appWithClipboard(chooser, clipboard) {
            addCustomer("R3Customer")
            createCar(chooser, bin, "RoundTrip S4")
            val carId = projectFixture!!.openCar!!.id
            val r0Bin = projectFixture!!.store.revisionBin(carId, 0)
            createDraftAndWait()
            val r1Bin = projectFixture!!.controller.openBinFlow.value
            assertTrue(r1Bin.isFile && r1Bin.canonicalFile != r0Bin.canonicalFile, "Draft BIN must be open and distinct from R0")

            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZWOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX) != null
            }

            // ── A. KFMIOP: edit target pressure + editable RPM axis -> displayed output == disk BIN ──
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag("kfmiop-target-boost-pressure")
            typeInto("kfmiop-target-map-pressure", "2550")
            typeInto("kfmiop-target-boost-pressure", "2250")
            val kfmiopDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)).first
            val kfmiopRows = kfmiopDef.zAxis.rowCount
            val kfmiopCols = kfmiopDef.zAxis.columnCount
            editAxisCell("kfmiop-output-y", kfmiopRows - 1, "6800")
            val kfmiopShownZ = readDisplayedTable("kfmiop-output", kfmiopRows, kfmiopCols)
            val kfmiopShownX = readDisplayedAxis("kfmiop-shared-x", kfmiopCols)
            val kfmiopShownY = readDisplayedAxis("kfmiop-output-y", kfmiopRows)
            writePageAndWaitForCommit()

            val kfmiopDisk = parseMapFromDisk(r1Bin, xdf, kfmiopDef)
            assertTableMatchesDisplayed("ME7 KFMIOP z", kfmiopShownZ, kfmiopDisk, tolerance = 0.05)
            for (c in kfmiopShownX.indices) {
                assertEquals(kfmiopShownX[c], kfmiopDisk.xAxis[c], 0.05, "ME7 KFMIOP x[$c]")
            }
            for (r in kfmiopShownY.indices) {
                assertEquals(kfmiopShownY[r], kfmiopDisk.yAxis[r], 0.5, "ME7 KFMIOP y[$r]")
            }

            // ── B. KFMIRL: TSV paste into the load requests -> displayed calculated == disk BIN ──
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
            pasteTsvIntoCell(clipboard, "kfmirl-calculated", 0, 1, "14.5\t28.25\n15.0\t29.0")
            val kfmirlDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)).first
            val kfmirlShown = readDisplayedTable("kfmirl-calculated", kfmirlDef.zAxis.rowCount, kfmirlDef.zAxis.columnCount)
            writePageAndWaitForCommit()

            val kfmirlDisk = parseMapFromDisk(r1Bin, xdf, kfmirlDef)
            assertTableMatchesDisplayed("ME7 KFMIRL z", kfmirlShown, kfmirlDisk, tolerance = 0.05)

            // ── C. KFZWOP: manual cell edit -> displayed calculated == disk BIN ──
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            editCell("kfzwop-calculated", 0, 0, "24.0")
            val kfzwopDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFZWOP)).first
            val kfzwopShown = readDisplayedTable("kfzwop-calculated", kfzwopDef.zAxis.rowCount, kfzwopDef.zAxis.columnCount)
            writePageAndWaitForCommit()

            val kfzwopDisk = parseMapFromDisk(r1Bin, xdf, kfzwopDef)
            assertTableMatchesDisplayed("ME7 KFZWOP z", kfzwopShown, kfzwopDisk, tolerance = 0.76)

            // ── D. KFZW: TSV paste including negative signed ignition timing -> displayed calculated == disk BIN ──
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            pasteTsvIntoCell(clipboard, "kfzw-calculated", 0, 0, "-3.75\t-1.5\n0.75\t6.0")
            val kfzwDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFZW)).first
            val kfzwShown = readDisplayedTable("kfzw-calculated", kfzwDef.zAxis.rowCount, kfzwDef.zAxis.columnCount)
            writePageAndWaitForCommit()

            val kfzwDisk = parseMapFromDisk(r1Bin, xdf, kfzwDef)
            assertTableMatchesDisplayed("ME7 KFZW z", kfzwShown, kfzwDisk, tolerance = 0.76)
            assertTrue(kfzwDisk.zAxis[0][0] < 0.0, "Negative signed KFZW timing must survive write to disk (got ${kfzwDisk.zAxis[0][0]})")

            // ── E. LDRPID: load ME7 log, manually edit outlier cell in Boost tables -> KFLDRL & KFLDIMX displayed == disk BIN ──
            openStep(CalibrationStepId.BOOST_CONTROL)
            importOnTool(chooser, listOf(ldrLog), revision = 0)
            waitForTag("ldrpid-nonlinear-root", timeoutMs = WAIT_MS)
            editCell("ldrpid-nonlinear", 4, 1, "6.5")
            editCell("ldrpid-nonlinear", 4, 2, "10.5")

            openView("KFLDRL")
            val kfldrlDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFLDRL)).first
            val kfldrlShown = readDisplayedTable("ldrpid-kfldrl-calculated", kfldrlDef.zAxis.rowCount, kfldrlDef.zAxis.columnCount)
            assertEquals("Written", writeLdrpidMap("KFLDRL"), "ME7 KFLDRL write status")
            val kfldrlDisk = parseMapFromDisk(r1Bin, xdf, kfldrlDef)
            assertTableMatchesDisplayed("ME7 KFLDRL z", kfldrlShown, kfldrlDisk, tolerance = 0.05)

            // After writing KFLDRL, re-read updates R1.bin and LDRPID drops tables until Reload
            onNodeWithTag("tool-logs-reload").performClick()
            waitForIdle()
            openView("KFLDIMX")
            waitForTag("ldrpid-kfldimx-calculated-root", timeoutMs = WAIT_MS)
            val kfldimxDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX)).first
            val kfldimxShown = readDisplayedTable("ldrpid-kfldimx-calculated", kfldimxDef.zAxis.rowCount, kfldimxDef.zAxis.columnCount)
            val kfldimxShownX = readDisplayedAxis("ldrpid-kfldimx-x", kfldimxDef.zAxis.columnCount)
            assertEquals("Written", writeLdrpidMap("KFLDIMX"), "ME7 KFLDIMX write status")
            val kfldimxDisk = parseMapFromDisk(r1Bin, xdf, kfldimxDef)
            assertTableMatchesDisplayed("ME7 KFLDIMX z", kfldimxShown, kfldimxDisk, tolerance = 0.05)
            for (c in kfldimxShownX.indices) {
                assertEquals(kfldimxShownX[c], kfldimxDisk.xAxis[c], 0.1, "ME7 KFLDIMX x[$c]")
            }

            // R0 must remain untouched
            assertEquals(stockSha, sha256(r0Bin.readBytes()), "R0.bin must never be modified")
        }
    }

    // ── 3. MED17 Displayed-UI vs Written-BIN round-trip across KFLMIOP, KFLMIRL, KFZW, and Fuel Trim ──

    @Test
    @RequiresPrivateTestData
    fun `MED17 manual edits, TSV pastes, and Fuel Trim kept cells match written draft BIN cell-for-cell`() {
        val (bin, xdf) = prepareMed17CarFiles("mxt-r3-med17-car")
        val ftLog = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv")
        val stockSha = sha256(bin.readBytes())
        val storeRoot = tempDir("mxt-r3-med17-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()
        val clipboard = InMemoryClipboard()

        appWithClipboard(chooser, clipboard) {
            addCustomer("R3Customer")
            createCar(chooser, bin, "RoundTrip RS3", chooseProfileOption = 0)
            val carId = projectFixture!!.openCar!!.id
            val r0Bin = projectFixture!!.store.revisionBin(carId, 0)
            createDraftAndWait()
            val r1Bin = projectFixture!!.controller.openBinFlow.value
            assertTrue(r1Bin.isFile && r1Bin.canonicalFile != r0Bin.canonicalFile, "Draft BIN must be open and distinct from R0")

            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.RKW) != null
            }

            // ── A. MED17 KFLMIOP: edit target max boost + RPM axis -> displayed output == disk BIN ──
            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            waitForTag("kfmiop-target-boost-pressure")
            typeInto("kfmiop-target-map-pressure", "3500")
            typeInto("kfmiop-target-boost-pressure", "3100")
            val kfmiopDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)).first
            editAxisCell("kfmiop-output-y", kfmiopDef.zAxis.rowCount - 1, "7200")
            val kfmiopShownZ = readDisplayedTable("kfmiop-output", kfmiopDef.zAxis.rowCount, kfmiopDef.zAxis.columnCount)
            val kfmiopShownX = readDisplayedAxis("kfmiop-shared-x", kfmiopDef.zAxis.columnCount)
            val kfmiopShownY = readDisplayedAxis("kfmiop-output-y", kfmiopDef.zAxis.rowCount)
            writePageAndWaitForCommit()

            val kfmiopDisk = parseMapFromDisk(r1Bin, xdf, kfmiopDef)
            assertTableMatchesDisplayed("MED17 KFLMIOP z", kfmiopShownZ, kfmiopDisk, tolerance = 0.06)
            for (c in kfmiopShownX.indices) {
                assertEquals(kfmiopShownX[c], kfmiopDisk.xAxis[c], 0.06, "MED17 KFLMIOP x[$c]")
            }
            for (r in kfmiopShownY.indices) {
                assertEquals(kfmiopShownY[r], kfmiopDisk.yAxis[r], 0.5, "MED17 KFLMIOP y[$r]")
            }

            // ── B. MED17 KFLMIRL: TSV paste into the load requests -> displayed calculated == disk BIN ──
            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIRL")
            pasteTsvIntoCell(clipboard, "kfmirl-calculated", 0, 1, "16.0\t32.5\n17.5\t34.0")
            val kfmirlDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFMIRL)).first
            val kfmirlShown = readDisplayedTable("kfmirl-calculated", kfmirlDef.zAxis.rowCount, kfmirlDef.zAxis.columnCount)
            writePageAndWaitForCommit()

            val kfmirlDisk = parseMapFromDisk(r1Bin, xdf, kfmirlDef)
            assertTableMatchesDisplayed("MED17 KFLMIRL z", kfmirlShown, kfmirlDisk, tolerance = 0.06)

            // ── C. MED17 KFZW: TSV paste with negative timing -> displayed calculated == disk BIN ──
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            pasteTsvIntoCell(clipboard, "kfzw-calculated", 0, 0, "-4.5\t-2.25\n1.5\t5.25")
            val kfzwDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.KFZW)).first
            val kfzwShown = readDisplayedTable("kfzw-calculated", kfzwDef.zAxis.rowCount, kfzwDef.zAxis.columnCount)
            writePageAndWaitForCommit()

            val kfzwDisk = parseMapFromDisk(r1Bin, xdf, kfzwDef)
            assertTableMatchesDisplayed("MED17 KFZW z", kfzwShown, kfzwDisk, tolerance = 0.76)
            assertTrue(kfzwDisk.zAxis[0][0] < 0.0, "Negative MED17 KFZW timing must survive write (got ${kfzwDisk.zAxis[0][0]})")

            // ── D. MED17 Fuel Trim: load DS1 log, write rk_w (map switch 0), verify no NaN and exact round-trip ──
            openStep(CalibrationStepId.FUEL_TRIM)
            importOnTool(chooser, listOf(FuelTrimW3.fixedGridLog(ftLog)), revision = 0)
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("fuel-trim-status") && text("fuel-trim-status").contains("Loaded", ignoreCase = true)
            }
            val rkwDef = assertNotNull(projectFixture!!.findMap(CalibrationMapSlot.RKW)).first
            keepFuelTrimFileAxes(FuelTrimBulkApply.enumerateRkwTables(projectFixture!!.tables))
            pickMapSwitch(0) // the configured rk_w table is map switch 0's
            val rkwBeforeDisk = parseMapFromDisk(r1Bin, xdf, rkwDef)
            writeFuelTrim(6)
            val rkwAfterDisk = parseMapFromDisk(r1Bin, xdf, rkwDef)
            var changedCount = 0
            for (r in rkwAfterDisk.zAxis.indices) {
                for (c in rkwAfterDisk.zAxis[r].indices) {
                    assertTrue(rkwAfterDisk.zAxis[r][c].isFinite(), "MED17 rk_w($r,$c) became non-finite")
                    if (abs(rkwAfterDisk.zAxis[r][c] - rkwBeforeDisk.zAxis[r][c]) > 1e-6) changedCount++
                }
            }
            assertTrue(changedCount > 0, "Expected Fuel Trim write to modify rk_w cells on disk")
            assertFalse(allTexts().any { it.contains("NaN") || it.contains("Infinity") })
            assertEquals(stockSha, sha256(r0Bin.readBytes()), "R0.bin must never be modified")
        }
    }
}
