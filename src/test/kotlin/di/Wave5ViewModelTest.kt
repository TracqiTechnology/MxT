package di

import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logger.UdsLoggingMethod
import data.logger.uds.CanAdapterType
import data.logger.uds.PcanChannel
import data.logger.uds.PcanChannelInfo
import data.logger.uds.PcanChannelState
import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.UdsProbeResult
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.parser.a2l.EcuEntry
import data.parser.ecu.EcuFile
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import data.project.Revision
import domain.model.logplotter.CanonicalSignal
import domain.model.logplotter.ChannelTargetAxis
import domain.model.logplotter.DynoCorrectionStandard
import domain.model.logplotter.LogChannel
import domain.model.logplotter.LogTable
import domain.model.logplotter.PlotterPreset
import domain.model.logplotter.PlotterUnits
import domain.model.logplotter.VehicleDynoProfile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import domain.port.RecordingCoordinator
import ui.screens.logger.LoggerViewModel
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plotter.PlotMode
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Pure in-memory Koin ViewModel tests for Wave 5:
 * - [LogPlotterViewModel] (log discovery, WOT pull segmentation, dyno/SAE/units, channel pickers, Aggregate Sets)
 * - [LoggerViewModel] (ME7/MED17 mode filtering, PCAN auto-detect, ECU/CFG parsing, probing, live streaming, lifecycle)
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Wave5ViewModelTest {

    // ── Synthetic Fixtures ──────────────────────────────────────────────────────────────────

    private fun testRevision(number: Int, name: String, onTheCar: Boolean): Revision = Revision(
        number = number,
        name = name,
        binFileName = "R$number.bin",
        sourceFileName = "R$number.bin",
        onTheCar = onTheCar,
        createdAt = "2026-01-01T00:00:00Z"
    )

    private fun testCar(
        id: String = "car-s4",
        family: EcuPlatform = EcuPlatform.ME7,
        revisions: List<Revision> = listOf(
            testRevision(0, "Stock", onTheCar = false),
            testRevision(1, "Stage 2", onTheCar = true)
        ),
        activeRevision: Int? = 1
    ): Car = Car(
        id = id,
        customerId = "cust-1",
        name = "2000 Audi S4",
        family = family,
        definitions = CarDefinitions(),
        revisions = revisions,
        createdAt = "2026-01-01T00:00:00Z",
        activeRevision = activeRevision
    )

    private fun storedLog(
        revision: Int,
        file: File,
        rows: Int = 45
    ): StoredLog = StoredLog(
        carId = "car-s4",
        revision = revision,
        file = file,
        origin = LogOrigin.IMPORTED,
        originalName = file.name,
        addedAt = "2026-01-01T00:00:00Z",
        sha256 = "sha-${file.name}-$revision",
        facts = LogFacts(kind = LogKind.ME7LOGGER_CSV, rows = rows)
    )

    /**
     * Generates a synthetic 3rd-gear WOT pull [LogTable] accelerating from 2500 to 6500 RPM.
     * Shorter [durationSeconds] represents a faster / higher-horsepower tune.
     */
    private fun syntheticWotLogTable(
        id: String,
        label: String,
        revision: Int?,
        durationSeconds: Double,
        peakBoostMbar: Double = 2400.0
    ): LogTable {
        val n = 45
        val dt = durationSeconds / (n - 1)
        val times = DoubleArray(n) { it * dt }
        val rpm = DoubleArray(n) { i -> 2500.0 + (4000.0 * i / (n - 1)) }
        val throttle = DoubleArray(n) { 99.5 }
        val gear = DoubleArray(n) { 3.0 }
        val boostAct = DoubleArray(n) { i -> 1200.0 + (peakBoostMbar - 1200.0) * (i.toDouble() / (n - 1)) }
        val boostReq = DoubleArray(n) { peakBoostMbar }
        val baro = DoubleArray(n) { 1013.25 }
        val iat = DoubleArray(n) { 25.0 }
        val load = DoubleArray(n) { 210.0 }
        val timing = DoubleArray(n) { 14.0 }
        val lambdaAct = DoubleArray(n) { 11.8 / 14.7 }
        val wgdc = DoubleArray(n) { 72.0 }
        val kr = DoubleArray(n) { 0.0 }

        val channels = listOf(
            LogChannel("nmot", "nmot", "rpm", "EngineSpeed", values = rpm),
            LogChannel("wdkba", "wdkba", "%", "ThrottlePlateAngle", values = throttle),
            LogChannel("gangi", "gangi", "", "SelectedGear", values = gear),
            LogChannel("pvdks_w", "pvdks_w", "mbar", "BoostActual", values = boostAct),
            LogChannel("plsol_w", "plsol_w", "mbar", "BoostRequested", values = boostReq),
            LogChannel("pus_w", "pus_w", "mbar", "BaroPressure", values = baro),
            LogChannel("tans", "tans", "°C", "IntakeAirTemp", values = iat),
            LogChannel("rl_w", "rl_w", "%", "EngineLoad", values = load),
            LogChannel("zwout", "zwout", "°KW", "IgnitionTiming", values = timing),
            LogChannel("lamsoni_w", "lamsoni_w", "λ", "LambdaActual", values = lambdaAct),
            LogChannel("ldtvm", "ldtvm", "%", "WastegateDuty", values = wgdc),
            LogChannel("dwkrz_1", "dwkrz_1", "°KW", "KnockRetardCyl1", values = kr)
        )

        return LogTable(
            id = id,
            label = label,
            revision = revision,
            sourceFile = File("/fake/$id.csv"),
            kind = LogKind.ME7LOGGER_CSV,
            timeSec = times,
            channels = channels,
            canonicalMap = mapOf(
                CanonicalSignal.RPM to "nmot",
                CanonicalSignal.THROTTLE_PCT to "wdkba",
                CanonicalSignal.GEAR to "gangi",
                CanonicalSignal.ACT_MAP_MBAR to "pvdks_w",
                CanonicalSignal.REQ_MAP_MBAR to "plsol_w",
                CanonicalSignal.BARO_MBAR to "pus_w",
                CanonicalSignal.IAT_C to "tans",
                CanonicalSignal.ACT_LOAD_PCT to "rl_w",
                CanonicalSignal.TIMING_DEG to "zwout",
                CanonicalSignal.ACT_LAMBDA to "lamsoni_w",
                CanonicalSignal.WGDC_PCT to "ldtvm"
            ),
            knockChannelIds = listOf("dwkrz_1")
        )
    }

    // ── LogPlotterViewModel Tests ───────────────────────────────────────────────────────────

    @Test
    fun `LogPlotterViewModel loads car logs, segments WOT pulls, applies dyno settings, and customizes panes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val plotterRepo = FakeLogPlotterRepository()
        val car = testCar()
        val logFile0 = File("/fake/r0_pull.csv")
        val logFile1 = File("/fake/r1_pull.csv")
        val log0 = storedLog(revision = 0, file = logFile0)
        val log1 = storedLog(revision = 1, file = logFile1)

        plotterRepo.cars += car
        plotterRepo.carLogs[car.id] = mutableMapOf(
            0 to listOf(log0),
            1 to listOf(log1)
        )
        plotterRepo.tablesByPath[logFile0.absolutePath] =
            syntheticWotLogTable(log0.id, "Rev. 0 · r0_pull.csv", 0, durationSeconds = 5.4, peakBoostMbar = 2100.0)
        plotterRepo.tablesByPath[logFile1.absolutePath] =
            syntheticWotLogTable(log1.id, "Rev. 1 · r1_pull.csv", 1, durationSeconds = 4.2, peakBoostMbar = 2500.0)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher), plotter = plotterRepo))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "plotter-test")
            val vm = scope.get<LogPlotterViewModel> { parametersOf(ctx) }
            try {
                vm.bindCar(car, initialLogId = null)
                advanceUntilIdle()

                val loaded = vm.uiState.value
                assertFalse(loaded.isLoadingLogs)
                assertEquals(2, loaded.loadedTables.size, "Both R1 and R0 default logs should be loaded")
                assertEquals(2, loaded.filteredPulls.size, "One WOT pull detected per synthetic log")
                assertEquals(1, loaded.activePulls.size, "Best pull auto-selected")
                assertEquals(log1.id, loaded.activePulls.single().logId, "Higher-revision pull preferred as default")
                assertTrue(loaded.paneConfigs.isNotEmpty(), "Default Dyno preset panes populated")
                assertTrue(loaded.parameterCatalog.isNotEmpty(), "Channel catalog built from loaded logs")

                // Virtual dyno crank + SAE toggle updates readout pill and increases peak power estimate
                val wheelPeak = loaded.activePulls.single().dyno.peakWhp
                vm.updateDynoProfile(
                    VehicleDynoProfile.defaultFor(EcuPlatform.ME7).copy(
                        showCrankEstimate = true,
                        drivetrainLossPct = 20.0,
                        correctionStandard = DynoCorrectionStandard.SAE_J1349
                    )
                )
                vm.updateUnits(PlotterUnits.METRIC)
                advanceUntilIdle()

                val dynoUpdated = vm.uiState.value
                assertEquals("Crank · SAE · Metric", dynoUpdated.readoutPillText)
                assertTrue(
                    dynoUpdated.activePulls.single().dyno.peakCrankHp > wheelPeak,
                    "Crank HP with 20% drivetrain loss must exceed wheel HP"
                )

                // Preset switching vs custom pane channel toggle + Auto search toggle
                vm.selectViewPreset(PlotterPreset.BOOST_SPOOL)
                advanceUntilIdle()
                assertEquals(PlotterPreset.BOOST_SPOOL, vm.uiState.value.activeViewPreset)
                assertFalse(vm.uiState.value.userCustomizedPanes)

                val timingDesc = vm.uiState.value.parameterCatalog.firstOrNull {
                    it.id.contains("zwout", ignoreCase = true) || it.name.contains("Timing", ignoreCase = true)
                }
                assertNotNull(timingDesc)
                vm.handleSearchToggle(timingDesc, ChannelTargetAxis.Auto)
                assertTrue(vm.uiState.value.userCustomizedPanes)
                assertTrue(
                    vm.uiState.value.paneConfigs.any { timingDesc.id in it.leftChannelIds || timingDesc.id in it.rightChannelIds }
                )

                vm.resetCustomPanes()
                assertFalse(vm.uiState.value.userCustomizedPanes)

                // External CSV add & remove
                val extFile = File("/fake/ext_pull.csv")
                plotterRepo.tablesByPath[extFile.absolutePath] =
                    syntheticWotLogTable("ext", "ext_pull.csv", null, durationSeconds = 4.6)
                vm.addExternalCsvFiles(listOf(extFile))
                advanceUntilIdle()
                assertEquals(3, vm.uiState.value.loadedTables.size)

                val extId = vm.uiState.value.externalLogs.single().id
                vm.removeExternalLog(extId)
                advanceUntilIdle()
                assertEquals(2, vm.uiState.value.loadedTables.size)
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `LogPlotterViewModel Aggregate Sets compares R0 vs R1 cohorts and computes positive power delta`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val plotterRepo = FakeLogPlotterRepository()
        val car = testCar()
        val r0File = File("/fake/r0_cohort.csv")
        val r1File = File("/fake/r1_cohort.csv")

        plotterRepo.cars += car
        plotterRepo.carLogs[car.id] = mutableMapOf(
            0 to listOf(storedLog(0, r0File)),
            1 to listOf(storedLog(1, r1File))
        )
        plotterRepo.tablesByPath[r0File.absolutePath] =
            syntheticWotLogTable("c-r0", "Rev. 0", 0, durationSeconds = 5.6, peakBoostMbar = 2000.0)
        plotterRepo.tablesByPath[r1File.absolutePath] =
            syntheticWotLogTable("c-r1", "Rev. 1", 1, durationSeconds = 4.0, peakBoostMbar = 2600.0)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher), plotter = plotterRepo))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "plotter-sets-test")
            val vm = scope.get<LogPlotterViewModel> { parametersOf(ctx) }
            try {
                vm.bindCar(car, initialLogId = null)
                advanceUntilIdle()

                vm.selectPlotMode(PlotMode.AGGREGATE_SETS)
                advanceUntilIdle()

                val st = vm.uiState.value
                assertFalse(st.isLoadingCohorts)
                assertEquals(2, st.nonEmptyCohortResults.size, "Both Set A (R0) and Set B (R1) should have aggregated pulls")
                assertEquals(1, st.cohortDeltas.size, "Delta summary comparing R1 against baseline R0")
                val deltaWhp = st.cohortDeltas.single().peakWhpMeanDelta
                assertNotNull(deltaWhp)
                assertTrue(deltaWhp > 20.0, "Faster R1 pull must show positive WHP delta over slower R0 (got $deltaWhp)")
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koinApp.close()
        }
    }

    // ── LoggerViewModel Tests ───────────────────────────────────────────────────────────────

    @Test
    fun `LoggerViewModel filters modes per platform, auto-detects PCAN channel, probes ECU, and parses ECU and CFG`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ecu = File("fake", "me7.ecu").absoluteFile
        val cfg = File("fake", "me7.cfg").absoluteFile
        val gateway = FakeLoggerGateway(pcanAvailable = true).apply {
            ports = listOf("/dev/ttyUSB0 - FTDI", "/dev/ttyACM0 - SLCAN")
            pcanEnv = PcanEnvironmentStatus(
                driverLoaded = true,
                libraryName = "libPCBUSB.dylib",
                channels = listOf(
                    PcanChannelInfo(PcanChannel.USB1, PcanChannelState.OCCUPIED),
                    PcanChannelInfo(PcanChannel.USB2, PcanChannelState.AVAILABLE)
                ),
                hintMessage = "PEAK PCAN driver ready (1 adapter available)"
            )
            ecuFiles[ecu.path] = EcuFile(
                version = "1.20",
                connectMethod = "SLOW-0x01",
                communicateMode = "HM0",
                logSpeed = 56000,
                hwNumber = "0261207143",
                swNumber = "1037360857",
                partNumber = "8D0907551M",
                swVersion = "0002",
                engineId = "2.7l V6/5VT",
                entries = linkedMapOf(
                    "nmot" to EcuEntry("nmot", "EngineSpeed", 0x380000, 1, 0, "rpm", 0, 0, 40.0, 0.0, "RPM"),
                    "rl_w" to EcuEntry("rl_w", "EngineLoad", 0x380002, 2, 0, "%", 0, 0, 0.0234375, 0.0, "Load"),
                    "pvdks_w" to EcuEntry("pvdks_w", "BoostActual", 0x380004, 2, 0, "mbar", 0, 0, 0.0390625, 0.0, "Boost"),
                    "ldtvm" to EcuEntry("ldtvm", "WGDC", 0x380006, 1, 0, "%", 0, 0, 0.390625, 0.0, "Duty")
                )
            )
            cfgVariables[cfg.path] = setOf("nmot", "pvdks_w")
            nextProbeResult = UdsProbeResult(
                success = true,
                summary = "MED17.1.1 responding on 0x7E0/0x7E8",
                vin = "WAUF2AFC5GN012345"
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher), loggerGateway = gateway))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "logger-med17-test")
            val vm = scope.get<LoggerViewModel> { parametersOf(ctx) }
            try {
                vm.bindContext(EcuPlatform.MED17, injectedLogger = null)
                advanceUntilIdle()

                val med17 = vm.uiState.value
                assertEquals(listOf(LoggerMode.NATIVE_UDS), med17.availableModes)
                assertEquals(LoggerMode.NATIVE_UDS, med17.loggerMode)
                assertEquals(CanAdapterType.PCAN, med17.canAdapterType, "Auto-prefers PCAN when available")
                assertEquals(PcanChannel.USB2.id, med17.pcanChannel, "Auto-selects first connectable PCAN channel")
                assertEquals(2, med17.serialPorts.size)
                assertTrue(gateway.inspectPcanCalls >= 1)

                // Probe ECU & verify adapter change clears stale probe result
                vm.probeEcu()
                advanceUntilIdle()
                assertFalse(vm.uiState.value.isProbing)
                assertEquals("WAUF2AFC5GN012345", vm.uiState.value.probeResult?.vin)

                vm.selectCanAdapterType(CanAdapterType.SLCAN)
                assertNull(vm.uiState.value.probeResult, "Switching adapter clears stale probe result")

                // Switch platform to ME7 and test ECU/CFG parsing and saveAsCfg
                vm.bindContext(EcuPlatform.ME7, injectedLogger = null)
                advanceUntilIdle()
                assertEquals(LoggerMode.ME7LOGGER_EXE, vm.uiState.value.loggerMode)

                vm.setEcuFile(ecu.path)
                advanceUntilIdle()
                assertEquals(4, vm.uiState.value.parsedEcuFile?.entries?.size)

                vm.setCfgFile(cfg.path)
                advanceUntilIdle()
                assertEquals(setOf("nmot", "pvdks_w"), vm.uiState.value.selectedVariableNames)

                vm.setSelectedVariableNames(setOf("nmot", "pvdks_w", "ldtvm"))
                assertEquals(setOf("nmot", "pvdks_w", "ldtvm"), vm.uiState.value.selectedVariableNames)

                val cfgOut = File("fake", "out_custom.cfg").absoluteFile
                vm.saveAsCfg(cfgOut, listOf("nmot", "ldtvm"))
                advanceUntilIdle()
                assertEquals(1, gateway.writtenCfgs.size)
                assertEquals("me7.ecu", gateway.writtenCfgs.single().second)
                assertEquals(listOf("nmot", "ldtvm"), gateway.writtenCfgs.single().third.map { it.first })
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `LoggerViewModel streams live samples capped at 500 while preserving full pullSamples, supports offline log open, and respects car ownership on close`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val carNoOnCar = testCar(
            id = "car-live",
            revisions = listOf(testRevision(0, "Stock", onTheCar = false))
        )
        val carReady = carNoOnCar.copy(
            revisions = listOf(testRevision(0, "Stock", onTheCar = true))
        )
        val offlineVars = listOf(LogVariable("nmot", "EngineSpeed", "rpm", 0))
        val offlineSession = LogSession(
            variables = offlineVars,
            samples = mutableListOf(
                LogSample(0.0, doubleArrayOf(900.0)),
                LogSample(0.5, doubleArrayOf(3200.0))
            )
        )
        val offline = File("fake", "offline.csv").absoluteFile
        val gateway = FakeLoggerGateway(initialCar = carNoOnCar).apply {
            parsedLogs[offline.path] = offlineSession
            // The page's Start follows whatever the gateway answers for the open car.
            canStartResolver = { car -> car?.revisions?.any { it.onTheCar } == true }
        }
        val injected = FakeLoggerManager()
        val liveVars = listOf(
            LogVariable("TimeStamp", "TIME", "s", 0),
            LogVariable("nmot", "EngineSpeed", "rpm", 1)
        )

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher), loggerGateway = gateway))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "logger-stream-test")
            val vm = scope.get<LoggerViewModel> { parametersOf(ctx) }
            try {
                vm.bindContext(EcuPlatform.ME7, injectedLogger = injected)
                advanceUntilIdle()

                // canStartLogging tracks openCar reactively
                assertFalse(vm.uiState.value.canStartLogging, "Car with revisions but none on-the-car cannot start")
                gateway.setOpenCar(carReady)
                assertTrue(vm.uiState.value.canStartLogging, "Setting on-the-car revision enables Start Logging")

                // Offline log file opens into Live Data tab
                vm.loadLogFile(offline)
                advanceUntilIdle()
                assertEquals(2, vm.uiState.value.selectedTab, "Opening a log switches to Live Data tab")
                assertEquals(offlineVars, vm.uiState.value.variables)
                assertEquals(3200.0, vm.uiState.value.latestSample?.values?.get(0))

                // Connect & start live recording: clears openedLogVariables, caps recentSamples at 500, keeps 520 pullSamples
                vm.selectUdsLoggingMethod(UdsLoggingMethod.STANDARD_DID)
                vm.connect()
                advanceUntilIdle()
                assertEquals(LoggerStatus.CONNECTED, vm.uiState.value.loggerStatus)
                assertEquals(1, injected.connectConfigs.size)

                injected.beginSession(liveVars)
                vm.startLogging()
                advanceUntilIdle()
                assertEquals(LoggerStatus.LOGGING, vm.uiState.value.loggerStatus)
                assertNull(vm.uiState.value.openedLogVariables, "Live recording clears offline log variables")

                repeat(520) { i ->
                    injected.emitSample(LogSample(i * 0.05, doubleArrayOf(i * 0.05, 1000.0 + i * 10.0)))
                }
                advanceUntilIdle()

                assertEquals(500, vm.uiState.value.recentSamples.size, "Chart buffer stays capped at 500")
                assertEquals(520, vm.uiState.value.pullSamples.size, "Pull samples keep the full recording")
                assertEquals(1000.0 + 519 * 10.0, vm.uiState.value.latestSample?.values?.get(1))

                // Stop & export CSV
                vm.stopLogging()
                advanceUntilIdle()
                assertEquals(LoggerStatus.CONNECTED, vm.uiState.value.loggerStatus)
                val outCsv = File("/fake/export.csv")
                vm.exportCsv(outCsv)
                advanceUntilIdle()
                assertEquals(1, gateway.exportedCsvs.size)
                assertEquals(outCsv, gateway.exportedCsvs.single().second)

                // Closing VM must NOT stop an injected logger
                val stopsBeforeClose = injected.stopCount
                vm.close()
                advanceUntilIdle()
                assertEquals(stopsBeforeClose, injected.stopCount, "Closing VM must not stop an injected logger")
            } finally {
                scope.close()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `LoggerViewModel stops standalone owned logger on close but preserves car-owned RecordingCoordinator logger`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = FakeLoggerGateway(initialCar = null)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher), loggerGateway = gateway))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "logger-ownership-test")
            val coordinator = koinApp.koin.get<RecordingCoordinator>()
            try {
                // 1. Standalone (no car, no injected): close() MUST stop the created logger
                val standaloneVm = scope.get<LoggerViewModel> { parametersOf(ctx) }
                standaloneVm.bindContext(EcuPlatform.ME7, injectedLogger = null)
                advanceUntilIdle()
                val standaloneMgr = gateway.createdLoggers.last().third
                standaloneVm.close()
                advanceUntilIdle()
                assertEquals(1, standaloneMgr.stopCount, "Standalone owned logger must be stopped on ViewModel close")

                // 2. Car-owned (RecordingCoordinator): close() MUST NOT stop the logger so background recording continues
                val car = testCar(id = "car-persistent")
                gateway.setOpenCar(car)
                val carVm1 = scope.get<LoggerViewModel> { parametersOf(ctx) }
                carVm1.bindContext(EcuPlatform.ME7, injectedLogger = null)
                advanceUntilIdle()
                val carMgr = gateway.createdLoggers.last().third
                carVm1.close()
                advanceUntilIdle()
                assertEquals(0, carMgr.stopCount, "Car-owned RecordingCoordinator logger must stay alive after screen close")

                // Re-opening LoggerScreen for the same car reuses the exact same LoggerManager
                val carVm2 = scope.get<LoggerViewModel> { parametersOf(ctx) }
                carVm2.bindContext(EcuPlatform.ME7, injectedLogger = null)
                advanceUntilIdle()
                assertSame(carMgr, carVm2.uiState.value.modeLogger, "Re-opening screen reattaches to car's RecordingCoordinator instance")
                carVm2.close()
            } finally {
                scope.close()
                coordinator.reset()
            }
        } finally {
            koinApp.close()
        }
    }
}
