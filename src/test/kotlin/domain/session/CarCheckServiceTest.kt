package domain.session

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import di.MxTKoin
import domain.math.map.Map3d
import domain.model.boostrequest.Ds1LimitFile
import domain.model.boostrequest.LoadRequestFile
import domain.model.boostrequest.Resolved
import domain.model.calibration.MapSlotResolver
import domain.model.carcheck.CarCheckResult
import domain.model.carcheck.MapWriteBack
import domain.model.carcheck.checkCarMaps
import domain.model.carcheck.checkCarSteps
import domain.model.displacement.DisplacementCalculation
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.injector.InjectorTables
import domain.model.intaketemp.IntakeTempTables
import domain.model.intaketemp.Med17IntakeTemp
import domain.model.me7.MapSensorWizard
import domain.model.me7settings.Me7Settings
import domain.model.med17.resolvePressureSensors
import domain.model.optimizer.KfprgSolver
import domain.model.optimizer.KfurlSolver
import domain.model.pidgains.SteadyGainMaps
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import domain.port.BinWriteGateway
import domain.port.DispatcherProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import replay.BinPair
import replay.BinSweepPairs
import replay.PublicLog
import replay.RealCars
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class CarCheckServiceTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `check uses session IO and a draft commit keeps the previous result`() {
        val ioThread = AtomicReference<Thread>()
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "car-check-test-io").also(ioThread::set)
        }.asCoroutineDispatcher().use { io ->
            val dispatchers = object : DispatcherProvider {
                override val main = Dispatchers.Default
                override val default = Dispatchers.Default
                override val io = io
            }
            TestCarFixture(File(root, "store"), dispatchers).use { app ->
                val bin = File("example/motronic/06A906018CG.bin").copyTo(File(root, "stock.bin"))
                val xdf = File("example/motronic/06A906018CG.xdf").copyTo(File(root, "stock.xdf"))
                val opened = app.openCar(EcuPlatform.MOTRONIC, bin, xdf, openDraft = true)
                val (scope, pinned) = MxTKoin.openCarScope(app.koin, CarContext.forCar(opened.car))
                val checks = mutableListOf<String>()
                val writer = object : BinWriteGateway by pinned.binWriter {
                    override fun writeBatchToCheckCopy(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
                        assertSame(ioThread.get(), Thread.currentThread())
                        checks += writes.single().first.tableName
                        pinned.binWriter.writeBatchToCheckCopy(file, writes)
                    }
                }
                val session = CarSession(
                    pinned.context, pinned.calibration, writer, pinned.settings, pinned.logs, pinned.sharedAxes,
                    pinned.workspace, pinned.simulator, pinned.plotter, pinned.loggerGateway, pinned.exporter, pinned.dispatchers,
                )
                try {
                    val service = CarCheckService(session, app.controller)
                    SwingUtilities.invokeAndWait { service.start() }
                    val result = assertIs<CarCheckResult.Checked>(awaitResult(service).result)
                    assertEquals(1, result.writtenBack)

                    val draft = requireNotNull(opened.draft).binFile
                    val (definition, map) = app.tables.single()
                    val before = draft.readBytes()
                    val commit = app.binWriter.commitCount.value
                    app.binWriter.writeBatchToFile(draft, listOf(definition to map))
                    app.awaitCalibrationState { it.readCommit > commit && !it.isRereadPending }
                    assertEquals(result, service.state.value.result)
                    assertEquals(listOf("MLHFM"), checks)
                    assertContentEquals(before, draft.readBytes())
                } finally {
                    session.close()
                    scope.close()
                }
            }
        }
    }

    @Test
    fun `a definition replacement cancels the older check and publishes only the replacement maps`() {
        val bin = File("example/motronic/06A906018CG.bin").copyTo(File(root, "source.bin"))
        val source = File("example/motronic/06A906018CG.xdf").copyTo(File(root, "source.xdf"))
        val replacement = File(root, "fueling.xdf").apply {
            writeText(
                """
                <XDFFORMAT>
                  <XDFCONSTANT>
                    <title>FGAT0</title>
                    <EMBEDDEDDATA mmedaddress="0x6A37" mmedelementsizebits="8"/>
                    <MATH equation="X * 0.0078125"><VAR id="X"/></MATH>
                  </XDFCONSTANT>
                </XDFFORMAT>
                """.trimIndent(),
            )
        }
        TestCarFixture(File(root, "store")).use { app ->
            val opened = app.openCar(EcuPlatform.MOTRONIC, bin, source)
            val (scope, session) = MxTKoin.openCarScope(app.koin, CarContext.forCar(opened.car))
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            try {
                val check = CarCheckService(session, app.controller, writeBack = { file, steps, writer ->
                    if (steps.flatten().any { it.tableName == "MLHFM" }) {
                        started.complete(Unit)
                        try {
                            release.await()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                    checkCarSteps(file, steps, writer)
                })
                check.start()
                runBlocking { withTimeout(30_000) { started.await() } }
                assertEquals(null, check.state.value.result)
                val entry = app.controller.addDefinition(opened.car.id, CarDefinitions(xdf = replacement.path))
                app.controller.useDefinition(entry.id)
                runBlocking { withTimeout(30_000) { cancelled.await() } }
                val final = assertIs<CarCheckResult.Checked>(awaitResult(check).result)
                assertEquals(setOf("FGAT0"), final.maps.keys.map { it.tableName }.toSet())
                assertEquals(1, final.writtenBack)
            } finally {
                release.complete(Unit)
                scope.close()
            }
        }
    }

    @Test
    fun `an unexpected check error warns and the next definition still gets checked`() {
        val bin = File("example/motronic/06A906018CG.bin").copyTo(File(root, "source.bin"))
        val source = File("example/motronic/06A906018CG.xdf").copyTo(File(root, "source.xdf"))
        val replacement = source.copyTo(File(root, "replacement.xdf"))
        TestCarFixture(File(root, "store")).use { app ->
            val opened = app.openCar(EcuPlatform.MOTRONIC, bin, source)
            val (scope, session) = MxTKoin.openCarScope(app.koin, CarContext.forCar(opened.car))
            val attempted = CompletableDeferred<Unit>()
            try {
                var fail = true
                val check = CarCheckService(session, app.controller, writeBack = { file, steps, writer ->
                    if (fail) {
                        fail = false
                        attempted.complete(Unit)
                        error("Unexpected check error")
                    }
                    checkCarSteps(file, steps, writer)
                })
                check.start()
                val failed = runBlocking {
                    withTimeout(30_000) { attempted.await() }
                    withTimeoutOrNull(5_000) { check.state.first { it.result != null } }
                }
                val warning = assertIs<CarCheckResult.Unavailable>(assertNotNull(failed).result)
                assertEquals("The BIN and definition could not be checked.", warning.reason)
                assertEquals(emptySet(), failed.missingSteps)
                assertEquals(emptySet(), failed.failedSteps)

                val entry = app.controller.addDefinition(opened.car.id, CarDefinitions(xdf = replacement.path))
                app.controller.useDefinition(entry.id)
                val checked = runBlocking {
                    withTimeout(30_000) { check.state.first { it.result is CarCheckResult.Checked } }
                }
                assertEquals(1, assertIs<CarCheckResult.Checked>(checked.result).writtenBack)
            } finally {
                scope.close()
            }
        }
    }

    @Test
    fun `public definitions offer the same pages before Setup and after applying the profile`() {
        val copies = listOf(
            BinPair("ME7", "ME7 example XDF copy", "example/me7/8D0907551M-20190711/8D0907551M-20190711.xdf", "example/me7/bin/8D0907551M-0002.bin"),
            BinPair("ME7", "ME7 example KP copy", "example/me7/8D0907551M-20190711/8D0907551M-20190711.kp", "example/me7/bin/8D0907551M-0002.bin"),
        )
        val public = BinSweepPairs.all.filterNot(::privatePair) + copies
        for ((index, pair) in public.distinctBy { it.xdfPath }.withIndex()) {
            val (before, after, elapsed) = audit(pair, File(root, "public-$index"))
            assertEquals(before.missingSteps, after.missingSteps, pair.toString())
            assertEquals(before.failedSteps, after.failedSteps, pair.toString())
            println("Public workflow ${pair.xdfPath}: missing=${after.missingSteps}, failed=${after.failedSteps}")
            if (pair.platform == "MED9") {
                val checked = assertIs<CarCheckResult.Checked>(before.result)
                println("Public 2 MiB BIN ${pair.xdfPath}: ${checked.writtenBack}/${checked.maps.size} written back in $elapsed")
            }
        }
    }

    @Test
    fun `MED9 Boost Request's LDXRN write marks the stop done`() {
        val bin = File("example/med9/MED9_STOCK.bin").copyTo(File(root, "med9.bin"))
        val xdf = File("example/med9/1K090711S.xdf").copyTo(File(root, "med9.xdf"))
        TestCarFixture(File(root, "med9")).use { app ->
            val opened = app.openCar(EcuPlatform.MED9, bin, xdf, openDraft = true)
            val (scope, _) = MxTKoin.openCarScope(app.koin, CarContext.forCar(opened.car))
            val draft = requireNotNull(opened.draft).binFile
            val boost = ecu.api.EcuWorkflowDescriptor.CalibrationStepId.BOOST_REQUEST
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                val check = awaitResult(scope.get<CarCheckService>())
                assertTrue(boost !in check.missingSteps && boost !in check.failedSteps)
                runBlocking { withTimeout(30_000) { flow.state.first { it.settled && it.status(boost) == StepStatus.NONE } } }

                val raw = replay.RawXdf(xdf).tables.single { it.name == "Max Load (LDXRN)" }
                val (definition, held) = app.tables.single { it.first.tableName == raw.name }
                val before = raw.z.raw(draft.readBytes(), 0, 0)
                val proposed = Map3d(held).apply { zAxis[0][0] = raw.z.value(before + 1.0) }
                assertIs<domain.port.BinWriteOutcome.Success>(app.binWriter.writeBatchToDraft(listOf(definition to proposed)))
                assertEquals(before + 1, raw.z.raw(draft.readBytes(), 0, 0))
                runBlocking { withTimeout(30_000) { flow.state.first { it.settled && it.status(boost) == StepStatus.DONE } } }
            } finally {
                scope.close()
            }
        }
    }

    @Test
    @Tag("internal-fixture")
    @RequiresPrivateTestData
    fun `audit private definition coverage by family`() = PublicLog.only(listOf("Private workflow ")) {
        val privatePairs = (BinSweepPairs.all.filter(::privatePair) + RealCars.corpus).distinctBy { it.xdfPath }
        for ((family, pairs) in privatePairs.groupBy { it.platform }) {
            var missing = 0
            for ((index, pair) in pairs.withIndex()) {
                val (_, resolved) = try {
                    audit(pair, File(root, "$family-$index"), private = true)
                } catch (e: Exception) {
                    throw AssertionError("Private workflow $family definition ${index + 1}: ${e.javaClass.simpleName}")
                }
                missing += resolved.missingSteps.size
            }
            println("Private workflow $family: ${pairs.size} definitions, $missing missing steps")
        }
    }

    @Test
    @Tag("internal-fixture")
    @RequiresPrivateTestData
    fun `measure the private write back on the largest MED17 definition`() = PublicLog.only(listOf("Private write back ")) {
        val pair = RealCars.corpus.asSequence()
            .filter { it.platform == "MED17" && "stock" in it.label }
            .maxBy { PrivateTestData.file(it.xdfPath).length() }
        val stock = PrivateTestData.file(pair.binPath).copyTo(File(root, "stock.bin"))
        val xdf = PrivateTestData.file(pair.xdfPath).copyTo(File(root, "definition.xdf"))
        TestCarFixture(File(root, "store")).use { app ->
            val opened = app.openCar(EcuPlatform.MED17, stock, xdf)
            val (scope, session) = MxTKoin.openCarScope(app.koin, CarContext.forCar(opened.car))
            try {
                val ownership = CompletableDeferred<List<List<TableDefinition>>>()
                val check = CarCheckService(session, app.controller, writeBack = { _, steps, _ ->
                    ownership.complete(steps)
                    CarCheckResult.Checked(emptyMap())
                })
                check.start()
                val steps = runBlocking { withTimeout(30_000) { ownership.await() } }
                runBlocking {
                    val bin = stock
                    val writer = session.binWriter
                    val all = steps.flatten().distinct()
                    assertTrue(all.size > 1, "The widest definition must give the check more than one page map")
                    val singled = all.first()
                    val startSingle = TimeSource.Monotonic.markNow()
                    val one = checkCarMaps(bin, listOf(singled), writer)
                    println("Private write back MED17: one map ${startSingle.elapsedNow()}")
                    assertEquals(1, (one as? CarCheckResult.Checked)?.writtenBack)

                    val startAll = TimeSource.Monotonic.markNow()
                    val checked = checkCarSteps(bin, steps, writer)
                    val passed = checked as? CarCheckResult.Checked ?: error("The largest private pair did not yield map results")
                    println("Private write back MED17: ${passed.writtenBack}/${passed.maps.size} maps in ${startAll.elapsedNow()}")
                    assertTrue(passed.writtenBack > 0)

                    val malformed = singled.copy(zAxis = singled.zAxis.copy(equation = "0 * X"))
                    val modified = steps.map { step -> step.map { if (it == singled) malformed else it } }
                    val startRefused = TimeSource.Monotonic.markNow()
                    val rejected = checkCarSteps(bin, modified, writer) as? CarCheckResult.Checked
                        ?: error("The private pair with one deliberate map refusal did not yield map results")
                    println("Private write back MED17: one deliberate refusal, ${rejected.writtenBack}/${rejected.maps.size} maps in ${startRefused.elapsedNow()}")
                    assertTrue(rejected.maps[malformed] is MapWriteBack.Failed)
                    assertTrue(passed.maps - singled == rejected.maps - malformed, "One refusal changed another map's result")

                    val refusedInEveryStep = steps.mapNotNull { it.firstOrNull() }.distinct().associateWith {
                        it.copy(zAxis = it.zAxis.copy(equation = "0 * X"))
                    }
                    val worstCase = steps.map { step -> step.map { refusedInEveryStep[it] ?: it } }
                    var individualWrites = 0
                    val countedWriter = object : BinWriteGateway by writer {
                        override fun writeBatchToCheckCopy(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
                            if (writes.size == 1) individualWrites++
                            writer.writeBatchToCheckCopy(file, writes)
                        }
                    }
                    val startWorstCase = TimeSource.Monotonic.markNow()
                    val slow = assertIs<CarCheckResult.Checked>(checkCarSteps(bin, worstCase, countedWriter))
                    println("Private write back MED17: a refusal in every populated step, ${slow.writtenBack}/${slow.maps.size} maps in ${startWorstCase.elapsedNow()}")
                    assertTrue(refusedInEveryStep.values.all { slow.maps[it] is MapWriteBack.Failed })
                    assertTrue(passed.maps - refusedInEveryStep.keys == slow.maps - refusedInEveryStep.values.toSet())
                    assertTrue(individualWrites < all.size, "A refused step must still batch maps that can be checked together")
                }
                Unit
            } finally {
                scope.close()
            }
        }
    }

    private fun privatePair(pair: BinPair): Boolean =
        pair.platform == "MED17" || pair.xdfPath.startsWith("example/me7/s4/")

    private fun audit(pair: BinPair, dir: File, private: Boolean = false): Triple<CarCheckState, CarCheckState, String> {
        assertTrue(dir.mkdir())
        val definition = (if (private) PrivateTestData.file(pair.xdfPath) else pair.xdf)
            .copyTo(File(dir, if (pair.isKp) "definition.kp" else "definition.xdf"))
        val bin = (if (private && pair.platform == "MED17") PrivateTestData.file(pair.binPath) else pair.bin)
            .copyTo(File(dir, "stock.bin"))
        val family = EcuPlatform.valueOf(pair.platform.uppercase())
        TestCarFixture(File(dir, "store")).use { app ->
            val opened = app.openCar(family, bin, definition.takeUnless { pair.isKp }, definition.takeIf { pair.isKp })
            val start = TimeSource.Monotonic.markNow()
            val before = scan(app, opened.car, resolveOnly = private)
            val elapsed = start.elapsedNow().toString()
            val active = requireNotNull(app.openCar)
            val workspace = app.workspace.state.value
            val profile = requireNotNull(active.profileFrom(workspace.defaultProfiles, workspace.userProfiles))
            app.workspace.autoApplyProfile(profile)
            val after = if (private) before else scan(app, requireNotNull(app.openCar))
            val visibleCar = requireNotNull(app.openCar)
            val context = CarContext.forCar(visibleCar)
            for (result in listOf(before, after)) {
                assertTrue(
                    result.missingSteps.none { pageHasMap(app, context, it) },
                    "$family: the rail omitted a page with a definition map",
                )
                val maps = (result.result as? CarCheckResult.Checked)?.maps.orEmpty()
                assertTrue(result.failedSteps.all { step ->
                    result.mapsByStep[step].orEmpty().all { maps[it] is domain.model.carcheck.MapWriteBack.Failed }
                }, "A step with a usable map was counted failed")
            }
            return Triple(before, after, elapsed)
        }
    }

    /** The pages' input resolvers, independent of which probes register ownership for the rail. */
    private fun pageHasMap(app: TestCarFixture, context: CarContext, step: CalibrationStepId): Boolean {
        val calibration = app.calibration.state.value
        val tables = calibration.tables
        val selected = app.calibration.selectedMapAssignments()
        val workflow = context.module.workflow
        fun slot(id: CalibrationMapSlot) = MapSlotResolver.resolve(selected[id.storageKey], tables)
        fun ds1File() = Ds1LimitFile.resolve(tables)
        return when (step) {
            CalibrationStepId.INJECTORS -> listOfNotNull(
                slot(CalibrationMapSlot.KRKTE), slot(CalibrationMapSlot.KRKTE_PFI), slot(CalibrationMapSlot.KRKTE_GDI),
                InjectorTables.find(tables, "FGAT0", "KRKTE", "KRKATE"),
                InjectorTables.find(tables, "TVUB", "TVUBAT", "TVUB_PFI"),
                InjectorTables.find(tables, "TEMIN", "TEMINVA", "FKKVS"),
            ).isNotEmpty()
            CalibrationStepId.MAF -> {
                val related = mafTables(tables)
                listOfNotNull(slot(CalibrationMapSlot.MLHFM), related.kfkhfm, related.kfmldmx, related.mlmax).isNotEmpty()
            }
            CalibrationStepId.ALPHA_N -> slot(CalibrationMapSlot.WDKUGDN) != null
            CalibrationStepId.VE_MODEL -> listOfNotNull(
                KfurlSolver.selectKfurl(tables, slot(CalibrationMapSlot.KFURL)).table,
                KfprgSolver.selectKfprg(tables, slot(CalibrationMapSlot.KFPRG)).table,
                slot(CalibrationMapSlot.KFPBRK),
            ).isNotEmpty()
            CalibrationStepId.DISPLACEMENT -> DisplacementCalculation.resolve(tables).isNotEmpty()
            CalibrationStepId.MAP_SENSOR -> MapSensorWizard.resolveDslDefinitions(tables).let { it.first != null || it.second != null }
            CalibrationStepId.PRESSURE_SENSORS ->
                resolvePressureSensors(tables, calibration.allTableDefinitions, calibration.withheldDefinitions)
                    .let { it.definitions.isNotEmpty() || it.interfaceType != null }
            CalibrationStepId.BOOST_REQUEST -> if (workflow.capabilities.hasDs1FlexMapSwitch &&
                context.module.writeTargetPolicy.supportsMapSwitching
            ) {
                val file = ds1File()
                file.ceiling != Resolved.Absent || listOf(Ds1LimitFile.BOOST, Ds1LimitFile.LOAD, Ds1LimitFile.COMPRESSOR).any(file::holds)
            } else {
                val file = LoadRequestFile.resolve(context.family, tables, selected, context.hack5120)
                listOf(file.ldrxn, file.knock, file.ceiling).any { it != Resolved.Absent }
            }
            CalibrationStepId.THROTTLE_HANDOFF -> slot(CalibrationMapSlot.KFVPDKSD) != null
            CalibrationStepId.BOOST_CONTROL -> listOfNotNull(
                slot(CalibrationMapSlot.KFLDRL), slot(CalibrationMapSlot.KFLDIMX),
            ).isNotEmpty() || resolvePidGainMaps(tables, context.module.mapCatalog, context.hack5120, ::slot).first.isNotEmpty() ||
                SteadyGainMaps.resolve(tables, context.hack5120, workflow.oscillationRun).definitions.isNotEmpty()
            CalibrationStepId.FUEL_TRIM -> slot(CalibrationMapSlot.RKW) != null || FuelTrimBulkApply.enumerateRkwTables(tables).isNotEmpty()
            CalibrationStepId.INTAKE_TEMP -> if (workflow.capabilities.hasDs1FlexMapSwitch) {
                val file = Med17IntakeTemp.resolve(tables)
                file.ldiata != null || file.outsideAir != null || file.limits.holds(Ds1LimitFile.LOAD)
            } else {
                val file = IntakeTempTables.resolve(tables, slot(CalibrationMapSlot.KFZW), requireNotNull(calibration.binFile).readBytes())
                listOfNotNull(file.kftarx, file.kftarxzk, file.fwftbrta, file.ldiata, file.kfzwwlnm).isNotEmpty()
            }
            CalibrationStepId.TORQUE_TIMING -> listOf(
                CalibrationMapSlot.KFMIOP, CalibrationMapSlot.KFMIRL, CalibrationMapSlot.KFZWOP, CalibrationMapSlot.KFZW,
            ).any { slot(it) != null } ||
                domain.model.med17.torque.Med17TorqueMaps.normalization(tables).isNotEmpty() ||
                domain.model.med17.torque.Med17TorqueMaps.driverPedals(tables).isNotEmpty() ||
                domain.model.med17.torque.Med17TorqueMaps.torqueLimits(tables).isNotEmpty()
            CalibrationStepId.PFI_SHARE, CalibrationStepId.LAMBDA_TARGET -> workflow.offersStep(step, tables)
            CalibrationStepId.REV_LIMIT, CalibrationStepId.IDLE, CalibrationStepId.SPEED_LIMIT,
            CalibrationStepId.WHEELS_GEARS, CalibrationStepId.TRACTION ->
                workflow.settingsPages.firstOrNull { it.step == step }?.let {
                    Me7Settings.resolve(calibration.definitionsInBin, it).isNotEmpty()
                } == true
        }
    }

    private fun scan(app: TestCarFixture, car: Car, resolveOnly: Boolean = false): CarCheckState {
        val (scope, session) = MxTKoin.openCarScope(app.koin, CarContext.forCar(car))
        return try {
            val service = if (!resolveOnly) CarCheckService(session, app.controller)
            else CarCheckService(session, app.controller, writeBack = { _, steps, _ ->
                CarCheckResult.Checked(steps.flatten().associateWith { MapWriteBack.WrittenBack })
            })
            service.start()
            awaitResult(service)
        } finally {
            scope.close()
        }
    }

    private fun awaitResult(service: CarCheckService): CarCheckState = runBlocking {
        withTimeout(60_000) { service.state.first { it.result != null } }
    }
}
