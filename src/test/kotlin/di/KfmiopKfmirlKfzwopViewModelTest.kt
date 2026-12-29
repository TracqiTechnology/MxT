package di

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.KfmiopSettings
import domain.session.CarSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfzwop.KfzwopViewModel
import java.io.File
import java.time.Instant
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure fake-backed ViewModel tests covering the full KFMIOP ↔ KFMIRL ↔ KFZWOP calibration
 * triad across [FakeCalibrationRepository], [FakeSharedAxisWorkspace], [FakeBinWriteGateway],
 * [FakeCarSettingsRepository], and [FakeLogSessionRepository].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KfmiopKfmirlKfzwopViewModelTest {

    private fun syntheticKfmiop(
        xAddr: Int = 0x1000,
        yAddr: Int = 0x2000,
        zAddr: Int = 0x3000
    ): Pair<TableDefinition, Map3d> {
        val xLoad = arrayOf(20.0, 60.0, 100.0, 150.0, 190.0)
        val yRpm = arrayOf(1000.0, 2500.0, 4500.0, 6500.0)
        val zTorque = Array(yRpm.size) { r ->
            Array(xLoad.size) { c -> 10.0 + c * 18.0 + r * 1.5 }
        }
        val def = fakeTableDef(
            name = "KFMIOP",
            description = "Optimal engine torque",
            unit = "%",
            rows = yRpm.size,
            cols = xLoad.size,
            xAddress = xAddr,
            yAddress = yAddr,
            zAddress = zAddr,
            xUnit = "%",
            yUnit = "1/min"
        )
        return def to Map3d(xLoad, yRpm, zTorque)
    }

    private fun syntheticKfmirl(
        yRpm: Array<Double> = arrayOf(1000.0, 2500.0, 4500.0, 6800.0),
        xAddr: Int = 0x4000,
        yAddr: Int = 0x4100,
        zAddr: Int = 0x4200
    ): Pair<TableDefinition, Map3d> {
        val xTorque = arrayOf(10.0, 30.0, 50.0, 70.0, 88.0)
        val zLoad = Array(yRpm.size) { r ->
            Array(xTorque.size) { c -> 20.0 + c * 40.0 + r * 2.0 }
        }
        val def = fakeTableDef(
            name = "KFMIRL",
            description = "Target filling",
            unit = "%",
            rows = yRpm.size,
            cols = xTorque.size,
            xAddress = xAddr,
            yAddress = yAddr,
            zAddress = zAddr,
            xUnit = "%",
            yUnit = "1/min"
        )
        return def to Map3d(xTorque, yRpm, zLoad)
    }

    private fun syntheticKfzwop(
        name: String = "KFZWOP",
        description: String = "Optimal ignition angle",
        xLoad: Array<Double> = arrayOf(20.0, 60.0, 100.0, 150.0, 190.0),
        yRpm: Array<Double> = arrayOf(1000.0, 2500.0, 4500.0, 6500.0),
        xAddr: Int = 0x1000, // shares KFMIOP X-axis storage by default!
        yAddr: Int = 0x2000, // shares KFMIOP Y-axis storage by default!
        zAddr: Int = 0x5000
    ): Pair<TableDefinition, Map3d> {
        val zIgn = Array(yRpm.size) { r ->
            Array(xLoad.size) { c -> 38.0 - c * 4.0 + r * 1.5 }
        }
        val def = fakeTableDef(
            name = name,
            description = description,
            unit = "deg",
            rows = yRpm.size,
            cols = xLoad.size,
            xAddress = xAddr,
            yAddress = yAddr,
            zAddress = zAddr,
            xUnit = "%",
            yUnit = "1/min"
        )
        return def to Map3d(xLoad, yRpm, zIgn)
    }

    /** The torque page of an ME7 with [syntheticKfmiop] and [syntheticKfmirl], whose top rpm differ: 6500 and 6800. */
    private fun torquePage(tmp: File, check: (ui.screens.torquetiming.TorqueTimingViewModel, FakeCalibrationRepository, FakeBinWriteGateway) -> Unit) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(64)) }
        val kfmiop = syntheticKfmiop()
        val kfmirl = syntheticKfmirl()
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = listOf(kfmiop, kfmirl), tableDefinitions = listOf(kfmiop.first, kfmirl.first), binFile = bin, mapSource = bin)
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop)
        cal.assignSlot(CalibrationMapSlot.KFMIRL, kfmirl)
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft(carId = "car-1", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH)))
        val settings = FakeCarSettingsRepository()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings, FakeSharedAxisWorkspace()))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "torque-page")
            val ttVm = scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { parametersOf(ctx) }
            ttVm.updateDesiredMaxMapPressure("3000")
            ttVm.updateDesiredMaxBoostPressure("2500")
            check(ttVm, cal, writer)
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    private fun FakeBinWriteGateway.names() = writtenBatches.last().second.map { it.first.tableName }

    @Test
    fun `one write puts KFMIOP and the KFMIRL that is its inverse in the file`(@TempDir tmp: File) = torquePage(tmp) { ttVm, _, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        assertEquals(listOf("KFMIOP", "KFMIRL"), vm.uiState.value.writtenMaps)
        ttVm.requestWrite()
        val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
        assertEquals("Write 2 maps to Rev. 1?", pending.title)
        assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
        assertEquals(1, writer.writtenBatches.size)
        assertEquals(listOf("KFMIOP", "KFMIRL"), writer.names())
        val (iop, irl) = writer.writtenBatches.single().second.map { it.second }
        assertInverse(iop, irl)
    }

    /** At 1000 rpm, 50 % torque: the load where the KFMIOP that was written gives 50 %, by linear interpolation. */
    private fun assertInverse(iop: Map3d, irl: Map3d) {
        val torque = iop.zAxis[0]
        val c = torque.indices.last { torque[it] <= 50.0 }
        val load = iop.xAxis[c] + (50.0 - torque[c]) / (torque[c + 1] - torque[c]) * (iop.xAxis[c + 1] - iop.xAxis[c])
        assertEquals(load, irl.zAxis[0][2], 1e-6)
    }

    @Test
    fun `KFMIRL follows a KFMIOP that changed in the file after the write`(@TempDir tmp: File) = torquePage(tmp) { ttVm, cal, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        fun write(): List<Map3d> {
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            return writer.writtenBatches.last().second.map { it.second }
        }
        val (iop, irl) = write()
        val definition = cal.findMap(CalibrationMapSlot.KFMIOP)!!.first
        cal.assignSlot(CalibrationMapSlot.KFMIOP, definition to Map3d(iop))
        assertEquals(irl, vm.uiState.value.kfmirl.output, "reading the write back changes nothing")

        // Another page, or another program, changes the torque at 1000 rpm around 50 %.
        cal.assignSlot(CalibrationMapSlot.KFMIOP, definition to Map3d(iop).also { it.zAxis[0][2] = it.zAxis[0][2] - 5.0 })
        ttVm.updateDesiredMaxMapPressure("3000")
        ttVm.updateDesiredMaxBoostPressure("2500")
        // KFMIOP already is what that target gives, so it stays out of the write: KFMIRL alone follows it.
        val inverse = write().single()
        assertInverse(cal.findMap(CalibrationMapSlot.KFMIOP)!!.second, inverse)
    }

    @Test
    fun `KFMIRL takes KFMIOP's rpm axis when that is edited, and keeps its own otherwise`(@TempDir tmp: File) = torquePage(tmp) { ttVm, _, _ ->
        val vm = assertNotNull(ttVm.kfmiop)
        val stock = arrayOf(1000.0, 2500.0, 4500.0, 6800.0)
        assertContentEquals(stock, vm.uiState.value.kfmirl.output!!.yAxis, "new targets alone leave the 6800 rpm row")
        val edited = arrayOf(1000.0, 3000.0, 6000.0, 9000.0)
        vm.updateEditedYAxis(arrayOf(edited))
        assertContentEquals(edited, vm.uiState.value.kfmirl.output!!.yAxis)
        assertNull(vm.uiState.value.kfmirl.ownRpmAxis, "the axis is KFMIOP's: there is nothing to offer it back")
        val own = arrayOf(1000.0, 3000.0, 6000.0, 8000.0)
        vm.updateKfmirlRpmAxis(arrayOf(own))
        assertContentEquals(own, vm.uiState.value.kfmirl.ownRpmAxis)
        vm.applySyncYAxis(own)
        assertContentEquals(own, vm.uiState.value.kfmiopWrite!!.second.yAxis)
        assertNull(vm.uiState.value.kfmirl.ownRpmAxis)
    }

    @Test
    fun `a load request set by hand is written, and goes when KFMIOP changes or on reset`(@TempDir tmp: File) = torquePage(tmp) { ttVm, _, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        fun set(load: Double) = vm.updateKfmirlLoads(Map3d(vm.uiState.value.kfmirl.output!!).also { it.zAxis[1][3] = load })
        val before = Map3d(vm.uiState.value.kfmirl.output!!)
        val calculated = before.zAxis[1][3]
        set(123.0)
        assertEquals(before.also { it.zAxis[1][3] = 123.0 }, vm.uiState.value.kfmirl.output, "that cell and no other")
        assertTrue(vm.uiState.value.kfmirl.isEdited)
        ttVm.requestWrite()
        assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
        assertEquals(123.0, writer.writtenBatches.last().second[1].second.zAxis[1][3])
        assertEquals(123.0, vm.uiState.value.kfmirl.output!!.zAxis[1][3], "the write leaves it")

        vm.resetKfmirlLoads()
        assertEquals(calculated, vm.uiState.value.kfmirl.output!!.zAxis[1][3])
        set(124.0)
        ttVm.updateDesiredMaxBoostPressure("2300")
        assertFalse(vm.uiState.value.kfmirl.isEdited, "it was set on another torque scale")
    }

    @Test
    fun `a load request that is not written yet stays when another program changes KFMIRL in the file`(@TempDir tmp: File) = torquePage(tmp) { ttVm, cal, _ ->
        val vm = assertNotNull(ttVm.kfmiop)
        val calculated = Map3d(vm.uiState.value.kfmirl.output!!)
        vm.updateKfmirlLoads(Map3d(calculated).also { it.zAxis[1][3] = 123.0 })
        val (definition, file) = cal.findMap(CalibrationMapSlot.KFMIRL)!!
        cal.assignSlot(CalibrationMapSlot.KFMIRL, definition to Map3d(file).also { it.zAxis[2][2] += 7.0 })
        assertEquals(calculated.also { it.zAxis[1][3] = 123.0 }, vm.uiState.value.kfmirl.output, "the inverse of KFMIOP and the typed cell")
        assertTrue(vm.uiState.value.kfmirl.isEdited)
    }

    @Test
    fun `a load request set by hand stays at its rpm when KFMIRL's rpm axis moves`(@TempDir tmp: File) = torquePage(tmp) { ttVm, _, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        fun move() = vm.updateKfmirlRpmAxis(arrayOf(arrayOf(1000.0, 2000.0, 2500.0, 6800.0)))
        val at2500 = vm.uiState.value.kfmirl.output!!.zAxis[1][3]
        move()
        val at2000 = vm.uiState.value.kfmirl.output!!.zAxis[1][3]
        vm.updateKfmirlRpmAxis(arrayOf(arrayOf(1000.0, 2500.0, 4500.0, 6800.0)))
        vm.updateKfmirlLoads(Map3d(vm.uiState.value.kfmirl.output!!).also { it.zAxis[1][3] = at2500 + 15.0 })
        move()
        val output = vm.uiState.value.kfmirl.output!!
        assertEquals(at2500 + 15.0, output.zAxis[2][3], 1e-9, "2500 rpm is the third row now")
        assertEquals(at2000 + 10.0, output.zAxis[1][3], 1e-9, "2000 rpm is two thirds of the way from 1000 to 2500")
        ttVm.requestWrite()
        assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
        assertEquals(at2500 + 15.0, writer.writtenBatches.last().second[1].second.zAxis[2][3], 1e-9)
    }

    /** Where KFMIOP is a single value, the 150 % the loads are limited to, KFMIRL is a map of its own. */
    private fun scalarPage(tmp: File, check: (ui.screens.torquetiming.TorqueTimingViewModel, FakeCalibrationRepository, FakeBinWriteGateway) -> Unit) = torquePage(tmp) { ttVm, cal, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        val ceiling = fakeTableDef("KFMIOP", "Scalar", "%", rows = 1, cols = 1, zAddress = 0x3000)
        cal.assignSlot(CalibrationMapSlot.KFMIOP, ceiling to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(150.0))))
        assertTrue(vm.uiState.value.isScalar)
        check(ttVm, cal, writer)
    }

    @Test
    fun `a load request typed beside a single-value KFMIOP changes that cell alone`(@TempDir tmp: File) = scalarPage(tmp) { ttVm, cal, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        val (definition, file) = cal.findMap(CalibrationMapSlot.KFMIRL)!!
        vm.updateKfmirlLoads(Map3d(vm.uiState.value.kfmirl.output!!).also { it.zAxis[0][0] = 25.0 })
        val expected = Map3d(file).also { it.zAxis[0][0] = 25.0 }
        assertEquals(expected, vm.uiState.value.kfmirl.output)
        ttVm.requestWrite()
        assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
        assertEquals(listOf("KFMIRL"), writer.names())
        assertEquals(expected, writer.writtenBatches.last().second.single().second)
        cal.assignSlot(CalibrationMapSlot.KFMIRL, definition to Map3d(expected))
        assertEquals(expected, vm.uiState.value.kfmirl.output, "read back, it is the file's")
        assertFalse(vm.uiState.value.kfmirl.isEdited)
    }

    @Test
    fun `the loads beside a single-value KFMIOP are scaled once`(@TempDir tmp: File) = scalarPage(tmp) { ttVm, cal, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        val (definition, file) = cal.findMap(CalibrationMapSlot.KFMIRL)!!
        vm.updateKfmirlLoads(Map3d(vm.uiState.value.kfmirl.output!!).also { it.zAxis[0][0] = 25.0 })
        vm.setKfmirlScaleLoadZValues(true)
        vm.updateKfmirlTargetMaxLoad("279")
        // The file's highest load is 20 + 4 x 40 + 3 x 2 = 186 %: every load is multiplied by 279 / 186 = 1.5.
        val scaled = file.zAxis.map { row -> row.map { it * 1.5 } }
        for ((r, row) in scaled.withIndex()) for ((c, load) in row.withIndex()) assertEquals(load, vm.uiState.value.kfmirl.output!!.zAxis[r][c], 1e-9, "$r, $c")
        ttVm.requestWrite()
        assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
        val written = writer.writtenBatches.last().second.single().second
        cal.assignSlot(CalibrationMapSlot.KFMIRL, definition to Map3d(written))
        assertEquals(written, vm.uiState.value.kfmirl.output, "read back, nothing is scaled again")
    }

    @Test
    fun `a load request set by hand goes with the file it was set on`(@TempDir tmp: File) = torquePage(tmp) { ttVm, cal, _ ->
        val vm = assertNotNull(ttVm.kfmiop)
        vm.updateKfmirlLoads(Map3d(vm.uiState.value.kfmirl.output!!).also { it.zAxis[1][3] = 123.0 })
        val other = File(tmp, "r2.bin").apply { writeBytes(ByteArray(64)) }
        cal.updateState { it.copy(binFile = other, mapSource = other) }
        assertFalse(vm.uiState.value.kfmirl.isEdited)
    }

    @Test
    fun `keeping KFMIOP writes KFMIRL alone, from the KFMIOP in the file`(@TempDir tmp: File) = torquePage(tmp) { ttVm, _, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        ttVm.updateDesiredMaxBoostPressure("not a number")
        assertFalse(vm.uiState.value.canWrite)
        ttVm.setKeepKfmiop(true)
        assertEquals(listOf("KFMIRL"), vm.uiState.value.writtenMaps)
        // The file's 1000 rpm row is 10 + 18 per column over 20, 60, 100 %: 50 % torque is 100 + 4 / 18 x 50 = 111.11 % load.
        assertEquals(100.0 + 4.0 / 18.0 * 50.0, vm.uiState.value.kfmirl.output!!.zAxis[0][2], 1e-9)
        ttVm.requestWrite()
        assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
        assertEquals(listOf("KFMIRL"), writer.names())
        ttVm.setKeepKfmiop(false)
        assertEquals(listOf("KFMIOP", "KFMIRL"), vm.uiState.value.writtenMaps)
    }

    @Test
    fun `without a KFMIRL the page writes KFMIOP alone`(@TempDir tmp: File) = torquePage(tmp) { ttVm, cal, writer ->
        val vm = assertNotNull(ttVm.kfmiop)
        cal.assignSlot(CalibrationMapSlot.KFMIRL, null)
        assertEquals(listOf("KFMIOP"), vm.uiState.value.writtenMaps)
        ttVm.requestWrite()
        assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
        assertEquals(listOf("KFMIOP"), writer.names())
    }

    @Test
    fun `KFMIOP MED17 MDNORM auto-fit writes atomic 2-table batch and cancels envelope load on CarScope close`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "med17.bin").apply { writeBytes(ByteArray(64)) }
        val kfmiop = syntheticKfmiop()
        val mdnormDef = fakeTableDef(
            name = "MDNORM",
            description = "Max torque normalization MDNORM",
            unit = "Nm",
            rows = 1,
            cols = 1,
            xAddress = 0,
            yAddress = 0,
            zAddress = 0x6000
        )
        val mdnorm = mdnormDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(600.0)))

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiop, mdnorm),
                tableDefinitions = listOf(kfmiop.first, mdnorm.first),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop)

        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s6", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val settings = FakeCarSettingsRepository(
            initialKfmiop = KfmiopSettings(maxMapPressure = 3000.0, maxBoostPressure = 3600.0)
        )
        val gate = CompletableDeferred<Unit>()
        val logsRepo = FakeLogSessionRepository().apply {
            suspendGate = gate
            nextKfmiopEnvelope = Kfmiop.LoggedEnvelopeSummary(
                wotSampleCount = 120,
                peakLoadPercent = 320.0,
                p95LoadPercent = 310.0,
                peakBoostMbarAbs = 3400.0,
                peakRpm = 6800.0,
                meanFupsrls = 0.112,
                meanPbrintsMbar = 45.0,
                currentLoadCeiling = 190.0,
                currentRpmCeiling = 6500.0,
                exceedsCurrentLoadCeiling = true,
                exceedsCurrentRpmCeiling = false
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "med17-mdnorm")
            val ttVm = scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { parametersOf(ctx) }
            val vm = assertNotNull(ttVm.kfmiop)
            ttVm.updateDesiredMaxMapPressure("3000")
            ttVm.updateDesiredMaxBoostPressure("3600")

            assertTrue(vm.uiState.value.supportsMdnormScaling)
            assertEquals(600.0, vm.uiState.value.currentMdnormNm)
            assertTrue(vm.uiState.value.needsHigherMdnorm, "High boost target should exceed 100% torque and request higher MDNORM")

            // Auto-fit MDNORM brings torque back inside encodable range and writes atomically
            ttVm.autoFitMdnorm()
            assertTrue(vm.uiState.value.mdnormChanged)
            assertNull(vm.uiState.value.torqueRefusal)
            assertTrue(vm.uiState.value.canWrite)

            ttVm.requestWrite()
            val pending = ttVm.uiState.value.pendingWrite
            assertNotNull(pending)
            assertTrue(pending.baseText.contains("MDNORM"))
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val batchNames = writer.writtenBatches.single().second.map { it.first.tableName }
            assertEquals(listOf("KFMIOP", "MDNORM"), batchNames)
            ttVm.updateDesiredMaxMapPressure("3000")
            ttVm.updateDesiredMaxBoostPressure("3600")
            ttVm.autoFitMdnorm()
            ttVm.setKeepKfmiop(true)
            assertFalse(vm.uiState.value.mdnormChanged, "MDNORM is the scale KFMIOP is in: it stays with it")
            ttVm.setKeepKfmiop(false)
            assertTrue(vm.uiState.value.mdnormChanged)

            // Start async MED17 log envelope summary and close CarScope mid-flight -> must cancel cleanly
            vm.syncMed17Logs("rev0:ds1", listOf(File(tmp, "ds1.csv")))
            testScheduler.runCurrent()
            assertEquals(1, logsRepo.envelopeCalls)
            scope.close()
            gate.complete(Unit)
            advanceUntilIdle()
            assertNull(vm.uiState.value.loggedEnvelope, "Cancelled envelope load must not emit after CarScope close")
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFZWOP enforces KFMIOP-first order guard, MED17 4-mode variants, and paste dimension validation`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "me7.bin").apply { writeBytes(ByteArray(64)) }
        val kfmiop = syntheticKfmiop(xAddr = 0x1000, yAddr = 0x2000, zAddr = 0x3000)
        val kfzwop = syntheticKfzwop(xAddr = 0x1000, yAddr = 0x2000, zAddr = 0x5000)

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiop, kfzwop),
                tableDefinitions = listOf(kfmiop.first, kfzwop.first),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop)
        cal.assignSlot(CalibrationMapSlot.KFZWOP, kfzwop)

        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val workspace = FakeSharedAxisWorkspace()

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, sharedAxes = workspace))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "zwop-order")
            val ttVm = scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { parametersOf(ctx) }
            val vm = assertNotNull(ttVm.kfzwop)

            // Paste wrong dimensions -> returns clear error without mutating map
            val wrongSize = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0)))
            val pasteErr = vm.pasteMap(wrongSize)
            assertNotNull(pasteErr)
            assertTrue(pasteErr.contains("2×2"))

            // Under the unified Torque & Timing rule, editing the shared axis resamples KFMIOP in the same single batch
            // (no "Write KFMIOP first" dead-end).
            val newLoadAxis = arrayOf(20.0, 75.0, 130.0, 190.0, 250.0)
            vm.applySyncXAxis(newLoadAxis)
            assertContentEquals(newLoadAxis, vm.uiState.value.editedXAxis[0])

            ttVm.requestWrite()
            val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
            // The hand edit is KFZWOP's: KFMIOP is resampled with it, in the one batch.
            assertEquals(1, pending.plan.buildBatch().count { it.first.tableName == "KFMIOP" })
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(1, writer.writtenBatches.size)
            val batchMaps = writer.writtenBatches.single().second.associate { it.first.tableName to it.second }
            assertContentEquals(newLoadAxis, batchMaps.getValue("KFZWOP").xAxis)
            assertContentEquals(newLoadAxis, batchMaps.getValue("KFMIOP").xAxis)

            ttVm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFZWOP on MED17 discovers 4 mode variants and disables load-axis stretch across different lengths`() = runTest {
        val native = syntheticKfzwop("Opt model ref ignition", "TrqMod_agOpt_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5000)
        val gdi = syntheticKfzwop("Opt model ref ignition BDE op", "TrqMod_agOptGDI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5200)
        val pfi = syntheticKfzwop("Opt model ref ignition SRE op", "TrqMod_agOptPFI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5400)
        val gdiPfi = syntheticKfzwop("Opt model ref ignition BDE must be able to SRE", "TrqMod_agOptGDIPFI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5600)

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(native, gdi, pfi, gdiPfi),
                tableDefinitions = listOf(native.first, gdi.first, pfi.first, gdiPfi.first)
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFZWOP, native)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "zwop-med17")
            val vm = scope.get<KfzwopViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.hasDualInjectionVariants)
            assertFalse(vm.uiState.value.stretchLoadAxis)
            assertEquals(4, vm.uiState.value.med17Variants.count { it.second != null })

            // Switching variant chip updates selected map via CalibrationRepository.selectMap
            vm.selectKfzwopMap(pfi.first)
            advanceUntilIdle()
            assertEquals("Opt model ref ignition SRE op", vm.uiState.value.kfzwopMapName)

            // Different-length KFMIOP load axis must NOT stretch MED17's shared SRLOPUW axis
            val beforeX = vm.uiState.value.editedXAxis[0].copyOf()
            vm.applySyncXAxis(arrayOf(20.0, 60.0, 100.0, 150.0, 220.0, 300.0))
            assertContentEquals(beforeX, vm.uiState.value.editedXAxis[0])

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFMIOP projects post-write BIN re-read synchronously without waiting for default dispatcher`() = runTest {
        val kfmiopInitial = syntheticKfmiop()
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiopInitial),
                tableDefinitions = listOf(kfmiopInitial.first)
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiopInitial)

        // Paused StandardTestDispatcher guarantees that any StateFlow collector resuming on
        // session.dispatchers.default will NOT run until advanceUntilIdle().
        val pausedDispatcher = StandardTestDispatcher(testScheduler)
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(pausedDispatcher), cal))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "sync-reread")
            val vm = scope.get<KfmiopViewModel> { parametersOf(ctx) }
            assertEquals(10.0, vm.uiState.value.normalizedKfmiop?.zAxis?.get(0)?.get(0))

            // Simulate BinParser re-reading updated bytes after a BIN write
            val updatedZ = kfmiopInitial.second.zAxis.map { it.copyOf() }.toTypedArray()
            updatedZ[0][0] = 2.96
            val kfmiopAfterWrite = kfmiopInitial.first to Map3d(
                kfmiopInitial.second.xAxis,
                kfmiopInitial.second.yAxis,
                updatedZ
            )
            cal.updateState { it.copy(tables = listOf(kfmiopAfterWrite)) }
            cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiopAfterWrite)

            // Intentionally do NOT call advanceUntilIdle() — UI state must already match the
            // newly parsed BIN bytes synchronously on the emitter stack.
            assertEquals(
                2.96,
                vm.uiState.value.normalizedKfmiop?.zAxis?.get(0)?.get(0),
                "Post-write BIN re-read must project synchronously without a dispatcher-hop stale window"
            )

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFMIOP ViewModel allows 100 pct torque on truncated 16-bit XDF slope without MDNORM refusal`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "med17_trunc.bin").apply { writeBytes(ByteArray(64)) }
        val base = syntheticKfmiop()
        // Truncated 16-bit torque slope (e.g., MED9 1K090711S.xdf X*0.001525878906): zMax = 99.99847410471,
        // so 100.0% exceeds zMax by 100/65536 + 1.64e-8% (within single-count rounding slack, < 100/65536 + 1e-6).
        val truncZMax = 65535.0 * 0.001525878906
        val mdnormDef = fakeTableDef("MDNORM", "MDNORM", "Nm", 1, 1, 0, 0, 0x6000)
        val mdnorm = mdnormDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(600.0)))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(base, mdnorm),
                tableDefinitions = listOf(base.first, mdnorm.first),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, base)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s7", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        ).apply {
            encodableRangeResolver = { axis ->
                when (axis.unit) {
                    "%" -> 0.0..truncZMax
                    "Nm" -> 0.0..2550.0
                    else -> 0.0..65535.0
                }
            }
        }
        // maxMapPressure == maxBoostPressure -> Kfmiop peak cell hits exactly 100.0%
        val settings = FakeCarSettingsRepository(
            initialKfmiop = KfmiopSettings(maxMapPressure = 3000.0, maxBoostPressure = 3000.0)
        )
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "med17-trunc-slope")
            val vm = scope.get<KfmiopViewModel> { parametersOf(ctx) }
            vm.updateDesiredMaxMapPressure("3000")
            vm.updateDesiredMaxBoostPressure("3000")
            val state = vm.uiState.value
            assertNull(state.torqueRefusal, "100% torque on truncated 16-bit slope must not be refused: ${state.torqueRefusal}")
            assertFalse(state.needsHigherMdnorm, "100% torque on truncated 16-bit slope must not demand higher MDNORM")
            assertTrue(state.canWrite)
            assertNotNull(state.atMaximumNotice)
            val displayedPeak = state.finalOutputKfmiop!!.zAxis.flatMap { it.asList() }.max()
            assertEquals(100.0, displayedPeak, 1e-12, "Displayed KFMIOP must remain unclamped at 100.0%")
            val cappedPeak = state.writableKfmiop!!.zAxis.flatMap { it.asList() }.max()
            assertEquals(truncZMax, cappedPeak, 1e-12, "Writable map must cap 100% cell to truncZMax")

            // Genuine overflow just beyond 1 count (~1.33 counts above truncZMax: 3000.015/3000 -> 100.0005%,
            // strictly between 1 count + 1e-6 and 1.5 counts) must STILL refuse and request higher MDNORM
            vm.updateDesiredMaxBoostPressure("3000.015")
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.torqueRefusal)
            assertTrue(vm.uiState.value.needsHigherMdnorm)
            assertFalse(vm.uiState.value.canWrite)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    /**
     * A write publishes the new file on the thread that wrote it, while the coordinator takes the target back on the UI
     * thread. [rebuilding] stands for the first: it holds [pageLock] as a rebuild does, lets [takeBack] run into it, and
     * publishes the file.
     */
    private fun duringRebuild(pageLock: Any, takeBack: () -> Unit, rebuilding: () -> Unit) {
        val other = thread(start = false, block = takeBack)
        synchronized(pageLock) {
            other.start()
            val end = System.nanoTime() + 10_000_000_000L
            while (other.state != Thread.State.BLOCKED) {
                check(System.nanoTime() < end && other.isAlive) { "the take-back did not wait for the rebuild: ${other.state}" }
                Thread.onSpinWait()
            }
            rebuilding()
        }
        other.join()
    }

    @Test
    fun `a target taken back while KFZWOP's new file arrives keeps the new load axis`() = runTest {
        val kfzwop = syntheticKfzwop(xLoad = arrayOf(20.0, 35.0, 50.0, 65.0, 80.0))
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(kfzwop), tableDefinitions = listOf(kfzwop.first)))
        cal.assignSlot(CalibrationMapSlot.KFZWOP, kfzwop)
        val koinApp = MxTKoin.createApplication(listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal)))
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "zwop-takeback")
            val vm = scope.get<KfzwopViewModel> { parametersOf(ctx) }
            vm.applyTargetLoad(95.0)
            val written = kfzwop.first to Map3d(assertNotNull(vm.uiState.value.outputKfzwop))
            assertEquals(95.0, written.second.xAxis.last(), 1e-9)

            duringRebuild(scope.get<CarSession> { parametersOf(ctx) }.sharedAxes, takeBack = { vm.applyTargetLoad(null) }) { cal.assignSlot(CalibrationMapSlot.KFZWOP, written) }

            assertContentEquals(written.second.xAxis, assertNotNull(vm.uiState.value.outputKfzwop).xAxis)
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    /** #447 (1): pasting a map into one MED17 KFZWOP mode must survive switching to another mode and back. */
    @Test
    fun `KFZWOP on MED17 keeps a pasted map across mode switches and in med17ModeOutputs`() = runTest {
        val native = syntheticKfzwop("Opt model ref ignition", "TrqMod_agOpt_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5000)
        val gdi = syntheticKfzwop("Opt model ref ignition BDE op", "TrqMod_agOptGDI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5200)
        val pfi = syntheticKfzwop("Opt model ref ignition SRE op", "TrqMod_agOptPFI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5400)
        val gdiPfi = syntheticKfzwop("Opt model ref ignition BDE must be able to SRE", "TrqMod_agOptGDIPFI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5600)

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(native, gdi, pfi, gdiPfi),
                tableDefinitions = listOf(native.first, gdi.first, pfi.first, gdiPfi.first)
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFZWOP, native)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "zwop-med17-paste")
            val vm = scope.get<KfzwopViewModel> { parametersOf(ctx) }

            val pasted = Map3d(
                native.second.xAxis.copyOf(),
                native.second.yAxis.copyOf(),
                Array(native.second.zAxis.size) { Array(native.second.xAxis.size) { 21.75 } }
            )
            assertNull(vm.pasteMap(pasted), "paste into Native mode should succeed")
            assertEquals(21.75, vm.uiState.value.outputKfzwop!!.zAxis[0][0], 1e-9, "premise: pasted cell shown")

            // Switch to PFI (SRE) mode: Native's pasted map must remain in med17ModeOutputs.
            vm.selectKfzwopMap(pfi.first)
            advanceUntilIdle()
            val nativeWhileOnPfi = assertNotNull(vm.uiState.value.med17ModeOutputs["Native"]?.second)
            assertEquals(21.75, nativeWhileOnPfi.zAxis[0][0], 1e-9, "Native pasted map lost while viewing PFI mode")

            // Switch back to Native mode: pasted map must still be shown.
            vm.selectKfzwopMap(native.first)
            advanceUntilIdle()
            assertEquals(21.75, vm.uiState.value.outputKfzwop!!.zAxis[0][0], 1e-9, "pasted map lost after mode round-trip")

            // Reset clears the pasted map and does not come back after switching away and back.
            vm.resetShown()
            assertEquals(native.second.zAxis[0][0], vm.uiState.value.outputKfzwop!!.zAxis[0][0], 1e-9)
            vm.selectKfzwopMap(pfi.first)
            advanceUntilIdle()
            vm.selectKfzwopMap(native.first)
            advanceUntilIdle()
            assertEquals(native.second.zAxis[0][0], vm.uiState.value.outputKfzwop!!.zAxis[0][0], 1e-9, "reset must clear persisted mode paste")

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    /** #447 (2): a typed KFMIOP RPM axis must come back when Keep KFMIOP is ticked on and then off. */
    @Test
    fun `KFMIOP keeps a typed RPM axis when Keep KFMIOP is ticked on and off`() = runTest {
        val kfmiop = syntheticKfmiop()
        val kfmirl = syntheticKfmirl()
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiop, kfmirl),
                tableDefinitions = listOf(kfmiop.first, kfmirl.first)
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop)
        cal.assignSlot(CalibrationMapSlot.KFMIRL, kfmirl)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "iop-keep-y")
            val vm = scope.get<KfmiopViewModel> { parametersOf(ctx) }

            val stockRpm = kfmiop.second.yAxis.copyOf()
            val typedRpm = arrayOf(1000.0, 2750.0, 4750.0, 7000.0)
            vm.updateEditedYAxis(arrayOf(typedRpm.copyOf()))
            assertContentEquals(typedRpm, vm.uiState.value.editedYAxis[0], "premise: typed RPM axis held")
            assertContentEquals(typedRpm, vm.uiState.value.finalOutputKfmiop!!.yAxis, "premise: output rescaled to typed RPM")

            vm.setKeepKfmiop(true)
            assertContentEquals(stockRpm, vm.uiState.value.finalOutputKfmiop!!.yAxis, "while Keep is on, output uses file RPM axis")

            vm.setKeepKfmiop(false)
            assertContentEquals(typedRpm, vm.uiState.value.editedYAxis[0], "typed RPM axis must come back after Keep is unticked")
            assertContentEquals(typedRpm, vm.uiState.value.finalOutputKfmiop!!.yAxis, "output must rescale back to typed RPM axis")

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    /** #447: what is written for a pasted MED17 mode, and an axis typed or synced after the paste, hold on every mode. */
    @Test
    fun `KFZWOP on MED17 writes a pasted mode on the typed or synced axes whichever mode is on screen`() = runTest {
        val load = arrayOf(20.0, 60.0, 100.0, 140.0)
        val native = syntheticKfzwop("Opt model ref ignition", "TrqMod_agOpt_GM", xLoad = load, zAddr = 0x5000)
        val pfi = syntheticKfzwop("Opt model ref ignition SRE op", "TrqMod_agOptPFI_GM", xLoad = load, zAddr = 0x5400)
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = listOf(native, pfi), tableDefinitions = listOf(native.first, pfi.first))
        )
        cal.assignSlot(CalibrationMapSlot.KFZWOP, native)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "zwop-med17-paste-axes")
            val vm = scope.get<KfzwopViewModel> { parametersOf(ctx) }
            val pasted = Map3d(
                load.copyOf(),
                native.second.yAxis.copyOf(),
                Array(4) { r -> Array(4) { c -> 33.0 - c * 4.5 + r * 2.25 } }
            )
            assertNull(vm.pasteMap(pasted))

            fun holdsAcrossModes(x: Array<Double>, y: Array<Double>) {
                val shown = vm.uiState.value.outputKfzwop!!
                assertContentEquals(x, shown.xAxis, "premise: load axis on screen")
                assertContentEquals(y, shown.yAxis, "premise: rpm axis on screen")

                vm.selectKfzwopMap(pfi.first)
                advanceUntilIdle()
                val hidden = vm.uiState.value.med17ModeOutputs.getValue("Native").second
                assertContentEquals(x, hidden.xAxis, "Native load axis while PFI is shown")
                assertContentEquals(y, hidden.yAxis, "Native rpm axis while PFI is shown")
                assertEquals(shown.zAxis.map { it.toList() }, hidden.zAxis.map { it.toList() }, "Native cells while PFI is shown")

                vm.selectKfzwopMap(native.first)
                advanceUntilIdle()
                assertContentEquals(x, vm.uiState.value.editedXAxis[0], "load axis after coming back")
                assertContentEquals(y, vm.uiState.value.editedYAxis[0], "rpm axis after coming back")
                assertEquals(shown.zAxis.map { it.toList() }, vm.uiState.value.outputKfzwop!!.zAxis.map { it.toList() })
            }

            val typedLoad = arrayOf(20.0, 70.0, 115.0, 165.0)
            vm.updateXAxis(arrayOf(typedLoad.copyOf()))
            holdsAcrossModes(typedLoad, native.second.yAxis)

            val typedRpm = arrayOf(1000.0, 2750.0, 4750.0, 7000.0)
            vm.updateYAxis(arrayOf(typedRpm.copyOf()))
            holdsAcrossModes(typedLoad, typedRpm)

            val syncedRpm = arrayOf(1200.0, 3000.0, 5000.0, 6800.0)
            val syncedLoad = arrayOf(25.0, 75.0, 120.0, 175.0)
            vm.applySyncYAxis(syncedRpm)
            vm.applySyncXAxis(syncedLoad)
            holdsAcrossModes(syncedLoad, syncedRpm)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
