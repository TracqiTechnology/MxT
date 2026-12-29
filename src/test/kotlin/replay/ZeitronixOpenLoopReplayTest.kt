package replay

import replay.FuelingBandTestHelpers.writeButtonMatcher
import androidx.compose.ui.test.hasTestTag
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.bin.BinParser
import domain.port.CalibrationMapSlot
import domain.port.OpenLoopFilterSettings
import org.apache.commons.csv.CSVFormat
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.screenText
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.toolLogsLabel
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.OpenLoopPair
import support.runReplayUiTest

/**
 * End-to-end UI replay tests for Zeitronix wideband log auto-detection, pairing, Open Loop
 * correction, and MLHFM binary write-back through the real project/revision log store.
 *
 * Covers real-world Zeitronix export formats seen in tuner logs:
 *  - Unquoted, reordered 5-column headers (`Time,Zt-2 Boost,Zt-2 TPS,Zt-2 RPM,Zt-2 AFR`)
 *    crossing an hour boundary (`09:59 -> 10:00`) imported alongside an ME7Logger CSV
 *  - Revisions with multiple ME7 logs + 1 Zeitronix CSV (paired with the log of its drive, without a pick)
 *  - Rejecting raw binary `.zdl` files alongside valid `.csv` exports on import
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ZeitronixOpenLoopReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val me7OpenLoopLog = OpenLoopPair.ME7_LOG // recorded with the export
    private val me7SecondaryLog = File("example/me7/logs/me7/log_typical_20190714_085416.csv")
    private val stockZeitronixLog = OpenLoopPair.WIDEBAND_LOG

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) {
        runOnUiThread(block)
        waitForIdle()
    }

    private fun SkikoComposeUiTest.awaitTag(tag: String) =
        waitUntil(timeoutMillis = 30_000) { tagExists(tag) }

    /**
     * Rewrites the committed public Zeitronix fixture into the unquoted, reordered 5-column
     * export format (`Time,Zt-2 Boost,Zt-2 TPS,Zt-2 RPM,Zt-2 AFR`) and shifts its clock times
     * so the recording crosses `09:59:59 -> 10:00:00` while preserving every sensor sample. Its clock is
     * then minutes off the ME7 log's in every time zone, so only the RPM of the whole drive can pair the two.
     */
    private fun writeUnquotedReorderedHourCrossZeitronix(destDir: File, name: String = "zeit.csv"): File {
        val out = File(destDir, name)
        stockZeitronixLog.bufferedReader(Charsets.ISO_8859_1).use { reader ->
            val records = CSVFormat.RFC4180.parse(reader).iterator()
            var ti = -1; var afri = -1; var rpmi = -1; var boosti = -1; var tpsi = -1
            while (records.hasNext()) {
                val r = records.next()
                for (i in 0 until r.size()) {
                    when (r.get(i).trim()) {
                        "Time" -> ti = i
                        "Zt-2 AFR" -> afri = i
                        "Zt-2 RPM" -> rpmi = i
                        "Zt-2 Boost" -> boosti = i
                        "Zt-2 TPS" -> tpsi = i
                    }
                }
                if (ti >= 0 && afri >= 0 && rpmi >= 0 && boosti >= 0 && tpsi >= 0) break
            }
            var firstSec: Double? = null
            out.bufferedWriter(Charsets.ISO_8859_1).use { w ->
                w.write("Filename:C:\\logs\\pull.zdl\r\n")
                w.write("Date Exported:3/19/2023 2:34:04 PM\r\n\r\n")
                w.write("Time,Zt-2 Boost,Zt-2 TPS,Zt-2 RPM,Zt-2 AFR\r\n")
                while (records.hasNext()) {
                    val r = records.next()
                    val sp = r.get(ti).trim().split(":")
                    if (sp.size != 3) continue
                    val sec = sp[0].toDouble() * 3600 + sp[1].toDouble() * 60 + sp[2].toDouble()
                    if (firstSec == null) firstSec = sec
                    // Start 60 s before 10:00:00 so the log crosses 09:59:59 -> 10:00:00.
                    val shifted = (9 * 3600 + 59 * 60) + (sec - firstSec!!)
                    val hh = (shifted / 3600).toInt()
                    val mm = ((shifted % 3600) / 60).toInt()
                    val ss = shifted % 60.0
                    val ts = String.format(java.util.Locale.ROOT, "%02d:%02d:%06.3f", hh, mm, ss)
                    w.write("$ts,${r.get(boosti)},${r.get(tpsi)},${r.get(rpmi)},${r.get(afri)}\r\n")
                }
            }
        }
        return out
    }

    @Test
    fun `unquoted reordered hour-crossing Zeitronix CSV auto-detects, auto-loads in Open Loop, and writes MLHFM`() {
        val tmpDir = Files.createTempDirectory("mxt-zeit-e2e").toFile()
        try {
            val zeitCsv = writeUnquotedReorderedHourCrossZeitronix(tmpDir)
            LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M").use { car ->
                car.fixture.awaitDefs(AWAIT_TIMEOUT_MS)
                val mbox = car.fixture.controller.defaultProfiles.value.first { it.ecuPlatform == EcuPlatform.ME7.name }
                car.fixture.applyProfile(mbox)
                car.fixture.settings.saveOpenLoopSettings(OpenLoopFilterSettings())
                // The words below are open loop's alone: closed loop takes no sample of a drive at these engine speeds.
                car.fixture.settings.saveClosedLoopSettings(car.fixture.settings.loadClosedLoopSettings().copy(minRpm = 100_000.0))

                val chooser = FakeFileChooser()
                val nav = NavigationState()

                runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav, fixture = car.fixture)

                    // Import ME7 log + unquoted/reordered Zeitronix CSV together in one action on R0.
                    onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
                    awaitTag("revision-logs-import")
                    chooser.queueOpenMultiple(listOf(me7OpenLoopLog, zeitCsv))
                    onNodeWithTag("revision-logs-import").performClick()
                    waitForIdle()

                    // Verify automatic classification & real signal names (never Filename:...).
                    val stored = car.fixture.logLibrary.list(car.id, 0)
                    assertEquals(2, stored.size, "both ME7 and Zeitronix logs must be stored in R0")
                    val me7Stored = stored.single { it.facts.kind == LogKind.ME7LOGGER_CSV }
                    val wbStored = stored.single { it.facts.kind == LogKind.WIDEBAND_CSV }
                    assertEquals(me7OpenLoopLog.name, me7Stored.name)
                    assertEquals(zeitCsv.name, wbStored.name)
                    assertEquals(
                        listOf("Time", "Zt-2 Boost", "Zt-2 TPS", "Zt-2 RPM", "Zt-2 AFR"),
                        wbStored.facts.signals,
                        "unquoted Zeitronix header must expose the 5 real column names"
                    )
                    assertNotNull(wbStored.facts.durationSeconds)
                    assertTrue(wbStored.facts.durationSeconds!! > 100.0, "hour-crossing duration must be positive")

                    // Create draft R1 so we can write corrected MLHFM to disk.
                    onUi { nav.openStep(CalibrationStepId.MAF) }
                    waitUntil(timeoutMillis = 30_000) { car.fixture.findMap(CalibrationMapSlot.MLHFM) != null }
                    awaitTag("draft-create")
                    onNodeWithTag("draft-create").performClick()
                    awaitTag("draft-banner")

                    // Both ME7 and Zeitronix logs must auto-load from R0 with zero manual picking.
                    waitUntil(timeoutMillis = 30_000) {
                        toolLogsLabel("tool-logs") == "1 log from Rev. 0" &&
                            toolLogsLabel("tool-logs-afr") == "1 log from Rev. 0"
                    }
                    waitUntil(timeoutMillis = 30_000) {
                        me7OpenLoopLog.name in screenText() && zeitCsv.name in screenText()
                    }
                    // Wait for the open-loop correction.
                    waitUntil(timeoutMillis = 60_000) {
                        onAllNodes(hasTestTag("maf-open-percent") and hasText("%", substring = true)).fetchSemanticsNodes().isNotEmpty()
                    }

                    // Snapshot original MLHFM bytes before write.
                    val mlhfmBefore = car.fixture.findMap(CalibrationMapSlot.MLHFM)!!.second.zAxis.map { it[0] }
                    val draftFile = car.fixture.controller.openBinFlow.value
                    val bytesBefore = draftFile.readBytes()

                    // Write MLHFM to R1.
                    val writeBtn = writeButtonMatcher("maf-write-band")
                    waitUntil(timeoutMillis = 30_000) {
                        runCatching { onNode(writeBtn).assertIsEnabled(); true }.getOrDefault(false)
                    }
                    onNode(writeBtn).performClick()
                    waitForIdle()

                    // Verify BIN bytes changed on disk and re-parsed MLHFM reflects the Open Loop correction.
                    waitUntil(timeoutMillis = 30_000) {
                        !draftFile.readBytes().contentEquals(bytesBefore)
                    }
                    waitUntil(timeoutMillis = 30_000) {
                        val after = car.fixture.findMap(CalibrationMapSlot.MLHFM)?.second?.zAxis?.map { it[0] } ?: return@waitUntil false
                        after != mlhfmBefore && after.all { it.isFinite() && it >= 0.0 }
                    }
                    val afterWrite = car.fixture.findMap(CalibrationMapSlot.MLHFM)!!.second.zAxis.map { it[0] }
                    val changedBins = mlhfmBefore.indices.count { kotlin.math.abs(mlhfmBefore[it] - afterWrite[it]) > 0.1 }
                    assertTrue(changedBins > 20, "Open Loop MLHFM write must update high-voltage MAF bins (changed=$changedBins)")
                    // derive_closedloop_expected.py, "as recorded": the re-clocked export measures the same pulls.
                    for ((row, word) in mapOf(180 to 994, 200 to 1088, 300 to 3147, 375 to 5512, 400 to 6486)) {
                        assertEquals(word * 0.1, afterWrite[row], 1e-6, "MLHFM kg/h of row $row")
                    }
                    // Independently re-parse from disk with BinParser.parseToList and verify exact match with live map.
                    val mlhfmDef = car.fixture.findMap(CalibrationMapSlot.MLHFM)!!.first
                    val liveParsed = car.fixture.tables.single { it.first == mlhfmDef }
                    val diskParsed = BinParser.parseToList(ByteArrayInputStream(draftFile.readBytes()), listOf(mlhfmDef)).single()
                    assertEquals(afterWrite, liveParsed.second.zAxis.map { it[0] })
                    assertEquals(afterWrite, diskParsed.second.zAxis.map { it[0] })
                }
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `of several ME7 logs the one recorded with the Zeitronix CSV is corrected without a pick`() {
        val tmpDir = Files.createTempDirectory("mxt-zeit-multi-me7").toFile()
        try {
            val zeitCsv = writeUnquotedReorderedHourCrossZeitronix(tmpDir, "zeit_r315_style.csv")
            LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M").use { car ->
                car.fixture.awaitDefs(AWAIT_TIMEOUT_MS)
                val mbox = car.fixture.controller.defaultProfiles.value.first { it.ecuPlatform == EcuPlatform.ME7.name }
                car.fixture.applyProfile(mbox)
                car.fixture.settings.saveOpenLoopSettings(OpenLoopFilterSettings())

                val chooser = FakeFileChooser()
                val nav = NavigationState()

                runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav, fixture = car.fixture)

                    // Import 2 ME7 logs + 1 Zeitronix CSV (just like R315 on Kaleb's S4).
                    onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
                    awaitTag("revision-logs-import")
                    chooser.queueOpenMultiple(listOf(me7OpenLoopLog, me7SecondaryLog, zeitCsv))
                    onNodeWithTag("revision-logs-import").performClick()
                    waitForIdle()
                    assertEquals(3, car.fixture.logLibrary.count(car.id, 0))

                    onUi { nav.openStep(CalibrationStepId.MAF) }
                    waitUntil(timeoutMillis = 30_000) { car.fixture.findMap(CalibrationMapSlot.MLHFM) != null }
                    waitUntil(timeoutMillis = 30_000) {
                        toolLogsLabel("tool-logs-afr") == "1 log from Rev. 0" && toolLogsLabel("tool-logs") == "2 logs from Rev. 0"
                    }
                    waitUntil(timeoutMillis = 60_000) {
                        onAllNodes(hasTestTag("maf-open-percent") and hasText("%", substring = true)).fetchSemanticsNodes().isNotEmpty()
                    }
                    // The per-log lines are in the Logs view; MLHFM is the view the step opens on.
                    onNodeWithTag("maf-tab-2").performClick()
                    waitForIdle()
                    assertTrue(
                        "${me7OpenLoopLog.name}: 5 of 5 open-loop pulls measured by ${zeitCsv.name}" in screenText(),
                        "the log of the drive: ${screenText()}"
                    )
                    assertTrue(
                        Regex("${Regex.escape(me7SecondaryLog.name)}: (no open-loop pulls|\\d+ open-loop pulls?, no matching Zeitronix log)")
                            .containsMatchIn(screenText()),
                        "the log of another drive has no wideband: ${screenText()}"
                    )
                    assertFalse("Not loaded" in screenText(), "both ME7 and Zeitronix rows must be loaded")
                }
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `importing binary zdl alongside valid Zeitronix CSV rejects zdl and stores only the CSV`() {
        val tmpDir = Files.createTempDirectory("mxt-zeit-zdl").toFile()
        try {
            val zdl = File(tmpDir, "zeit.zdl").apply { writeBytes(byteArrayOf(0x5A, 0x44, 0x4C, 0x00, 0x10, 0x20)) }
            val csv = writeUnquotedReorderedHourCrossZeitronix(tmpDir, "zeit.csv")
            LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M").use { car ->
                val chooser = FakeFileChooser()
                val nav = NavigationState()

                runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                    showCarApp(chooser, nav, fixture = car.fixture)
                    onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
                    awaitTag("revision-logs-import")
                    chooser.queueOpenMultiple(listOf(zdl, csv))
                    onNodeWithTag("revision-logs-import").performClick()
                    waitForIdle()

                    val stored = car.fixture.logLibrary.list(car.id, 0)
                    assertEquals(1, stored.size, "only the valid CSV should be stored, not the binary .zdl")
                    assertEquals(LogKind.WIDEBAND_CSV, stored.single().facts.kind)
                    assertEquals("zeit.csv", stored.single().name)
                    assertTrue("binary" in screenText().lowercase(), "import feedback must explain why zeit.zdl was rejected")
                }
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
