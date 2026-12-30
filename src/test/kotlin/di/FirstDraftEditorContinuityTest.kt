package di

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.DraftCar
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarSession
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import replay.ClosedOpenLoopW8
import replay.ThrottleW10
import replay.VeModelReplayTest
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.fueling.FuelingViewModel
import ui.screens.intaketemp.IntakeTempViewModel
import ui.screens.intaketemp.IntakeTempMap
import ui.screens.kfmiop.KfmiopAxisConvention
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.ldrpid.PidGainsViewModel
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.maf.MafViewModel
import ui.components.MapCellCommit
import ui.screens.plsol.PlsolViewModel
import ui.screens.pressuresensors.PressureSensorsViewModel
import domain.model.med17.PressureSensorConstant
import domain.model.med17.PressureSensorKey
import domain.model.med17.PressureSensorPosition
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.vemodel.VeModelViewModel
import ui.screens.wdkugdn.WdkugdnViewModel
import java.io.Closeable
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirstDraftEditorContinuityTest {
    @TempDir
    lateinit var root: File

    @Test
    fun `KRKTE has the same injector input after TEMIN writes`() = compare(write = Editor::writeTemin) {
        val vm = viewModel<KrkteViewModel>()
        vm.updateFuelInjectorSize("684")
        observe("684") { vm.uiState.value.fuelInjectorSize }
    }

    @Test
    fun `Fueling has the same FKKVS edit after KRKTE writes`() = compare {
        val vm = viewModel<FuelingViewModel>()
        val edit = changed(assertNotNull(vm.uiState.value.fkkvsPair).second)
        vm.editFkkvs(edit)
        observe(edit) { vm.uiState.value.editedFkkvs }
    }

    @Test
    fun `Intake Temp has the same typed KFTARX cell after KRKTE writes`() = compare {
        val vm = viewModel<IntakeTempViewModel>()
        vm.onToolLogsChanged(listOf(File("example/me7/logs/me7/me7logger.csv")))
        val state = vm.uiState.await { it.result?.kftarx != null && !it.isAnalyzing }
        val shown = assertNotNull(state.result?.kftarx).proposed
        vm.commitCells(IntakeTempMap.KFTARX, listOf(MapCellCommit(0, 0, shown.zAxis[0][0] + 0.05)))
        val typed = vm.uiState.await { it.typed.kftarx.isNotEmpty() && !it.isAnalyzing }.typed
        observe(typed) { vm.uiState.await { it.result != null && !it.isAnalyzing }.typed }
    }

    @Test
    fun `VE Model has the same KFURL edit after KRKTE writes`() = compare {
        assignStockVeMaps()
        val vm = viewModel<VeModelViewModel>()
        val log = File(root, "ve-pull.csv").apply { writeText(VeModelReplayTest.pull(kfurl = 0.105)) }
        vm.onToolLogsChanged("pull", listOf(log), "Pull", hasLogs = true)
        val state = vm.uiState.await { !it.logsLoading && it.kfurlCalculated != null }
        val edit = changed(assertNotNull(state.kfurlCalculated), amount = 0.01)
        vm.editKfurl(edit)
        observe(edit) { vm.uiState.value.kfurlEdited }
    }

    @Test
    fun `Torque and Timing has the same edited KFMIOP axis after KRKTE writes`() = compare {
        val vm = viewModel<KfmiopViewModel>()
        vm.updateDesiredMaxBoostPressure("1800")
        val original = assertNotNull(vm.uiState.value.kfmiopPair).second
        val axis = original.yAxis.copyOf().also { it[it.lastIndex] += 100.0 }
        vm.updateEditedYAxis(arrayOf(axis))
        observe("1800" to axis.toList()) {
            vm.uiState.value.desiredMaxBoostPressure to runBlocking { session.sharedAxes.kfmiopEditedYAxis.first()?.toList() }
        }
    }

    @Test
    fun `Torque and Timing offers the same proposal and repeat write after writing KFMIOP`() =
        compare(write = Editor::writeKfmiop) {
            val vm = prepareKfmiop()
            val written = {
                val state = vm.uiState.value
                val file = assertNotNull(session.calibration.state.value.binFile)
                val page = state.kfmiopState
                val proposal = assertNotNull(page.publishedKfmiop)
                val definition = assertNotNull(page.kfmiopPair).first
                val stored = KfmiopAxisConvention.denormalize(proposal, page.storedRpmOnX)
                val changedCells = session.binWriter.changedCellCount(file, definition, stored).getOrThrow()
                vm.requestWrite()
                val repeat = vm.uiState.value.pendingWrite?.plan?.buildBatch()
                vm.dismissWrite()
                listOf(proposal, page.kfmirl.output, changedCells, state.batchSummary, state.writeOutcome, repeat)
            }
            written
        }

    @Test
    fun `the first KFMIOP and KFMIRL write leaves no repeat correction`() {
        runEdit(EcuPlatform.ME7, openDraft = false, write = Editor::writeKfmiop) {
            val vm = prepareKfmiop()
            val repeat = {
                val draft = assertIs<WriteTarget.ToDraft>(session.binWriter.resolveWriteTarget()).draft
                val afterFirst = draft.binFile.readBytes()
                vm.requestWrite()
                val batch = vm.uiState.value.pendingWrite?.plan?.buildBatch().orEmpty()
                val second = vm.confirmWrite()
                assertContentEquals(afterFirst, draft.binFile.readBytes(), "A repeat write changes no draft bytes")
                assertTrue(batch.none { (definition, _) -> definition.tableName in setOf("KFMIOP", "KFMIRL") })
                assertEquals(if (batch.isEmpty()) null else BinWriteOutcome.Success, second)
            }
            repeat
        }
    }

    @Test
    fun `Torque and Timing has the same KFZW switch edit after KRKTE writes`() = compare {
        val vm = viewModel<KfzwViewModel>()
        vm.setForceMultiSwitch(true)
        vm.addSwitchMap(assertNotNull(session.calibration.findMap(CalibrationMapSlot.KFZW)).first)
        vm.updateSwitchTargetMaxLoad("155")
        val original = assertNotNull(vm.uiState.value.activeSwitchOutput)
        val edit = changed(original, amount = 0.75)
        vm.updateSwitchCalculated(edit)
        observe(edit.zAxis[0][0]) { vm.uiState.value.activeSwitchOutput?.zAxis?.get(0)?.get(0) }
    }

    @Test
    fun `Boost Control has the same wastegate map edit after KRKTE writes`() = compare {
        val vm = viewModel<LdrpidViewModel>()
        val edit = changed(assertNotNull(vm.uiState.value.kfldrlPair).second)
        vm.editKfldrl(edit)
        observe(edit) { vm.uiState.value.editedKfldrl }
    }

    @Test
    fun `PID Gains has the same gain edit after KRKTE writes`() = compare {
        selectNamedMap(CalibrationMapSlot.KFLDRQ2, "KFLDRQ2")
        val vm = viewModel<PidGainsViewModel>()
        vm.chooseGain("KFLDRQ2")
        val edit = changed(assertNotNull(vm.uiState.value.maps["KFLDRQ2"]).second)
        vm.edit("KFLDRQ2", edit)
        observe(edit) { vm.uiState.value.edited["KFLDRQ2"] }
    }

    @Test
    fun `Protection has the same active map edit after KRKTE writes`() = compare {
        val vm = viewModel<Me7ProtectionViewModel>()
        val edit = changed(assertNotNull(vm.uiState.value.protectionEditor.activePair).second)
        vm.updateEditedMap(isFuelingGroup = false, edit)
        observe(edit) { vm.uiState.value.protectionEditor.editedMap }
    }

    @Test
    fun `Throttle Handoff has the same KFVPDKSD edit after KRKTE writes`() = compare {
        val vm = viewModel<KfvpdksdViewModel>()
        vm.loadLogFiles(ThrottleW10.ME7_LOGS.map(::File), "Base boost")
        val state = vm.uiState.await { it.outputMap != null }
        val edit = changed(assertNotNull(state.outputMap))
        vm.editCalculatedMap(edit)
        observe(edit) { vm.uiState.value.outputMap }
    }

    @Test
    fun `Alpha N has the same WDKUGDN proposal after the first draft write`() = compare {
        assignStockVeMaps()
        selectNamedMap(CalibrationMapSlot.WDKUGDN, "WDKUGDN")
        selectNamedMap(CalibrationMapSlot.KFWDKMSN, "KFWDKMSN")
        val vm = viewModel<WdkugdnViewModel>()
        val proposal = assertNotNull(vm.uiState.value.outputMap)
        val read: () -> Map3d = {
            assertEquals(proposal, vm.uiState.value.outputMap)
            proposal
        }
        read
    }

    @Test
    fun `MAF has the same open-loop MLHFM edit after KRKTE writes`() = compare {
        val vm = viewModel<MafViewModel>()
        vm.onLogsChanged("me7", listOf(pickedLog(File(ClosedOpenLoopW8.OPEN_LOG))), "Open loop")
        vm.onAfrLogsChanged("afr", listOf(File(ClosedOpenLoopW8.AFR_LOG)))
        val state = vm.uiState.await { !it.readingLogs && !it.calculating && it.correction?.open != null }
        val edit = changed(assertNotNull(state.effectiveMlhfm))
        vm.editMlhfm(edit)
        observe(edit) { vm.uiState.value.editedMlhfm }
    }

    @Test
    fun `MAF has the same closed-loop MLHFM edit after KRKTE writes`() = compare {
        val vm = viewModel<MafViewModel>()
        vm.onLogsChanged("me7", listOf(pickedLog(File(ClosedOpenLoopW8.ME7_LOG))), "Fuel trims")
        val state = vm.uiState.await { !it.readingLogs && !it.calculating && it.correction?.closed != null }
        val edit = changed(assertNotNull(state.effectiveMlhfm))
        vm.editMlhfm(edit)
        observe(edit) { vm.uiState.value.editedMlhfm }
    }

    @Test
    @RequiresPrivateTestData
    fun `Fuel Trim has the same table selection after the Port Injector writes`() =
        compare(family = EcuPlatform.MED17, write = Editor::writePortInjector) {
            val vm = viewModel<FuelTrimViewModel>()
            fun sync() = vm.syncToolContext(
                carId = context.carId, logSignature = null, logFiles = emptyList(), logRevisions = emptySet(),
                hasLogs = false, writeTarget = session.binWriter.resolveWriteTarget(),
            )
            sync()
            vm.selectMapSwitches(setOf(2, 5))
            val selected = vm.uiState.await { it.selectedSwitches == setOf(2, 5) }.selectedTables
            assertEquals(12, selected.size)
            observe(selected) {
                sync()
                vm.uiState.value.selectedTables
            }
        }

    @Test
    @RequiresPrivateTestData
    fun `Pressure Sensors keeps a typed value after the Port Injector writes`() =
        compare(family = EcuPlatform.MED17, write = Editor::writePortInjector) {
            val vm = viewModel<PressureSensorsViewModel>()
            vm.state.await { !it.loading && it.definition?.issue == null && it.definition != null }
            val key = PressureSensorKey(PressureSensorPosition.Manifold, PressureSensorConstant.Offset)
            vm.type(key, "-90")
            observe("-90") {
                val target = session.binWriter.resolveWriteTarget()
                vm.state.await { !it.loading && !it.busy && it.target == target }.typed[key]
            }
        }

    @Test
    fun `Boost Request keeps its typed limits after KRKTE writes`() = compare {
        val vm = viewModel<PlsolViewModel>()
        vm.enterKnockLoad(listOf(MapCellCommit(0, 7, 120.0)))
        vm.enterCeiling(listOf(MapCellCommit(1, 2, 2.0)))
        val typed = {
            val request = vm.uiState.await { it.request?.reading == false }.request!!
            request.writes.map { (definition, map) -> definition.tableName to map.zAxis.map { it.toList() } }
        }
        val before = typed()
        assertEquals(setOf("LDRXNZK", "KFLDHBN"), before.map { it.first }.toSet())
        observe(before, typed)
    }

    @Test
    @RequiresPrivateTestData
    fun `Boost Request keeps its DS1 limits, ceiling and switches after the Port Injector writes`() =
        compare(EcuPlatform.MED17, Editor::writePortInjector) {
            val vm = viewModel<PlsolViewModel>()
            vm.selectMapSwitch(3)
            vm.setAllMapSwitches(true)
            // A number under what the file asks, so no limit is lifted, and a cell of the limit by hand.
            vm.enterBoostFill("1500")
            vm.enterSwitchBoost(listOf(MapCellCommit(1, 2, 1.4)))
            vm.enterCeilingPressure("3125")
            val typed = {
                val request = vm.uiState.await { it.request?.reading == false }.request!!
                val view = request.ds1!!
                listOf(
                    view.mapSwitch, view.allSwitches, view.ceilingText,
                    request.writes.map { (definition, map) -> definition.tableName to map.zAxis.map { it.toList() } },
                )
            }
            val before = typed()
            // Ten switches, two fuels, one boost limit each, and the ceiling.
            assertEquals(21, (before[3] as List<*>).size)
            observe(before, typed)
        }

    private fun <T> observe(before: T, read: () -> T): () -> T {
        assertEquals(before, read(), "The editor contains the typed input before the unrelated write")
        return read
    }

    private fun changed(base: Map3d, amount: Double = 0.125): Map3d =
        Map3d(base).also { it.zAxis[0][0] += amount }

    private fun compare(
        family: EcuPlatform = EcuPlatform.ME7,
        write: Editor.() -> BinWriteOutcome? = Editor::writeKrkte,
        edit: Editor.() -> (() -> Any?),
    ) {
        val normal = runEdit(family, openDraft = true, write, edit)
        val first = runEdit(family, openDraft = false, write, edit)
        assertEquals(normal, first, "The first write leaves the same editor state as an ordinary draft write")
    }

    private fun runEdit(
        family: EcuPlatform,
        openDraft: Boolean,
        write: Editor.() -> BinWriteOutcome?,
        edit: Editor.() -> (() -> Any?),
    ): Any? {
        val dir = File(root, if (openDraft) "ordinary" else "first").apply { mkdirs() }
        val med17 = family == EcuPlatform.MED17
        val sourceBin = if (med17) PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            else File("example/me7/bin/8D0907551M-0002.bin")
        val sourceXdf = if (med17) PrivateTestData.file("example/med17/404E/404E_normal.xdf")
            else File("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = sourceBin.copyTo(File(dir, "picked.bin"))
        val xdf = sourceXdf.copyTo(File(dir, "definition.xdf"))
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            val opened = fixture.openCar(family = family, bin = bin, xdf = xdf, openDraft = openDraft)
            if (!openDraft) fixture.controller.openRevision(0)
            val source = if (openDraft) requireNotNull(opened.draft).binFile else requireNotNull(opened.r0Bin)
            fixture.awaitCalibrationState { it.mapSource == source && it.tables.isNotEmpty() }
            fixture.applyBundledProfile(if (med17) "/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json" else "/profiles/MBox.mxtprofile.json")
            val context = CarContext.forCar(requireNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, dir.name)
            Editor(scope, context).use { editor ->
                val gateway = editor.session.binWriter
                editor.session.calibration.state.await { it.mapSource == source && it.tables.isNotEmpty() }
                if (openDraft) {
                    assertIs<WriteTarget.ToDraft>(gateway.resolveWriteTarget())
                } else {
                    assertNull(fixture.drafts.draftOf(DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))))
                }
                val observe = editor.edit()
                val commits = gateway.commitCount.value
                assertEquals(BinWriteOutcome.Success, editor.write())
                assertEquals(commits + 1, gateway.commitCount.value)
                val draft = assertIs<WriteTarget.ToDraft>(gateway.resolveWriteTarget()).draft
                assertEquals(1, draft.number)
                assertEquals(0, draft.parent)
                editor.session.calibration.state.await { it.mapSource == draft.binFile && !it.isRereadPending }
                return observe()
            }
        }
    }

    private class Editor(val scope: Scope, val context: CarContext) : Closeable {
        val session = scope.get<CarSession> { parametersOf(context) }
        val torqueTiming by lazy { viewModel<TorqueTimingViewModel>() }
        private val models = mutableListOf<Closeable>()

        inline fun <reified T : Closeable> viewModel(): T = scope.get<T> { parametersOf(context) }.also(models::add)

        fun assignStockVeMaps() {
            selectNamedMap(CalibrationMapSlot.KFURL, "KFURL", excludeDescription = "2x value")
            selectNamedMap(CalibrationMapSlot.KFPRG, "KFPRG", excludeDescription = "1/2 value")
        }

        fun selectNamedMap(slot: CalibrationMapSlot, name: String, excludeDescription: String? = null) {
            val definition = session.calibration.state.value.tables.map { it.first }.first {
                it.tableName == name && (excludeDescription == null || excludeDescription !in it.tableDescription)
            }
            session.calibration.selectMap(slot, definition)
        }

        fun writeKrkte(): BinWriteOutcome? {
            val vm = viewModel<KrkteViewModel>()
            vm.updateFuelInjectorSize("550")
            vm.requestSingleWrite()
            return vm.confirmWrite()
        }

        fun writeTemin(): BinWriteOutcome? {
            val vm = viewModel<FuelingViewModel>()
            vm.updateTargetTeminText("0.55")
            vm.requestTeminWrite()
            return vm.confirmWrite()
        }

        fun writeKfmiop(): BinWriteOutcome? {
            torqueTiming.requestWrite()
            val maps = assertNotNull(torqueTiming.uiState.value.pendingWrite).plan.buildBatch().map { it.first.tableName }
            assertTrue(maps.containsAll(listOf("KFMIOP", "KFMIRL")), "The first write contains both torque maps: $maps")
            return torqueTiming.confirmWrite()
        }

        fun prepareKfmiop(): TorqueTimingViewModel = torqueTiming.apply {
            updateDesiredMaxMapPressure("3500")
            updateDesiredMaxBoostPressure("1800")
            assertTrue(uiState.value.batchSummary.canWrite)
        }

        fun writePortInjector(): BinWriteOutcome {
            val vm = viewModel<DualInjectionViewModel>()
            vm.updatePortFlowRate("440")
            return vm.writePortInjector()
        }

        override fun close() {
            models.asReversed().forEach(Closeable::close)
            scope.close()
        }
    }

    private fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T =
        runBlocking { withTimeout(8_000) { first(predicate) } }
}
