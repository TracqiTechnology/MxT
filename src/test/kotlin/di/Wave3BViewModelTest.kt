package di

import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.dualinjection.PfiShareSource
import ui.screens.fueling.FuelingPendingWrite
import ui.screens.fueling.FuelingViewModel
import ui.screens.krkte.KrktePendingWrite
import ui.screens.krkte.KrkteViewModel
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure in-memory fake-backed tests for Wave 3B ViewModels ([KrkteViewModel], [FuelingViewModel],
 * [DualInjectionViewModel]) wired through isolated Koin car scopes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Wave3BViewModelTest {

    @Test
    fun `KrkteViewModel calculates KRKTE, persists primary fueling prefs, handles Motronic FGAT0 guard, and writes single & DS1 slots`(
        @TempDir tempDir: Path
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val binFile = tempDir.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(128)) }
        val krkteDef = fakeTableDef("KRKTE", "Primary fuel constant", "ms/%", rows = 1, cols = 1, zAddress = 0x100)
        val krkteMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0835)))

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(krkteDef to krkteMap),
                tableDefinitions = listOf(krkteDef),
                binFile = binFile,
                mapSource = binFile
            )
        ).apply { assignSlot(CalibrationMapSlot.KRKTE, krkteDef to krkteMap) }

        val draft = Draft(carId = "c1", number = 1, parent = 0, binFile = binFile, createdAt = java.time.Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val settings = FakeCarSettingsRepository(
            initialPrimaryFueling = PrimaryFuelingSettings(
                displacement = 2.6976,
                numCylinders = 6,
                fuelInjectorSize = 550.0,
                gasolineGramsPerCubicCentimeter = 0.755,
                stoichiometricAfr = 14.7
            )
        )

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = binWriter,
                    settings = settings
                )
            )
        )
        try {
            // 1. ME7 single write + pressure adjustment
            val me7Ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (me7Scope, _) = MxTKoin.openCarScope(koinApp.koin, me7Ctx, "krkte-me7")
            val me7Vm = me7Scope.get<KrkteViewModel> { parametersOf(me7Ctx) }

            assertTrue(me7Vm.uiState.value.inputsValid)
            assertTrue(me7Vm.uiState.value.canWrite)
            val baseKrkte = me7Vm.uiState.value.adjustedKrkte
            assertTrue(baseKrkte > 0.04 && baseKrkte < 0.09)

            // 4 bar operating vs 3 bar rated increases flow by sqrt(4/3) => lowers KRKTE
            me7Vm.setUsePressureAdjustment(true)
            me7Vm.updateRatedPressureBar("3.0")
            me7Vm.updateOperatingPressureBar("4.0")
            assertTrue(me7Vm.uiState.value.adjustedKrkte < baseKrkte)

            me7Vm.updateFuelInjectorSize("750")
            assertEquals(750.0, settings.primaryFuelingSettings.value.fuelInjectorSize, 1e-6)

            me7Vm.requestSingleWrite()
            assertIs<KrktePendingWrite.Single>(me7Vm.uiState.value.pendingWrite)
            assertIs<BinWriteOutcome.Success>(me7Vm.confirmWrite())
            assertEquals(listOf("KRKTE"), binWriter.writtenBatches.single().second.map { it.first.tableName })

            me7Vm.close()
            me7Scope.close()

            // 2. Motronic FGAT0 guard blocks direct KRKTE write
            val motCtx = CarContext.forPlatform(EcuPlatform.MOTRONIC)
            val (motScope, _) = MxTKoin.openCarScope(koinApp.koin, motCtx, "krkte-motronic")
            val motVm = motScope.get<KrkteViewModel> { parametersOf(motCtx) }
            assertTrue(motVm.uiState.value.usesFgat0)
            assertFalse(motVm.uiState.value.canWrite)

            motVm.close()
            motScope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `FuelingViewModel calculates scaling, writes resampled TVUB and TEMIN with TEMINVA, and runs async FKKVS analysis`(
        @TempDir tempDir: Path
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val binFile = tempDir.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(256)) }

        val tvubDef = fakeTableDef("TVUB", "Dead time", "ms", rows = 1, cols = 5, xAddress = 0x100, zAddress = 0x110)
        val tvubMap = Map3d(
            arrayOf(8.0, 10.0, 12.0, 14.0, 16.0),
            arrayOf(0.0),
            arrayOf(arrayOf(2.1, 1.4, 1.0, 0.75, 0.6))
        )
        val teminDef = fakeTableDef("TEMIN", "Min injection time", "ms", rows = 1, cols = 1, zAddress = 0x200)
        val teminMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.85)))
        val teminVaDef = fakeTableDef("TEMINVA", "Min injection time VA", "ms", rows = 1, cols = 1, zAddress = 0x204)
        val teminVaMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.85)))
        val krkteDef = fakeTableDef("KRKTE", "KRKTE", "ms/%", rows = 1, cols = 1, zAddress = 0x210)
        val krkteMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0835)))
        val fkkvsDef = fakeTableDef("FKKVS", "Fuel linearization", "-", rows = 2, cols = 2, xAddress = 0x300, yAddress = 0x310, zAddress = 0x320)
        val fkkvsBase = Map3d(
            arrayOf(1.0, 5.0),
            arrayOf(1000.0, 4000.0),
            arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0))
        )
        val fkkvsProposed = Map3d(
            arrayOf(1.0, 5.0),
            arrayOf(1000.0, 4000.0),
            arrayOf(arrayOf(1.03, 1.0), arrayOf(1.0, 0.97))
        )

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(
                    tvubDef to tvubMap,
                    teminDef to teminMap,
                    teminVaDef to teminVaMap,
                    krkteDef to krkteMap,
                    fkkvsDef to fkkvsBase
                ),
                tableDefinitions = listOf(tvubDef, teminDef, teminVaDef, krkteDef, fkkvsDef),
                binFile = binFile,
                mapSource = binFile
            )
        ).apply { assignSlot(CalibrationMapSlot.KRKTE, krkteDef to krkteMap) }

        val draft = Draft(carId = "c1", number = 1, parent = 0, binFile = binFile, createdAt = java.time.Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val logs = FakeLogSessionRepository().apply {
            nextFkkvsResult = FkkvsAnalysisResult(
                tiAxisMs = doubleArrayOf(1.0, 5.0),
                rpmAxis = doubleArrayOf(1000.0, 4000.0),
                baseFkkvs = fkkvsBase,
                proposedFkkvs = fkkvsProposed,
                avgTrimPctGrid = arrayOf(doubleArrayOf(3.0, 0.0), doubleArrayOf(0.0, -3.0)),
                sampleCounts = arrayOf(intArrayOf(12, 0), intArrayOf(0, 9)),
                totalSamples = 21,
                usedSamples = 21,
                modifiedCells = 2,
                warnings = listOf("2 cells adjusted")
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = binWriter,
                    logsFactory = { logs }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "fueling-me7")
            val vm = scope.get<FuelingViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.hasFkkvsTab)
            assertEquals("0.850", vm.uiState.value.targetTeminText)

            // Injector scaling + TVUB resample & write
            vm.updateOldFlowRate("349")
            vm.updateNewFlowRate("750")
            vm.updateNewDeadTime("0.92")
            vm.calculateScaling()

            assertNull(vm.uiState.value.errorMessage)
            assertNotNull(vm.uiState.value.scalingResult)
            assertNotNull(vm.uiState.value.resampledTvub)
            assertNotNull(vm.uiState.value.teminRecommendation)

            vm.requestTvubWrite()
            assertIs<FuelingPendingWrite.Tvub>(vm.uiState.value.pendingWrite)
            assertIs<BinWriteOutcome.Success>(vm.confirmWrite())
            assertEquals("TVUB", binWriter.writtenSingles.last().first.tableName)

            // TEMIN + TEMINVA batch write
            vm.applySuggestedTemin()
            vm.requestTeminWrite()
            assertIs<FuelingPendingWrite.Temin>(vm.uiState.value.pendingWrite)
            assertIs<BinWriteOutcome.Success>(vm.confirmWrite())
            assertEquals(listOf("TEMIN", "TEMINVA"), binWriter.writtenBatches.last().second.map { it.first.tableName })

            // Async FKKVS analysis + Z-only write
            vm.refreshFkkvsAnalysis(listOf(File("cl.csv")))
            advanceUntilIdle()
            assertEquals(2, vm.uiState.value.fkkvsAnalysis?.modifiedCells)

            vm.requestFkkvsWrite()
            assertIs<FuelingPendingWrite.Fkkvs>(vm.uiState.value.pendingWrite)
            assertIs<BinWriteOutcome.Success>(vm.confirmWrite())
            assertEquals("FKKVS", binWriter.writtenSingles.last().first.tableName)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `DualInjectionViewModel scales PFI and GDI, refines split curve from logs, and cancels in-flight load on CarScope close`(
        @TempDir tempDir: Path
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val binFile = tempDir.resolve("med17.bin").toFile().apply { writeBytes(ByteArray(256)) }

        val pfiDef = fakeTableDef("KRKATE_PFI", "PFI constant", "ms/%", rows = 1, cols = 1, zAddress = 0x100)
        val pfiMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.1120)))
        val gdiDef = fakeTableDef("KRKATE_GDI", "GDI constant", "ms/%", rows = 1, cols = 1, zAddress = 0x110)
        val gdiMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0290)))
        val splitDef = fakeTableDef(
            "PFI share normal op HOM warm",
            "InjSys_facPrtnPfiGdiHomNrmWrm_GM",
            "%",
            rows = 2,
            cols = 2,
            xAddress = 0x200,
            yAddress = 0x210,
            zAddress = 0x220
        )
        val splitMap = Map3d(
            arrayOf(80.0, 160.0),
            arrayOf(3000.0, 6000.0),
            arrayOf(arrayOf(25.0, 40.0), arrayOf(20.0, 35.0))
        )

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(pfiDef to pfiMap, gdiDef to gdiMap, splitDef to splitMap),
                tableDefinitions = listOf(pfiDef, gdiDef, splitDef),
                binFile = binFile,
                mapSource = binFile
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KRKTE_PFI, pfiDef to pfiMap)
            assignSlot(CalibrationMapSlot.KRKTE_GDI, gdiDef to gdiMap)
        }

        val draft = Draft(carId = "c2", number = 1, parent = 0, binFile = binFile, createdAt = java.time.Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val settings = FakeCarSettingsRepository(initialDualInjection = DualInjectionSettings())
        val logs = FakeLogSessionRepository().apply {
            nextPfiSplitLogData = mapOf(
                Med17LogFileContract.Header.RPM_COLUMN_HEADER to listOf(3000.0, 4000.0, 5000.0, 6000.0),
                Med17LogFileContract.Header.ENGINE_LOAD_HEADER to listOf(100.0, 140.0, 160.0, 180.0),
                Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.25, 0.35, 0.40, 0.30),
                Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(3.2, 4.5, 5.4, 5.8)
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = binWriter,
                    settings = settings,
                    logsFactory = { logs }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "dualinj-med17")
            val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }

            // 1. PFI reactive E0/E100 calculation + direct atomic write from WriteBand
            vm.updatePortFlowRate("980")
            assertNotNull(vm.uiState.value.port.result)
            assertTrue(vm.uiState.value.canWritePortKrkte)
            assertIs<BinWriteOutcome.Success>(vm.writePortInjector())
            assertEquals(1, binWriter.writtenBatches.size)

            // 2. GDI reactive E0/E100 calculation + direct atomic write
            vm.updateDirectFlowRate("1300")
            assertNotNull(vm.uiState.value.direct.result)
            assertTrue(vm.uiState.value.canWriteDirectKrkte)
            assertIs<BinWriteOutcome.Success>(vm.writeDirectInjector())
            assertEquals(2, binWriter.writtenBatches.size)

            // 3. PFI Share: load log + auto-tune + Z-only atomic write
            vm.loadPfiLog(File("ds1_pull.csv"))
            advanceUntilIdle()
            assertEquals(PfiShareSource.LOGGED_SURFACE, vm.uiState.value.split.pfiShareSource)
            assertTrue(vm.uiState.value.split.hasLogDiTime)

            vm.updateSplitPortKrkte("0.112")
            vm.updateSplitDiKrkte("0.029")
            vm.setPressureAlreadyCompensated(true)
            assertTrue(settings.dualInjectionSettings.value.krkateAlreadyPressureCompensated)

            vm.calculateAtRpm()
            assertTrue(vm.uiState.value.split.logStatus!!.contains("on-time:"))

            vm.calculateReversePfi()
            assertNotNull(vm.uiState.value.split.reverseResult)
            assertNotNull(vm.uiState.value.split.suggestedTableMap)
            assertIs<BinWriteOutcome.Success>(vm.writePfiShare())
            assertEquals(3, binWriter.writtenBatches.size)

            // 4. #288 live BIN guard refuses write if BIN changes underneath
            val otherBin = tempDir.resolve("other.bin").toFile().apply { writeBytes(ByteArray(256)) }
            cal.updateState { it.copy(binFile = otherBin, mapSource = otherBin) }
            assertIs<BinWriteOutcome.Error>(vm.writePortInjector())
            assertEquals(3, binWriter.writtenBatches.size, "stale BIN write must not reach BinWriteGateway")

            // 5. In-flight PFI log load cancelled cleanly when CarScope closes
            val gate = CompletableDeferred<Unit>()
            logs.suspendGate = gate
            vm.loadPfiLogs(listOf(File("slow1.csv"), File("slow2.csv")))
            testScheduler.runCurrent()
            assertTrue(vm.uiState.value.split.showProgress)

            scope.close()
            gate.complete(Unit)
            advanceUntilIdle()
            assertNull(vm.uiState.value.split.pfi2dResult)
            assertEquals(1, vm.uiState.value.split.loggedFileCount, "cancelled 2-file load must not overwrite prior 1-file result")
            assertEquals(false, vm.uiState.value.split.showProgress)
            vm.close()
        } finally {
            koinApp.close()
        }
    }
}
