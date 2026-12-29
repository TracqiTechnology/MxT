package domain.session

import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.DraftCar
import di.MxTKoin
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.LogSessionRepository
import domain.port.CalibrationMapSlot.KFPRG
import domain.port.CalibrationMapSlot.KFURL
import domain.port.CalibrationMapSlot.KRKTE
import domain.port.CalibrationMapSlot.WDKUGDN
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.ALPHA_N
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_CONTROL
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.CLOSED_LOOP
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.DISPLACEMENT
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.OPEN_LOOP
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assumptions.assumeTrue
import replay.ClosedOpenLoopW8
import support.RealWiringTestBase.Companion.ME7_BIN
import support.RealWiringTestBase.Companion.ME7_PROFILE
import support.RealWiringTestBase.Companion.ME7_XDF
import support.TestCarFixture
import support.UnreadableFile
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import ui.screens.wdkugdn.WdkugdnViewModel
import ui.screens.displacement.DisplacementViewModel
import ui.screens.krkte.KrkteViewModel

class CarFlowServiceTest {
    @Test
    fun `reading the car's stored logs leaves the live page log readers and both axis transfers intact`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        val onFile = File(ClosedOpenLoopW8.ME7_LOG)
        val liveLog = File(ClosedOpenLoopW8.ME7_LOG_2)
        val wideband = File(ClosedOpenLoopW8.AFR_LOG)
        assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, 0, listOf(onFile)).single())
        assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, 0, listOf(wideband)).single())
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        try {
            val bin = assertNotNull(session.calibration.state.value.binFile)
            val before = bin.readBytes()
            val commit = session.binWriter.commitCount.value
            val axes = session.sharedAxes
            val x = arrayOf(25.0, 100.0, 180.0)
            val y = arrayOf(1800.0, 3800.0, 6000.0)
            axes.setKfmiopEditedXAxis(x)
            axes.setKfmiopEditedYAxis(y)
            val transfer = Map3d(x, y, Array(y.size) { Array(x.size) { 42.0 } })
            axes.exportLdrpidKfldrl(transfer)
            axes.exportLdrpidKfldimx(transfer)
            runBlocking {
                session.logs.loadClosedLoopFiles(listOf(liveLog), "Live Closed Loop")
                session.logs.loadOpenLoopFiles(listOf(File(ClosedOpenLoopW8.OPEN_LOG)))
                session.logs.loadWidebandFiles(listOf(wideband))
                session.logs.loadKfvpdksdFiles(listOf(File("example/me7/logs/me7/me7logger.csv")), "Live Throttle")
            }
            val closed = session.logs.closedLoopLogs.value.also { assertTrue(it.isNotEmpty()) }
            val open = session.logs.openLoopLogs.value.also { assertTrue(it.isNotEmpty()) }
            val afr = session.logs.widebandLogs.value.also { assertTrue(it.isNotEmpty()) }
            val throttle = assertNotNull(session.logs.kfvpdksdLogs.value).also { assertTrue(it.isNotEmpty()) }

            val service = scope.get<CarFlowService>()
            service.start()
            assertEquals(StepStatus.READY, service.state.firstValue { it.settled }.status(CLOSED_LOOP))
            assertContentEquals(before, bin.readBytes())
            assertEquals(commit, session.binWriter.commitCount.value)
            assertContentEquals(x, axes.kfmiopEditedXAxis.firstValue())
            assertContentEquals(y, axes.kfmiopEditedYAxis.firstValue())
            assertEquals(transfer, axes.peekLdrpidKfldrl())
            assertEquals(transfer, axes.peekLdrpidKfldimx())
            assertEquals(closed, session.logs.closedLoopLogs.value)
            assertEquals(open, session.logs.openLoopLogs.value)
            assertEquals(afr, session.logs.widebandLogs.value)
            assertEquals(throttle, session.logs.kfvpdksdLogs.value)
        } finally {
            scope.close()
        }
    }

    @Test
    fun `scan offers KRKTE only until its stored value matches the result and never writes itself`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        try {
            val service = scope.get<CarFlowService>()
            val bin = assertNotNull(fixture.calibration.state.value.binFile)
            val original = bin.readBytes()
            val commit = session.binWriter.commitCount.value
            val axes = session.sharedAxes.kfmiopEditedXAxis.firstValue()
            val closedLoop = session.logs.closedLoopLogs.value
            val openLoop = session.logs.openLoopLogs.value
            val wideband = session.logs.widebandLogs.value
            val throttle = session.logs.kfvpdksdLogs.value

            assertFalse(service.state.value.settled)
            service.start()
            assertEquals(StepStatus.READY, service.state.firstValue { it.settled }.status(INJECTORS))
            assertContentEquals(original, bin.readBytes())
            assertEquals(commit, session.binWriter.commitCount.value)
            assertContentEquals(axes, session.sharedAxes.kfmiopEditedXAxis.firstValue())
            assertEquals(closedLoop, session.logs.closedLoopLogs.value)
            assertEquals(openLoop, session.logs.openLoopLogs.value)
            assertEquals(wideband, session.logs.widebandLogs.value)
            assertEquals(throttle, session.logs.kfvpdksdLogs.value)

            val (definition, _) = assertNotNull(session.calibration.findMap(KRKTE))
            // The default M-box settings calculate the stock injector's value at this file's resolution.
            // Use the page's displayed default proposal so this also exercises the writer's quantization.
            val vm = scope.get<ui.screens.krkte.KrkteViewModel> {
                org.koin.core.parameter.parametersOf(CarContext.forCar(car))
            }
            val pageValue = vm.uiState.value.valueToWrite
            vm.close()
            val write = session.binWriter.writeToDraft(definition, Map3d().apply { zAxis = arrayOf(arrayOf(pageValue)) })
            assertEquals(BinWriteOutcome.Success, write)
            service.state.firstValue { it.settled && it.status(INJECTORS) == StepStatus.DONE }

            val draft = assertNotNull(fixture.drafts.draftOf(DraftCar(car.id, fixture.store.carDir(car.id))))
            assertEquals(commit + 1, session.binWriter.commitCount.value)
            assertFalse(original.contentEquals(draft.binFile.readBytes()))
            assertContentEquals(original, bin.readBytes())
        } finally {
            scope.close()
        }
    }

    @Test
    fun `Alpha N is quiet until a VE write changes its result and remains so after reopening`() = withCar { fixture ->
        fun tuneAssignment(prefix: String, chooseLarge: Boolean) {
            val candidates = fixture.tables.map { it.first }.filter { it.tableName.startsWith(prefix) }
            fun factor(definition: data.parser.xdf.TableDefinition) =
                Regex("^[0-9.eE+-]+").find(definition.zAxis.equation.trim())?.value?.toDouble() ?: 0.0
            val pick = if (chooseLarge) candidates.maxByOrNull(::factor) else candidates.minByOrNull(::factor)
            fixture.selectMap(if (prefix == "KFURL") KFURL else KFPRG, assertNotNull(pick))
        }

        tuneAssignment("KFURL", chooseLarge = true)
        tuneAssignment("KFPRG", chooseLarge = false)
        val wdkugdn = assertNotNull(fixture.findMap(WDKUGDN))
        var expected = StepStatus.NONE
        fun withNewScan(action: (CarSession) -> Unit) {
            val ctx = CarContext.forCar(assertNotNull(fixture.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, ctx)
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                assertEquals(expected, flow.state.firstValue { it.settled }.status(ALPHA_N))
                action(session)
            } finally {
                scope.close()
            }
        }

        fun writeVe(session: CarSession, factor: Double) {
            val (definition, map) = assertNotNull(session.calibration.findMap(KFURL))
            val tuned = Map3d(emptyArray(), emptyArray(), Array(map.zAxis.size) { r ->
                Array(map.zAxis[r].size) { c -> map.zAxis[r][c] * factor }
            })
            val commit = session.binWriter.commitCount.value
            assertEquals(BinWriteOutcome.Success, session.binWriter.writeToDraft(definition, tuned))
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isReading && !it.isRereadPending }
        }

        withNewScan { session ->
            WdkugdnViewModel(session).use { vm ->
                assertTrue(vm.canWriteWdkugdn())
                assertEquals(wdkugdn.second, vm.uiState.value.wdkugdnPair?.second)
            }
            writeVe(session, 1.15)
        }
        expected = StepStatus.READY
        withNewScan { session ->
            val commit = session.binWriter.commitCount.value
            WdkugdnViewModel(session).use { vm ->
                assertTrue(vm.canWriteWdkugdn())
                vm.requestWdkugdnWrite()
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            }
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isReading && !it.isRereadPending }
        }
        expected = StepStatus.DONE
        withNewScan { session -> writeVe(session, 1.17) }
        expected = StepStatus.READY
        withNewScan { }
    }

    @Test
    fun `writing Displacement makes Alpha N and a written KRKTE ready`() = withCar { fixture ->
        val context = CarContext.forCar(assertNotNull(fixture.openCar))
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, context)
        val injector = FlowStop(INJECTORS, "KRKTE")
        try {
            val flow = scope.get<CarFlowService>()
            flow.start()
            val stock = flow.state.firstValue { it.settled }
            assertEquals(StepStatus.NONE, stock.status(ALPHA_N))
            assertEquals(StepStatus.NONE, stock.status(DISPLACEMENT))
            KrkteViewModel(session).use { krkte ->
                krkte.requestSingleWrite()
                assertEquals(BinWriteOutcome.Success, krkte.confirmWrite())
            }
            val fuelWritten = flow.state.firstValue { it.settled && it.stops[injector] == StepStatus.DONE }
            assertEquals(StepStatus.NONE, fuelWritten.status(ALPHA_N))

            DisplacementViewModel(session).use { displacement ->
                displacement.state.firstValue { !it.loading }
                displacement.updateDisplacement(3.0)
                val proposal = displacement.state.firstValue { it.canWrite }
                assertEquals(listOf("KUMSRL", "KISRM"), proposal.changes)
                runBlocking { displacement.write(proposal.target) }
                assertEquals(BinWriteOutcome.Success, displacement.state.firstValue { it.outcome != null }.outcome)
            }
            val updated = flow.state.firstValue { it.settled && it.status(DISPLACEMENT) == StepStatus.DONE }
            assertEquals(StepStatus.READY, updated.status(ALPHA_N))
            assertEquals(StepStatus.READY, updated.stops[injector])
        } finally {
            scope.close()
        }
    }

    @Test
    fun `closing a session cancels an unfinished proposal without publishing it`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val probe = StepProbe(
            stop = FlowStop(INJECTORS, "KRKTE"),
            maps = { listOfNotNull(it.map(KRKTE)?.first) },
            prepare = {
                StepProposal(emptyList()) {
                    try {
                        entered.complete(Unit)
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            },
        )
        val service = CarFlowService(
            session, fixture.controller, fixture.drafts, fixture.logLibrary,
            FlowLogSelection { _, _ -> FlowLogs(emptyList()) }, session.logs, listOf(probe),
        )
        try {
            runBlocking {
                withTimeout(30_000) {
                    service.start()
                    entered.await()
                    scope.close()
                    cancelled.await()
                    assertEquals(CarFlow(), service.state.value)
                }
            }
        } finally {
            if (!scope.closed) scope.close()
        }
    }

    @Test
    fun `a setting change recomputes only the stop that reads that setting`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        val changed = CompletableDeferred<Unit>()
        val flows = CopyOnWriteArrayList<Double>()
        val secondCount = AtomicInteger()
        val slot: (StepInputs) -> List<data.parser.xdf.TableDefinition> = { listOfNotNull(it.map(KRKTE)?.first) }
        val probes = listOf(
            StepProbe(FlowStop(INJECTORS, "KRKTE"), slot, prepare = {
                val cc = session.settings.hardware.value.injectorCcMin
                StepProposal(listOf(cc)) {
                    flows += cc
                    if (cc == 540.0) changed.complete(Unit)
                    null
                }
            }),
            StepProbe(FlowStop(INJECTORS, "Injector Scaling"), slot, prepare = {
                StepProposal(emptyList()) {
                    secondCount.incrementAndGet()
                    null
                }
            }),
        )
        val service = CarFlowService(
            session, fixture.controller, fixture.drafts, fixture.logLibrary,
            FlowLogSelection { _, _ -> FlowLogs(emptyList()) }, session.logs, probes,
        )
        try {
            service.start()
            service.state.firstValue { it.settled }
            val before = flows.toList()
            val secondBefore = secondCount.get()
            fixture.settings.updateHardware { it.copy(injectorCcMin = 540.0) }
            runBlocking { withTimeout(30_000) { changed.await() } }
            service.state.firstValue { it.settled }
            // A scan that the next trigger cancels has calculated already and is not kept, so a stop can calculate twice.
            assertTrue(before.isNotEmpty() && 540.0 !in before)
            assertEquals(setOf(540.0), flows.drop(before.size).toSet())
            assertTrue(secondBefore > 0)
            assertEquals(secondBefore, secondCount.get())
        } finally {
            scope.close()
        }
    }

    @Test
    fun `the FKKVS view stays quiet with a stored change available and is done after the write`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        try {
            val (definition, file) = session.calibration.state.value.tables.first { it.first.tableName == "FKKVS" }
            val values = Map3d(emptyArray(), emptyArray(), Array(file.zAxis.size) { row ->
                Array(file.zAxis[row].size) { col -> file.zAxis[row][col] * 0.95 }
            })
            assertTrue(changesStoredCells(session.binWriter, definition, file, values))
            val stop = FlowStop(INJECTORS, "FKKVS")
            val probe = StepProbe(stop, { listOf(definition) }, prepare = {
                StepProposal(emptyList()) { listOf(definition to values) }
            })
            val service = CarFlowService(
                session, fixture.controller, fixture.drafts, fixture.logLibrary,
                FlowLogSelection { _, _ -> FlowLogs(emptyList()) }, session.logs, listOf(probe),
            )
            service.start()
            assertEquals(StepStatus.NONE, service.state.firstValue { it.settled }.stops[stop])
            assertEquals(BinWriteOutcome.Success, session.binWriter.writeToDraft(definition, values))
            assertEquals(StepStatus.DONE, service.state.firstValue { it.settled && it.stops[stop] == StepStatus.DONE }.stops[stop])
        } finally {
            scope.close()
        }
    }

    @Test
    fun `a dot calculated while a log was locked is calculated again by the next scan`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        fixture.settings.setFeedForward(true)
        fun copy(source: String, name: String) = File(source).copyTo(File(fixture.root, name))
        fun write(name: String, header: List<String>, samples: Int, row: (Int) -> String) =
            File(fixture.root, name).apply {
                writeText(buildString {
                    header.forEach(::appendLine)
                    repeat(samples) { appendLine(row(it)) }
                })
            }
        val closed = copy(ClosedOpenLoopW8.ME7_LOG, "closed loop.csv")
        val open = copy(ClosedOpenLoopW8.OPEN_LOG, "open loop.csv")
        val wideband = copy(ClosedOpenLoopW8.AFR_LOG, "wideband.csv")
        val knock = write("knock.csv", listOf(
            "TimeStamp,nmot,nmot_w,wdkba,rl_w,rlsol_w,pssol_w,pvdks_w,pus_w,ldtvm,ti_b1,fr_w,fra_w,b_lr,lamsbg_w,tmot,dwkrz_0,zwout",
            "s,rpm,rpm,%,%,%,mbar,mbar,mbar,%,ms,-,-,-,-,C,deg,deg",
        ), 20) { "${it * 0.05},4000,4000,100,150,155,2100,2080,1013,65,11.5,1,1,0,0.82,92,3,11" }
        // Boost Control reads its logs through the reader that keeps parses; the other three pages do not.
        val boost = write("overshoot.csv", listOf(
            "; MxT Logger Export", "; Log started at: 2026-12-02 11:00:00",
            "TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,plsol_w,gangi,tans",
        ), 50) { "${it / 10.0},${2500 + it * 55},95,70,${if (it < 5) 2200 else 2700},1000,2500,3,20" }
        val byTool = mapOf(
            "closed-loop" to closed, "open-loop" to open, "open-loop-afr" to wideband, "kfzw" to knock, "ldrpid" to boost,
        )
        val stops = listOf(
            FlowStop(CLOSED_LOOP, "MLHFM"), FlowStop(OPEN_LOOP, "MLHFM"),
            FlowStop(TORQUE_TIMING, "Knock"), FlowStop(BOOST_CONTROL, "Measured"),
        )
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        val reads = CopyOnWriteArrayList<String>()
        val parser = object : LogSessionRepository by session.logs {
            override suspend fun parseLdrpidLogs(
                ecuModule: EcuModule, files: List<File>, label: String, emptyMessage: String?,
                kfldimxXSlope: Double?, carIs5120: Boolean, onProgress: (Int, Int) -> Unit,
            ): EcuLogAdapter.ParsedLdrpidLogs {
                reads += "boost"
                return session.logs.parseLdrpidLogs(
                    ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress,
                )
            }

            override suspend fun loadClosedLoopFiles(files: List<File>, label: String, holder: String) =
                session.logs.loadClosedLoopFiles(files, label, holder).also { reads += "closed loop" }

            override suspend fun loadOpenLoopFiles(files: List<File>) =
                session.logs.loadOpenLoopFiles(files).also { reads += "open loop" }

            override suspend fun analyzeKfzwKnockFiles(
                files: List<File>, platform: EcuPlatform, target: Map3d, switchedTarget: Map3d?, safetyMarginFactor: Double,
            ) = session.logs.analyzeKfzwKnockFiles(files, platform, target, switchedTarget, safetyMarginFactor)
                .also { reads += "knock" }
        }
        val service = CarFlowService(
            session, fixture.controller, fixture.drafts, fixture.logLibrary,
            FlowLogSelection { _, tool ->
                FlowLogs(listOfNotNull(byTool[tool]?.let { FlowLog(it.name, 0, it) }))
            },
            RememberingLogReader(parser, session.workspace),
        )
        val locked = listOf(closed, wideband, knock, boost)
        val written = locked.map { it.lastModified() to it.length() }
        fun nextScan(before: CarFlow, maxBoost: Double): CarFlow {
            fixture.settings.saveKfmiopSettings(fixture.settings.kfmiopSettings.value.copy(maxBoostPressure = maxBoost))
            return service.state.firstValue { it.settled && it !== before }
        }
        try {
            val held = locked.map(UnreadableFile::make)
            val first = try {
                assumeTrue(held.none { it.skipped }, "this user reads a file whatever its permissions")
                service.start()
                service.state.firstValue { it.settled }
            } finally {
                held.forEach { it.close() }
            }
            assertEquals(stops.map { StepStatus.NONE }, stops.map { first.stops[it] }, "scan with locked logs")
            assertEquals(written, locked.map { it.lastModified() to it.length() }, "unlocking changes neither")

            val second = nextScan(first, 2200.0)
            assertEquals(stops.map { StepStatus.READY }, stops.map { second.stops[it] }, "scan after the lock")

            val read = reads.toList()
            val third = nextScan(second, 2300.0)
            assertEquals(stops.map { StepStatus.READY }, stops.map { third.stops[it] })
            assertEquals(read, reads.toList(), "a scan that opened every log is kept")
        } finally {
            scope.close()
        }
    }

    @Test
    fun `a partial read where one of two logs is locked does not cache a false NONE for Knock or Boost`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        fixture.settings.setFeedForward(true)
        fun write(name: String, header: List<String>, samples: Int, row: (Int) -> String) =
            File(fixture.root, name).apply {
                writeText(buildString {
                    header.forEach(::appendLine)
                    repeat(samples) { appendLine(row(it)) }
                })
            }
        val knockHeaders = listOf(
            "TimeStamp,nmot,nmot_w,wdkba,rl_w,rlsol_w,pssol_w,pvdks_w,pus_w,ldtvm,ti_b1,fr_w,fra_w,b_lr,lamsbg_w,tmot,dwkrz_0,zwout",
            "s,rpm,rpm,%,%,%,mbar,mbar,mbar,%,ms,-,-,-,-,C,deg,deg",
        )
        val cleanKnock = write("clean-knock.csv", knockHeaders, 20) {
            "${it * 0.05},4000,4000,100,150,155,2100,2080,1013,65,11.5,1,1,0,0.82,92,0,11"
        }
        val activeKnock = write("active-knock.csv", knockHeaders, 20) {
            "${it * 0.05},4000,4000,100,150,155,2100,2080,1013,65,11.5,1,1,0,0.82,92,3,11"
        }
        val boostHeaders = listOf(
            "; MxT Logger Export", "; Log started at: 2026-12-02 11:00:00",
            "TIME,nmot,wdkba,ldtvm,pvdks_w,pus_w,plsol_w,gangi,tans",
        )
        val partThrottle = write("part-throttle.csv", boostHeaders, 30) {
            "${it / 10.0},${2500 + it * 40},35,20,1100,1000,1100,3,20"
        }
        val overshoot = write("overshoot-locked.csv", boostHeaders, 50) {
            "${it / 10.0},${2500 + it * 55},95,70,${if (it < 5) 2200 else 2700},1000,2500,3,20"
        }
        val byTool = mapOf(
            "kfzw" to listOf(cleanKnock, activeKnock),
            "ldrpid" to listOf(partThrottle, overshoot),
        )
        val stops = listOf(FlowStop(TORQUE_TIMING, "Knock"), FlowStop(BOOST_CONTROL, "Measured"))
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        val service = CarFlowService(
            session, fixture.controller, fixture.drafts, fixture.logLibrary,
            FlowLogSelection { _, tool ->
                FlowLogs(byTool[tool].orEmpty().map { FlowLog(it.name, 0, it) })
            },
            RememberingLogReader(session.logs, session.workspace),
        )
        val locked = listOf(activeKnock, overshoot)
        val written = locked.map { it.lastModified() to it.length() }
        try {
            val held = locked.map(UnreadableFile::make)
            val first = try {
                assumeTrue(held.none { it.skipped }, "this user reads a file whatever its permissions")
                service.start()
                service.state.firstValue { it.settled }
            } finally {
                held.forEach { it.close() }
            }
            assertEquals(stops.map { StepStatus.NONE }, stops.map { first.stops[it] }, "partial read while second log locked")
            assertEquals(written, locked.map { it.lastModified() to it.length() })

            fixture.settings.saveKfmiopSettings(fixture.settings.kfmiopSettings.value.copy(maxBoostPressure = 2250.0))
            val second = service.state.firstValue { it.settled && it !== first }
            assertEquals(stops.map { StepStatus.READY }, stops.map { second.stops[it] }, "recomputed after unlocking second log")
        } finally {
            scope.close()
        }
    }

    @Test
    fun `a car whose only log stays locked settles and does not ask for logs`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        val directory = fixture.controller.store.revisionLogDir(car.id, 0).apply { mkdirs() }
        val log = File(ClosedOpenLoopW8.ME7_LOG).copyTo(File(directory, "from the car.csv"))
        UnreadableFile.make(log).use { held ->
            assumeTrue(!held.skipped, "this user reads a file whatever its permissions")
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
            try {
                val service = scope.get<CarFlowService>()
                service.start()
                val flow = service.state.firstValue { it.settled }

                val card = assertNotNull(flow.card)
                assertFalse(card is CarCardState.WaitingForLogs, "the card says $card")
                assertFalse(flow.closing is CarFlowClosing.ImportLogs, "the car asks for ${flow.closing}")
            } finally {
                scope.close()
            }
        }
    }

    private fun withCar(block: (TestCarFixture) -> Unit) {
        TestCarFixture().use { fixture ->
            val source = File(ME7_BIN)
            val definition = File(ME7_XDF)
            check(source.isFile && definition.isFile) { "Missing the public ME7 test fixture" }
            val bin = source.copyTo(File(fixture.root, "source.bin"))
            fixture.openCar(bin = bin, xdf = definition)
            fixture.applyBundledProfile(ME7_PROFILE)
            fixture.settings.updateHardware { it.copy(injectorCcMin = 550.0) }
            fixture.awaitCalibrationState { it.tables.isNotEmpty() && fixture.findMap(KRKTE) != null }
            block(fixture)
        }
    }

    private fun <T> kotlinx.coroutines.flow.Flow<T>.firstValue(predicate: suspend (T) -> Boolean = { true }): T =
        runBlocking { withTimeout(30_000) { first(predicate) } }
}
