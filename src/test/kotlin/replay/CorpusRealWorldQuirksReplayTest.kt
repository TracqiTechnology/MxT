package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.logs.LogKind
import data.logs.LogVerdicts
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.screenText
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.toolLogsLabel
import support.GatedDispatchers
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.WorkGate
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * End-to-end UI replay tests for real-world file quirks discovered by auditing the full
 * ME7 and MED17 tuner log & XDF corpora:
 *  1. Excel-re-saved ME7Logger CSV (comma-padded header rows) must keep its exact ECU part
 *     number and timestamp, never trigger false `"another ECU"` refusal, auto-load in
 *     Closed Loop, and write corrected MLHFM to disk.
 *  2. Official Dyno Spectrum MED17 XDFs with a premature `</XDFFORMAT>` tag + UTF-8 BOM
 *     DS1 CSV (Excel "CSV UTF-8") must both load cleanly in a MED17 car and run Fuel Trim.
 *  3. Mid-parse interruption race on `KfvpdksdScreen` (`Reload` + immediate `Finish draft`
 *     into a 0-log revision) must not let stale `R0` data overwrite `R1`.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class CorpusRealWorldQuirksReplayTest : ReplayTestBase() {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val me7ClosedLoopLog = File("example/me7/logs/me7/log_typical_20190120_150427.csv")
    private val me7WotLog = File("example/me7/logs/me7/log_typical_20180722_131032.csv")

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) {
        runOnUiThread(block)
        waitForIdle()
    }

    private fun SkikoComposeUiTest.awaitTag(tag: String) =
        waitUntil(timeoutMillis = 30_000) { tagExists(tag) }

    /** Mimics opening an ME7Logger CSV in Excel and re-saving it (trailing commas on every header line). */
    private fun writeExcelResavedMe7Log(source: File, destDir: File): File {
        val out = File(destDir, source.nameWithoutExtension + "_excel.csv")
        val lines = source.readLines(Charsets.ISO_8859_1)
        val namesIdx = lines.indexOfFirst { it.trimStart().startsWith("TimeStamp", ignoreCase = true) && ',' in it }
        require(namesIdx > 0) { "Expected ME7Logger header in ${source.name}" }
        val commas = ",".repeat(lines[namesIdx].count { it == ',' })
        out.bufferedWriter(Charsets.ISO_8859_1).use { w ->
            for (i in 0 until namesIdx) {
                w.write(lines[i] + commas + "\r\n")
            }
            for (i in namesIdx until lines.size) {
                w.write(lines[i] + "\r\n")
            }
        }
        return out
    }

    @Test
    fun `Excel-re-saved ME7Logger CSV keeps clean ECU identity, auto-loads in Closed Loop, and writes MLHFM`() {
        val tmp = Files.createTempDirectory("mxt-excel-me7").toFile()
        try {
            val excelLog = writeExcelResavedMe7Log(me7ClosedLoopLog, tmp)
            LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf, partNumber = "8D0907551M").use { car ->
                val mbox = car.fixture.controller.defaultProfiles.value.first { it.ecuPlatform == EcuPlatform.ME7.name }
                car.edit { it.copy(profileName = mbox.name) }

                val chooser = FakeFileChooser()
                val nav = NavigationState()

                runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav)

                    onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
                    awaitTag("revision-logs-import")
                    chooser.queueOpenMultiple(listOf(excelLog))
                    onNodeWithTag("revision-logs-import").performClick()
                    waitForIdle()

                    val stored = car.fixture.logLibrary.list(car.id, 0).single()
                    assertEquals(LogKind.ME7LOGGER_CSV, stored.facts.kind)
                    assertEquals("8D0907551M", stored.facts.partNumber, "Excel comma padding must not corrupt partNumber")
                    assertEquals("0002", stored.facts.swVersion)
                    assertNotNull(stored.facts.startedAt, "Excel comma padding must not wipe startedAt")
                    assertFalse(LogVerdicts.otherEcu(car.car, stored.facts), "own Excel-saved log must never be flagged as another ECU")

                    onUi { nav.openStep(CalibrationStepId.CLOSED_LOOP) }
                    waitUntil(timeoutMillis = 30_000) { car.fixture.findMap(CalibrationMapSlot.MLHFM) != null }
                    awaitTag("draft-create")
                    onNodeWithTag("draft-create").performClick()
                    awaitTag("draft-banner")

                    waitUntil(timeoutMillis = 30_000) { toolLogsLabel("tool-logs") == "1 log from Rev. 0" }
                    assertFalse("another ECU" in screenText(), "Closed Loop must not complain about another ECU")

                    val correctionTab = hasText("Correction") and hasClickAction()
                    waitUntil(timeoutMillis = 60_000) {
                        runCatching { onNode(correctionTab).assertIsEnabled(); true }.getOrDefault(false)
                    }
                    onNode(correctionTab).performClick()
                    waitForIdle()

                    val mlhfmTab = hasText("MLHFM") and hasClickAction()
                    val tabs = onAllNodes(mlhfmTab).fetchSemanticsNodes()
                    if (tabs.isNotEmpty()) {
                        onAllNodes(mlhfmTab)[tabs.lastIndex].performClick()
                        waitForIdle()
                    }

                    val draftFile = car.fixture.controller.openBinFlow.value
                    val bytesBefore = draftFile.readBytes()
                    val writeBtn = hasText("Write MLHFM to Rev. 1") and hasClickAction()
                    waitUntil(timeoutMillis = 30_000) {
                        runCatching { onNode(writeBtn).assertIsEnabled(); true }.getOrDefault(false)
                    }
                    onNode(writeBtn).performClick()
                    waitForIdle()
                    onNodeWithText("Yes").performClick()
                    waitForIdle()

                    waitUntil(timeoutMillis = 30_000) { !draftFile.readBytes().contentEquals(bytesBefore) }
                }
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 XDF with premature XDFFORMAT close tag and UTF-8 BOM DS1 log load cleanly and run Fuel Trim`() {
        val tmp = Files.createTempDirectory("mxt-med17-quirks").toFile()
        try {
            val stockXdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
            val stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            val stockDs1 = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")

            // Inject a premature </XDFFORMAT> mid-file right before an <XDFTABLE>, matching Dyno Spectrum DTC XDFs.
            val xdfText = stockXdf.readText(Charsets.ISO_8859_1)
            val splitAt = xdfText.indexOf("<XDFTABLE", startIndex = xdfText.length / 2)
            require(splitAt > 0) { "Could not find mid-file XDFTABLE" }
            val quirkXdf = File(tmp, "404E_premature_close.xdf").apply {
                writeText(xdfText.substring(0, splitAt) + "</XDFFORMAT>  " + xdfText.substring(splitAt), Charsets.ISO_8859_1)
            }

            // Write the DS1 CSV with a UTF-8 BOM (Excel "CSV UTF-8" export).
            val bomDs1 = File(tmp, stockDs1.name).apply {
                outputStream().use { out ->
                    out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                    out.write(stockDs1.readBytes())
                }
            }

            LogsCar.install(EcuPlatform.MED17, stockBin, quirkXdf, name = "RS3 Quirk").use { car ->
                val med17Profile = car.fixture.controller.defaultProfiles.value.first { it.ecuPlatform == EcuPlatform.MED17.name }
                car.edit { it.copy(profileName = med17Profile.name) }

                val chooser = FakeFileChooser()
                val nav = NavigationState()

                runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav)

                    waitUntil(timeoutMillis = 30_000) { car.fixture.tables.size > 500 }
                    assertNull(car.fixture.calibration.state.value.xdfParseError, "premature </XDFFORMAT> XDF must parse without error")

                    onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
                    awaitTag("revision-logs-import")
                    chooser.queueOpenMultiple(listOf(bomDs1))
                    onNodeWithTag("revision-logs-import").performClick()
                    waitForIdle()

                    val stored = car.fixture.logLibrary.list(car.id, 0).single()
                    assertEquals(LogKind.DS1_CSV, stored.facts.kind, "UTF-8 BOM DS1 log must be recognised as DS1_CSV")
                    assertTrue(stored.facts.rows > 100)

                    onUi { nav.openStep(CalibrationStepId.FUEL_TRIM) }
                    waitUntil(timeoutMillis = 30_000) { toolLogsLabel("tool-logs") == "1 log from Rev. 0" }
                    waitUntil(timeoutMillis = 60_000) {
                        val t = screenText()
                        "cells" in t.lowercase() || "samples" in t.lowercase() || "stft" in t.lowercase()
                    }
                }
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun ComposeUiTest.showsSuggestion(): Boolean =
        onAllNodesWithTag("kfvpdksd-calculated-root").fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `KfvpdksdScreen finishing draft mid-parse into a revision without logs reads R0 and never overwrites R1`() {
        val gate = WorkGate()
        val tmp = Files.createTempDirectory("mxt-superseded-parse").toFile()
        val noBoostLog = File(tmp, "log_without_boost.csv").apply {
            writeText(me7WotLog.readText(Charsets.ISO_8859_1).replace("pvdks_w", "unused_w"), Charsets.ISO_8859_1)
        }
        try {
            LogsCar.install(
                EcuPlatform.ME7, me7Bin, me7Xdf, partNumber = "8D0907551M", dispatchers = GatedDispatchers(gate)
            ).use { car ->
                val mbox = car.fixture.controller.defaultProfiles.value.first { it.ecuPlatform == EcuPlatform.ME7.name }
                car.edit { it.copy(profileName = mbox.name) }

                val chooser = FakeFileChooser()
                val nav = NavigationState()

                runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav)

                    onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
                    awaitTag("revision-logs-import")
                    chooser.queueOpenMultiple(listOf(me7WotLog))
                    onNodeWithTag("revision-logs-import").performClick()
                    waitForIdle()

                    onUi { nav.openStep(CalibrationStepId.THROTTLE_HANDOFF) }
                    awaitTag("draft-create")
                    onNodeWithTag("draft-create").performClick()
                    awaitTag("draft-banner")

                    waitUntil(timeoutMillis = 30_000) { toolLogsLabel("tool-logs") == "1 log from Rev. 0" }
                    // The log holds no base-boost run: its table is behind "Use these logs".
                    awaitTag("kfvpdksd-use-these-logs")
                    onNodeWithTag("kfvpdksd-use-these-logs").performClick()
                    waitForIdle()
                    waitUntil(timeoutMillis = 60_000) {
                        runCatching { onNode(hasText("Write KFVPDKSD to Rev. 1") and hasClickAction()).assertIsEnabled(); true }.getOrDefault(false)
                    }

                    onNodeWithTag("kfvpdksd-pill-primary").performClick()
                    waitForIdle()
                    assertTrue(showsSuggestion(), "R0's logs give a suggestion")

                    // Trigger Reload on R0 and finish draft R1 (which has 0 logs) while that load is unfinished.
                    gate.holdOnly {
                        onNodeWithTag("tool-logs-reload").performClick()
                        waitForIdle()
                    }
                    onNodeWithTag("draft-finish").performClick()
                    awaitTag("draft-finish-name")
                    onNodeWithTag("draft-finish-name").performTextReplacement("v1-empty")
                    onNodeWithTag("draft-finish-confirm").performClick()
                    waitForIdle()

                    // Throttle handoff reads every revision whose boost agrees, so Rev. 1, without a log of its own, reads Rev. 0's.
                    waitUntil(timeoutMillis = 30_000) { toolLogsLabel("tool-logs") == "1 log from Rev. 0" }
                    val saved = car.fixture.store.revisionBin(car.id, 1).readBytes()
                    // Supersede that set while its parse is still held: read only a Rev. 1 log that has no boost channel.
                    importOnTool(chooser, listOf(noBoostLog), revision = 1)
                    keepOnly(noBoostLog.name)
                    waitUntil(timeoutMillis = 30_000) { toolLogsLabel("tool-logs") == "1 log from Rev. 1" }
                    waitUntil(timeoutMillis = 30_000) { !showsSuggestion() }

                    // The superseded parse of Rev. 0's log completes now; none of it may reach the screen or Rev. 1's file.
                    gate.release()
                    gate.awaitQuiescent()
                    waitForIdle()
                    assertEquals("1 log from Rev. 1", toolLogsLabel("tool-logs"))
                    assertFalse(showsSuggestion(), "a late parse of Rev. 0's log must not give a suggestion for a set without it")
                    onNode(hasText("Write KFVPDKSD", substring = true) and hasClickAction()).assertIsNotEnabled()
                    assertTrue(saved.contentEquals(car.fixture.store.revisionBin(car.id, 1).readBytes()), "a late parse must not write into Rev. 1")
                }
            }
        } finally {
            tmp.deleteRecursively()
        }
    }
}
