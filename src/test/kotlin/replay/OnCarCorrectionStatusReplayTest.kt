package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.logs.ImportResult
import data.logs.LogDateRange
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import domain.session.CarFlowHistory
import domain.session.FlowStop
import domain.session.StepStatus
import domain.session.currentFlow
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAF
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.VE_MODEL
import replay.FuelingBandTestHelpers.isBandWriteEnabled
import replay.RevisionLogsInteractions.markUnderTag
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import support.runReplayUiTest
import ui.navigation.NavigationState
import ui.screens.ldrpid.BoostControlView
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class OnCarCorrectionStatusReplayTest : ReplayTestBase() {
    @Test
    fun `MAF and its MLHFM dot agree when the on-car revision differs from the open revision`() {
        verify(MAF, "MLHFM", "maf-write-band", CalibrationMapSlot.MLHFM, "MLHFM", "Fueling differs") {
            File(ClosedOpenLoopW8.ME7_LOG)
        }
    }

    @Test
    fun `Knock and its dot agree when the on-car revision differs from the open revision`() {
        verify(TORQUE_TIMING, "Knock", "torque-timing-write-band", CalibrationMapSlot.KFZW, "KFZW", "Ignition differs") { root ->
            knock(root, "knock.csv", samples = 20)
        }
    }

    @Test
    fun `VE Model and its dot agree when the on-car revision differs from the open revision`() {
        verify(VE_MODEL, null, "vemodel-write-band", CalibrationMapSlot.KFPBRK, "KFPBRK", "VE differs") { root ->
            File(root, "ve.csv").apply { writeText(VeModelReplayTest.pull(kfurl = 0.115, requestedKfurl = 0.097)) }
        }
    }

    @Test
    fun `PID gains and its dot use on-car optimizer logs even outside the sweep pool`() {
        verify(BOOST_CONTROL, "PID gains", "ldrpid-pid-write-band", CalibrationMapSlot.KFLDRQ2, "KFLDRQ2",
            "Gains differ", excludeFromPool = true, log = ::overshoot)
    }

    @Test
    fun `changed gains keep PID tracking but hold back the optimizer and its dot`() {
        verifyRevision(BOOST_CONTROL, "PID gains", "ldrpid-pid-write-band", CalibrationMapSlot.KFLDRQ2, "KFLDRQ2",
            "Gains differ", excludeFromPool = false, equal = false, log = ::overshoot)
    }

    @Test
    fun `MAF and its dot agree for closed-loop logs of another revision ticked by hand`() {
        verifyHandPick(MAF, "MLHFM", "maf-write-band", CalibrationMapSlot.MLHFM, "MLHFM", "Fueling differs",
            onCar = { listOf(File(ClosedOpenLoopW8.ME7_LOG)) },
            open = { listOf(File(ClosedOpenLoopW8.ME7_LOG_2)) })
    }

    @Test
    fun `MAF and its dot agree for open-loop logs of another revision ticked by hand`() {
        verifyHandPick(MAF, "MLHFM", "maf-write-band", CalibrationMapSlot.MLHFM, "MLHFM", "Fueling differs",
            onCar = { listOf(File(ClosedOpenLoopW8.OPEN_LOG), File(ClosedOpenLoopW8.AFR_LOG)) },
            open = { listOf(File(ClosedOpenLoopW8.ME7_LOG)) })
    }

    @Test
    fun `Knock and its dot agree for logs of another revision ticked by hand`() {
        verifyHandPick(TORQUE_TIMING, "Knock", "torque-timing-write-band", CalibrationMapSlot.KFZW, "KFZW",
            "Ignition differs",
            onCar = { listOf(knock(it, "knock.csv", samples = 20)) },
            open = { listOf(knock(it, "knock again.csv", samples = 30)) })
    }

    @Test
    fun `a pick made by hand before a MAF write is not carried to the revision holding that correction`() {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val fixture = car.fixture
            fixture.awaitTables()
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val tables = fixture.awaitTables()
            fixture.selectMap(CalibrationMapSlot.MLHFM, fixture.findMap(CalibrationMapSlot.MLHFM)?.first
                ?: tables.first { (def, map) -> def.tableName == "MLHFM" && map.zAxis.any { it.isNotEmpty() } }.first)
            val imported = fixture.logLibrary.import(
                car.car, 0, listOf(File(ClosedOpenLoopW8.ME7_LOG), File(ClosedOpenLoopW8.ME7_LOG_2)),
            ).map { assertIs<ImportResult.Imported>(it).log }

            val nav = NavigationState()
            val band = "maf-write-band"
            runReplayUiTest(size = Size(1440f, 900f)) {
                showCarApp(FakeFileChooser(), nav, fixture = fixture)
                runOnUiThread { assertTrue(nav.openStep(MAF, "MLHFM")) }
                waitUntil("both logs offer a write", timeoutMillis = 30_000) { isBandWriteEnabled(band) }
                onNodeWithTag("tool-logs-change").performClick()
                onNodeWithTag("change-logs-check-${imported.last().id}").performClick()
                onNodeWithTag("change-logs-apply").performClick()
                waitUntil("the log left ticked offers a write", timeoutMillis = 30_000) {
                    textUnderTag("tool-logs-label")?.startsWith("1 log from Rev. 0") == true && isBandWriteEnabled(band)
                }
                onNode(FuelingBandTestHelpers.writeButtonMatcher(band)).performClick()
                waitUntil("the draft holds the correction", timeoutMillis = 30_000) { tagExists("draft-finish") }
                onNodeWithTag("draft-finish").performClick()
                waitUntil("the name is asked", timeoutMillis = 30_000) { tagExists("draft-finish-name") }
                onNodeWithTag("draft-finish-name").performTextReplacement("Corrected")
                onNodeWithTag("draft-finish-confirm").performClick()
                waitUntil("Rev. 1 is read", timeoutMillis = 60_000) {
                    fixture.openCar?.activeRevision == 1 && !tagExists("draft-banner") &&
                        fixture.calibration.state.value.let {
                            !it.isReading && it.mapSource == fixture.store.revisionBin(car.id, 1)
                        }
                }

                // Named rather than waited for alone, so that a failure says what the page shows.
                runCatching {
                    waitUntil("the pick is left behind", timeoutMillis = 30_000) {
                        textUnderTag("tool-logs-label") == "No logs selected"
                    }
                }
                assertEquals("No logs selected", textUnderTag("tool-logs-label"))
                assertTrue(textUnderTag("tool-logs-warning-0")?.contains("Fueling differs") == true)
                assertEquals(false, isBandWriteEnabled(band), "a second correction from the same drive")
            }
        }
    }

    @Test
    fun `a change of only the stored log dates refreshes the Boost Control dot`() {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val fixture = car.fixture
            fixture.awaitTables()
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            fixture.settings.setFeedForward(true)
            car.edit { it.copy(logRange = LogDateRange("2026-12-03", "2026-12-03")) }
            assertIs<ImportResult.Imported>(fixture.logLibrary.import(car.car, 0, listOf(overshoot(car.root))).single())
            val nav = NavigationState()
            val history = fixture.koin.get<CarFlowHistory>()
            val measured = FlowStop(BOOST_CONTROL, "Linearization")
            runReplayUiTest(size = Size(1440f, 900f)) {
                showCarApp(FakeFileChooser(), nav, fixture = fixture)
                runOnUiThread { assertTrue(nav.openStep(BOOST_CONTROL)) }
                waitUntil("scan before changing dates", timeoutMillis = 30_000) {
                    history.scans.value[car.id]?.settled == true
                }
                val before = history.scans.value
                assertEquals(StepStatus.NONE, before.getValue(car.id).stops[measured])
                assertEquals("No logs selected", textUnderTag("tool-logs-label"))
                onNodeWithTag("tool-logs-change").performClick()
                onNodeWithTag("change-logs-all-dates").performClick()
                onNodeWithTag("change-logs-apply").performClick()
                waitUntil("page write after widening the dates", timeoutMillis = 30_000) {
                    isBandWriteEnabled("ldrpid-write-band")
                }
                val updated = checkNotNull(fixture.openCar)
                assertEquals(null, updated.logRange)
                assertEquals(null, before.currentFlow(updated), "the old scan cannot describe the new dates")
                waitUntil("a settled scan offers the measured write", timeoutMillis = 30_000) {
                    history.scans.value.currentFlow(updated)?.stops?.get(measured) == StepStatus.READY
                }
                assertEquals("Ready to write", markUnderTag("ldrpid-view-${BoostControlView.LINEARIZATION.ordinal}"))
            }
        }
    }

    private fun verify(
        step: CalibrationStepId,
        view: String?,
        band: String,
        slot: CalibrationMapSlot,
        mapName: String,
        mismatch: String,
        excludeFromPool: Boolean = false,
        log: (File) -> File,
    ) {
        for (equal in listOf(true, false)) {
            verifyRevision(step, view, band, slot, mapName, mismatch, excludeFromPool, equal, log)
        }
    }

    private fun verifyRevision(
        step: CalibrationStepId,
        view: String?,
        band: String,
        slot: CalibrationMapSlot,
        mapName: String,
        mismatch: String,
        excludeFromPool: Boolean,
        equal: Boolean,
        log: (File) -> File,
    ) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val fixture = car.fixture
            fixture.awaitTables()
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val tables = fixture.awaitTables()
            val definition = fixture.findMap(slot)?.first ?: tables.first { (def, map) ->
                def.tableName == mapName && map.zAxis.any { it.isNotEmpty() }
            }.first
            fixture.selectMap(slot, definition)
            val open = if (equal) bin else File(car.root, "different-map.bin").apply {
                writeBytes(bin.readBytes().also { bytes ->
                    val address = definition.zAxis.address
                    bytes[address] = (bytes[address].toInt() xor 1).toByte()
                })
            }
            fixture.store.importRevision(car.id, open, "Open revision", null, onTheCar = false)
            fixture.controller.openRevision(1)
            car.edit {
                if (excludeFromPool) it.copy(logRange = LogDateRange("2026-12-03", "2026-12-03")) else it
            }
            awaitFlow(fixture.calibration.state, "open revision's calibration") {
                !it.isReading && it.mapSource == fixture.store.revisionBin(car.id, 1)
            }
            assertIs<ImportResult.Imported>(fixture.logLibrary.import(car.car, 0, listOf(log(car.root))).single())

            val nav = NavigationState()
            val history = fixture.koin.get<CarFlowHistory>()
            runReplayUiTest(size = Size(1440f, 900f)) {
                showCarApp(FakeFileChooser(), nav, fixture = fixture)
                runOnUiThread { assertTrue(nav.openStep(step, view)) }
                if (step == BOOST_CONTROL) {
                    waitUntil("Boost Control opens", timeoutMillis = 30_000) { tagExists("ldrpid-views") }
                    onNodeWithTag("ldrpid-view-${BoostControlView.PID_GAINS.ordinal}").performClick()
                }
                val expected = if (equal) StepStatus.READY else StepStatus.NONE
                if (equal) {
                    waitUntil("on-car logs produce a page write", timeoutMillis = 30_000) { isBandWriteEnabled(band) }
                } else if (step == BOOST_CONTROL) {
                    waitUntil("PID tracking from the marked revision", timeoutMillis = 30_000) { tagExists("ldrpid-pid-chart") }
                    waitForIdle()
                    assertEquals("Rev. 0 · $mismatch", textUnderTag("ldrpid-pid-optimizer-block"))
                    onNodeWithTag("ldrpid-pid-metrics").assertDoesNotExist()
                } else {
                    waitUntil("mismatched maps leave the on-car log unchecked", timeoutMillis = 30_000) {
                        textUnderTag("tool-logs-warning-0")?.contains(mismatch) == true
                    }
                }
                assertEquals(equal, isBandWriteEnabled(band), "page write for $step")
                waitUntil("finished Guided steps scan", timeoutMillis = 30_000) {
                    history.scans.value[car.id]?.settled == true
                }
                val scan = history.scans.value.getValue(car.id)
                val stop = FlowStop(step, view)
                assertEquals(expected, scan.stops.getValue(stop), "status dot for $step / $view")
                val dot = when (step) {
                    BOOST_CONTROL -> "ldrpid-view-${BoostControlView.PID_GAINS.ordinal}"
                    TORQUE_TIMING -> "torque-timing-pill-knock"
                    else -> "step-${step.name}"
                }
                assertEquals(if (equal) "Ready to write" else null, markUnderTag(dot), "rendered dot for $stop")

                if (!equal && step == BOOST_CONTROL && !excludeFromPool) {
                    onNodeWithTag("tool-logs-change").performClick()
                    val onCar = onNodeWithTag("change-logs-rev-check-0")
                    onCar.performClick()
                    onCar.performClick()
                    onNodeWithTag("change-logs-apply").performClick()
                    waitUntil("optimizer after manually choosing the on-car log", timeoutMillis = 30_000) {
                        isBandWriteEnabled(band) && history.scans.value[car.id]?.stops?.get(stop) == StepStatus.READY
                    }
                    assertEquals(null, textUnderTag("ldrpid-pid-optimizer-block"))
                    assertEquals("Ready to write", markUnderTag(dot))
                }
            }
        }
    }

    /**
     * The logs sit in Rev. 0, on the car, whose map differs from the open Rev. 1's: they start unticked and offer
     * nothing. Ticked by hand, alone or with logs of Rev. 1, the page calculates from them, and so does the dot.
     */
    private fun verifyHandPick(
        step: CalibrationStepId,
        view: String,
        band: String,
        slot: CalibrationMapSlot,
        mapName: String,
        mismatch: String,
        onCar: (File) -> List<File>,
        open: (File) -> List<File>,
    ) {
        for (revisions in listOf(listOf(0), listOf(0, 1))) {
            val bin = File("example/me7/bin/8D0907551M-0002.bin")
            val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
            LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
                val fixture = car.fixture
                openRevisionWithAnotherMap(car, bin, slot, mapName)
                assertTrue(fixture.logLibrary.import(car.car, 0, onCar(car.root)).all { it is ImportResult.Imported })
                if (1 in revisions) {
                    assertTrue(fixture.logLibrary.import(car.car, 1, open(car.root)).all { it is ImportResult.Imported })
                }

                val nav = NavigationState()
                val history = fixture.koin.get<CarFlowHistory>()
                val stop = FlowStop(step, view)
                val dot = if (step == TORQUE_TIMING) "torque-timing-pill-knock" else "step-${step.name}"
                runReplayUiTest(size = Size(1440f, 900f)) {
                    showCarApp(FakeFileChooser(), nav, fixture = fixture)
                    runOnUiThread { assertTrue(nav.openStep(step, view)) }
                    waitUntil("mismatched maps leave the on-car log unchecked", timeoutMillis = 30_000) {
                        textUnderTag("tool-logs-warning-0")?.contains(mismatch) == true
                    }
                    waitUntil("finished Guided steps scan", timeoutMillis = 30_000) {
                        history.scans.value[car.id]?.settled == true
                    }
                    assertEquals(false, isBandWriteEnabled(band), "page write before the pick")
                    assertEquals(StepStatus.NONE, history.scans.value.getValue(car.id).stops[stop])
                    assertEquals(null, markUnderTag(dot))

                    onNodeWithTag("tool-logs-change").performClick()
                    revisions.forEach {
                        // A fueling change holds back the first drive after it, which is ticked in its own row.
                        val firstDrive = "change-logs-$it-still-adapting-check"
                        onNodeWithTag(if (tagExists(firstDrive)) firstDrive else "change-logs-rev-check-$it").performClick()
                    }
                    onNodeWithTag("change-logs-apply").performClick()
                    waitUntil("page write from Rev. $revisions ticked by hand", timeoutMillis = 30_000) {
                        isBandWriteEnabled(band)
                    }
                    val picked = if (revisions.size == 1) "1 log from Rev. 0" else "2 logs · 2 revisions"
                    assertEquals(picked, textUnderTag("tool-logs-label")?.take(picked.length))
                    waitUntil("the dot turns amber for Rev. $revisions ticked by hand", timeoutMillis = 30_000) {
                        history.scans.value[car.id]?.let { it.settled && it.stops[stop] == StepStatus.READY } == true &&
                            markUnderTag(dot) == "Ready to write"
                    }
                }
            }
        }
    }

    /** Opens Rev. 1, whose [mapName] differs from the on-car Rev. 0's in one bit. */
    private fun openRevisionWithAnotherMap(car: LogsCar, bin: File, slot: CalibrationMapSlot, mapName: String) {
        val fixture = car.fixture
        fixture.awaitTables()
        fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
        val tables = fixture.awaitTables()
        val definition = fixture.findMap(slot)?.first ?: tables.first { (def, map) ->
            def.tableName == mapName && map.zAxis.any { it.isNotEmpty() }
        }.first
        fixture.selectMap(slot, definition)
        val changed = File(car.root, "different-map.bin").apply {
            writeBytes(bin.readBytes().also { bytes ->
                val address = definition.zAxis.address
                bytes[address] = (bytes[address].toInt() xor 1).toByte()
            })
        }
        fixture.store.importRevision(car.id, changed, "Open revision", null, onTheCar = false)
        fixture.store.setOnTheCar(car.id, 0) // flashed: Rev. 0, also once Rev. 1 is given logs of its own
        fixture.controller.openRevision(1)
        car.edit { it }
        awaitFlow(fixture.calibration.state, "open revision's calibration") {
            !it.isReading && it.mapSource == fixture.store.revisionBin(car.id, 1)
        }
    }

    private fun knock(root: File, name: String, samples: Int) = File(root, name).apply {
        writeText(buildString {
            appendLine("TimeStamp,nmot,nmot_w,wdkba,rl_w,rlsol_w,pssol_w,pvdks_w,pus_w,ldtvm,ti_b1,fr_w,fra_w,b_lr,lamsbg_w,tmot,dwkrz_0,zwout")
            appendLine("s,rpm,rpm,%,%,%,mbar,mbar,mbar,%,ms,-,-,-,-,C,deg,deg")
            repeat(samples) { appendLine("${it * 0.05},4000,4000,100,150,155,2100,2080,1013,65,11.5,1,1,0,0.82,92,3,11") }
        })
    }

    private fun overshoot(root: File) = File(root, "overshoot.csv").apply {
        writeText(buildString {
            appendLine("; MxT Logger Export")
            appendLine("; Log started at: 2026-12-02 11:00:00")
            appendLine("TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,plsol_w,gangi,tans")
            for (i in 0..49) {
                val boost = if (i < 5) 2200 else 2700
                appendLine("${i / 10.0},${2500 + i * 55},95,70,$boost,1000,2500,3,20")
            }
        })
    }
}
