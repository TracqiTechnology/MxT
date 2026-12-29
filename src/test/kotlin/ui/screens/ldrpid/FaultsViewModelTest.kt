package ui.screens.ldrpid

import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import domain.math.map.Map3d
import domain.model.ldrpid.BaseBoostRatio
import domain.model.ldrpid.UnderboostFault
import domain.port.BinWriteOutcome
import domain.session.CarFlow
import domain.session.CarFlowService
import domain.session.FlowStop
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import support.TestCarFixture
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FaultsViewModelTest {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val med9Bin = File("binaries/med9/1K0907115S_STOCK.bin")
    private val med9Xdf = File("binaries/med9/1K0907115S.xdf")

    private fun writeSlowSpoolPull(dir: File): File = File(dir, "slow-spool.csv").apply {
        // WOT pull 2400..5000 rpm at 100 rpm / 0.10 s (1000 rpm/s).
        // Requested 2200 hPa, actual 1800 hPa until 4200 rpm (then 2150 hPa).
        // At stock NDLDRAPU 2600 rpm (t=0.20 s) -> short for 1.60 s (> 1.00 s spare limit for TDLDRA=1.50 s).
        // Clearing threshold = 3200 rpm -> shift = +600 rpm -> NDLDRAPU [3600, 3200].
        writeText(buildString {
            appendLine("TimeStamp,TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,plsol_w,gangi,tans")
            for (i in 0..26) {
                val t = i * 0.10
                val rpm = 2400 + i * 100
                val act = if (rpm < 4200) 1800 else 2150
                appendLine("$t,$t,$rpm,100,70,$act,1000,2200,3,20")
            }
        })
    }

    @Test
    fun `fromPersisted maps legacy view names to Linearization and preserves PID gains and Faults`() {
        assertEquals(BoostControlView.LINEARIZATION, BoostControlView.fromPersisted(null))
        assertEquals(BoostControlView.LINEARIZATION, BoostControlView.fromPersisted("MEASURED"))
        assertEquals(BoostControlView.LINEARIZATION, BoostControlView.fromPersisted("KFLDRL"))
        assertEquals(BoostControlView.LINEARIZATION, BoostControlView.fromPersisted("KFLDIMX"))
        assertEquals(BoostControlView.LINEARIZATION, BoostControlView.fromPersisted("TRACKING"))
        assertEquals(BoostControlView.PID_GAINS, BoostControlView.fromPersisted("PID_GAINS"))
        assertEquals(BoostControlView.FAULTS, BoostControlView.fromPersisted("FAULTS"))
    }

    @Test
    fun `Faults view follows definition maps - present on 551M, absent on MED9`() {
        TestCarFixture().use { me7 ->
            me7.openCar(bin = me7Bin, xdf = me7Xdf, family = EcuPlatform.ME7, openDraft = true)
            me7.awaitTables()
            me7.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val (scope, session) = MxTKoin.openCarScope(me7.koin, CarContext.forCar(assertNotNull(me7.openCar)))
            val vm = LdrpidViewModel(session)
            try {
                assertEquals(
                    listOf(BoostControlView.LINEARIZATION, BoostControlView.PID_GAINS, BoostControlView.FAULTS),
                    vm.uiState.value.views
                )
                assertTrue(vm.uiState.value.faultMaps.hasAny)
            } finally {
                vm.close()
                scope.close()
            }
        }

        TestCarFixture().use { med9 ->
            med9.openCar(bin = med9Bin, xdf = med9Xdf, family = EcuPlatform.MED9, openDraft = true)
            med9.awaitTables()
            med9.applyBundledProfile("/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json")
            val (scope, session) = MxTKoin.openCarScope(med9.koin, CarContext.forCar(assertNotNull(med9.openCar)))
            val vm = LdrpidViewModel(session)
            try {
                assertEquals(
                    listOf(BoostControlView.LINEARIZATION, BoostControlView.PID_GAINS),
                    vm.uiState.value.views
                )
                assertFalse(vm.uiState.value.faultMaps.hasAny)
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `typed edits name only changed maps, refuse unstorable values, and EDLDRP edit recomputes curve`() {
        TestCarFixture().use { fixture ->
            fixture.openCar(bin = me7Bin, xdf = me7Xdf, family = EcuPlatform.ME7, openDraft = true)
            fixture.awaitTables()
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val log = writeSlowSpoolPull(fixture.root)
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(assertNotNull(fixture.openCar)))
            val vm = LdrpidViewModel(session)
            try {
                // Before logs: unchanged -> WritePlan.Unchanged.
                assertIs<UnderboostFault.WritePlan.Unchanged>(vm.uiState.value.faultWritePlan)

                // Load slow-spool pull -> NDLDRAPU proposed [3600, 3200], ONLY NDLDRAPU in plan.
                vm.onToolLogsChanged("sig-1", listOf(log), "1 log", hasLogs = true)
                runBlocking {
                    withTimeout(30_000) {
                        vm.uiState.first { it.faultAnalysis != null && !it.showProgress }
                    }
                }
                val proposed = assertIs<UnderboostFault.WritePlan.Ready>(vm.uiState.value.faultWritePlan)
                assertEquals(listOf("NDLDRAPU"), proposed.names)
                assertEquals(listOf(3600.0, 3200.0), vm.uiState.value.currentNdldrapu!!.zAxis[0].toList())

                // Raising EDLDRP to 500 hPa (larger than 2200 - 1800 = 400 hPa deficit) recomputes curve to 0 s:
                // NDLDRAPU no longer needs to move, so ONLY EDLDRP is in the batch.
                vm.editEdldrp("500")
                val afterEdldrp = assertIs<UnderboostFault.WritePlan.Ready>(vm.uiState.value.faultWritePlan)
                assertEquals(listOf("EDLDRP"), afterEdldrp.names)
                assertEquals(0.0, vm.uiState.value.faultAnalysis!!.worstShortSeconds!!, 1e-6)

                // Reset EDLDRP restores NDLDRAPU proposal.
                vm.resetEdldrp()
                assertEquals(listOf("NDLDRAPU"), assertIs<UnderboostFault.WritePlan.Ready>(vm.uiState.value.faultWritePlan).names)

                // Typing an unstorable TDLDRA refuses without clamping.
                vm.editTdldra("99.0")
                assertIs<UnderboostFault.WritePlan.Refused>(vm.uiState.value.faultWritePlan)
                vm.requestFaultWrite()
                assertIs<BinWriteOutcome.Error>(vm.uiState.value.faultWriteOutcome)

                // Valid TDLDRA edit puts NDLDRAPU and TDLDRA in batch.
                vm.editTdldra("2.00")
                val both = assertIs<UnderboostFault.WritePlan.Ready>(vm.uiState.value.faultWritePlan)
                assertEquals(listOf("NDLDRAPU", "TDLDRA"), both.names)
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `Faults stop stays quiet in CarFlow even when logs would raise NDLDRAPU`() {
        TestCarFixture().use { fixture ->
            fixture.openCar(bin = me7Bin, xdf = me7Xdf, family = EcuPlatform.ME7, openDraft = true)
            fixture.awaitTables()
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val car = assertNotNull(fixture.openCar)
            val log = writeSlowSpoolPull(fixture.root)
            assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, 0, listOf(log)).single())
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
            val service = scope.get<CarFlowService>()
            try {
                service.start()
                val flow: CarFlow = runBlocking {
                    withTimeout(30_000) { service.state.first { it.settled } }
                }
                val faultsStop = FlowStop(BOOST_CONTROL, "Faults")
                assertEquals(StepStatus.NONE, flow.stops[faultsStop], "Faults must never light the rail")
            } finally {
                scope.close()
            }
        }
    }

    @Test
    fun `clearing logs drops stale fault analysis so EDLDRP edits cannot re-propose NDLDRAPU or TDLDRA`() {
        TestCarFixture().use { fixture ->
            fixture.openCar(bin = me7Bin, xdf = me7Xdf, family = EcuPlatform.ME7, openDraft = true)
            fixture.awaitTables()
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val log = writeSlowSpoolPull(fixture.root)
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(assertNotNull(fixture.openCar)))
            val vm = LdrpidViewModel(session)
            try {
                vm.onToolLogsChanged("sig-1", listOf(log), "1 log", hasLogs = true)
                runBlocking {
                    withTimeout(30_000) {
                        vm.uiState.first { it.faultAnalysis != null && !it.showProgress }
                    }
                }
                assertEquals(listOf("NDLDRAPU"), assertIs<UnderboostFault.WritePlan.Ready>(vm.uiState.value.faultWritePlan).names)

                // Logs leave the range (no logs selected).
                vm.onToolLogsChanged(null, emptyList(), null, hasLogs = false)
                assertNull(vm.uiState.value.faultAnalysis)
                assertIs<UnderboostFault.WritePlan.Unchanged>(vm.uiState.value.faultWritePlan)

                // Resetting or editing EDLDRP must not recompute faultAnalysis from the cleared logs.
                vm.resetEdldrp()
                assertNull(vm.uiState.value.faultAnalysis, "resetEdldrp must not restore stale faultAnalysis after logs clear")
                assertIs<UnderboostFault.WritePlan.Unchanged>(vm.uiState.value.faultWritePlan)

                vm.editEdldrp("150")
                assertNull(vm.uiState.value.faultAnalysis, "editEdldrp must not restore stale faultAnalysis after logs clear")
                val plan = assertIs<UnderboostFault.WritePlan.Ready>(vm.uiState.value.faultWritePlan)
                assertEquals(listOf("EDLDRP"), plan.names, "Only typed EDLDRP may be in the write batch without logs")
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `write-blocked calibration drops stale fault analysis so EDLDRP edits cannot re-propose NDLDRAPU or TDLDRA`() {
        TestCarFixture().use { fixture ->
            fixture.openCar(bin = me7Bin, xdf = me7Xdf, family = EcuPlatform.ME7, openDraft = true)
            fixture.awaitTables()
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val log = writeSlowSpoolPull(fixture.root)
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(assertNotNull(fixture.openCar)))
            val vm = LdrpidViewModel(session)
            try {
                vm.onToolLogsChanged("sig-1", listOf(log), "1 log", hasLogs = true)
                runBlocking {
                    withTimeout(30_000) {
                        vm.uiState.first { it.faultAnalysis != null && !it.showProgress }
                    }
                }
                assertEquals(listOf("NDLDRAPU"), assertIs<UnderboostFault.WritePlan.Ready>(vm.uiState.value.faultWritePlan).names)

                // Modify KFVPLGU away from 1.0 in the open draft so writeBlockReason becomes non-null.
                val (kfvDef, kfvMap) = assertNotNull(BaseBoostRatio.find(session.calibration.state.value.tables))
                val nonFlatOne = Map3d(kfvMap).apply {
                    for (r in zAxis.indices) for (c in zAxis[r].indices) zAxis[r][c] = 1.05
                }
                assertEquals(BinWriteOutcome.Success, session.binWriter.writeToDraft(kfvDef, nonFlatOne))
                runBlocking {
                    withTimeout(30_000) {
                        vm.uiState.first { it.writeBlockReason != null && it.faultAnalysis == null }
                    }
                }
                assertIs<UnderboostFault.WritePlan.Unchanged>(vm.uiState.value.faultWritePlan)

                // Resetting or editing EDLDRP while write-blocked must not resurrect stale faultAnalysis.
                vm.resetEdldrp()
                assertNull(vm.uiState.value.faultAnalysis, "resetEdldrp must not restore stale faultAnalysis when write-blocked")
                assertIs<UnderboostFault.WritePlan.Unchanged>(vm.uiState.value.faultWritePlan)

                vm.editEdldrp("150")
                assertNull(vm.uiState.value.faultAnalysis, "editEdldrp must not restore stale faultAnalysis when write-blocked")
                val plan = assertIs<UnderboostFault.WritePlan.Ready>(vm.uiState.value.faultWritePlan)
                assertEquals(listOf("EDLDRP"), plan.names, "Stale NDLDRAPU/TDLDRA must not enter the write batch when write-blocked")
            } finally {
                vm.close()
                scope.close()
            }
        }
    }
}
