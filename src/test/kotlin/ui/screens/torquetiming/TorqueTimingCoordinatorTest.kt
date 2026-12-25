package ui.screens.torquetiming

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeSharedAxisWorkspace
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.me7.MonitorMap
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.KfmiopSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TorqueTimingCoordinatorTest {

    private val load = arrayOf(20.0, 60.0, 100.0, 140.0, 180.0)
    private val rpm = arrayOf(1000.0, 2500.0, 4500.0, 6500.0)

    private fun me7Kfmiop(xAddr: Int = 0x1000, yAddr: Int = 0x2000, zAddr: Int = 0x3000): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFMIOP", "KFMIOP", "%", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> (12.0 + r * 2.0 + c * 15.0).coerceAtMost(98.0) } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7Kfmirl(xAddr: Int = 0x4000, yAddr: Int = 0x4100, zAddr: Int = 0x4200): Pair<TableDefinition, Map3d> {
        val trq = arrayOf(10.0, 30.0, 50.0, 70.0, 90.0)
        val def = fakeTableDef("KFMIRL", "KFMIRL", "%", rows = rpm.size, cols = trq.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(trq.size) { c -> 20.0 + c * 35.0 + r * 2.0 } }
        return def to Map3d(trq, rpm.copyOf(), z)
    }

    private fun me7Kfzwop(xAddr: Int = 0x1000, yAddr: Int = 0x2000, zAddr: Int = 0x5000): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFZWOP", "KFZWOP", "deg", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> 30.0 + r * 2.0 - c * 3.0 } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7Kfzw(xAddr: Int = 0x6000, yAddr: Int = 0x6100, zAddr: Int = 0x6200): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFZW", "KFZW", "deg", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> 24.0 + r * 2.0 - c * 3.5 } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7KfmiUm(xAddr: Int = 0x7000, yAddr: Int = 0x7100, zAddr: Int = 0x7200): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFMI_UM", "KFMI_UM", "%", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> (12.0 + r * 2.0 + c * 15.0).coerceAtMost(98.0) } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7KfzwUm(xAddr: Int = 0x8000, yAddr: Int = 0x8100, zAddr: Int = 0x8200): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFZW_UM", "KFZW_UM", "deg", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> 30.0 + r * 2.0 - c * 3.0 } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7Setup(
        tmp: File,
        settings: FakeCarSettingsRepository = FakeCarSettingsRepository(),
        writeTarget: WriteTarget? = null,
        includeMonitors: Boolean = true,
        sharedKfzwopWithKfmiop: Boolean = true,
        block: (TorqueTimingViewModel, FakeBinWriteGateway, FakeCalibrationRepository, FakeSharedAxisWorkspace) -> Unit
    ) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(128)) }
        val iop = me7Kfmiop()
        val irl = me7Kfmirl()
        val op = if (sharedKfzwopWithKfmiop) me7Kfzwop(xAddr = 0x1000, yAddr = 0x2000) else me7Kfzwop(xAddr = 0x5100, yAddr = 0x5200)
        val zw = me7Kfzw()
        val tables = buildList {
            add(iop)
            add(irl)
            add(op)
            add(zw)
            if (includeMonitors) {
                add(me7KfmiUm())
                add(me7KfzwUm())
            }
        }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = tables.map { it.first },
                binFile = bin,
                mapSource = bin,
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, iop)
        cal.assignSlot(CalibrationMapSlot.KFMIRL, irl)
        cal.assignSlot(CalibrationMapSlot.KFZWOP, op)
        cal.assignSlot(CalibrationMapSlot.KFZW, zw)

        val target = writeTarget ?: WriteTarget.ToDraft(
            Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH)
        )
        val writer = FakeBinWriteGateway(target)
        // The load axes are 16-bit, as on KFMIOP: the fake's default range for "%" is the torque maximum.
        val torqueRange = writer.encodableRangeResolver
        writer.encodableRangeResolver = { axis -> if (axis.id == "x" && axis.unit == "%") 0.0..1535.9765625 else torqueRange(axis) }
        val workspace = FakeSharedAxisWorkspace()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings, workspace))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "tt-coord")
            val ttVm = scope.get<TorqueTimingViewModel> { parametersOf(ctx) }
            advanceUntilIdle()
            block(ttVm, writer, cal, workspace)
            ttVm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    /** What the store does after a write: the file is read again, with the written maps in it. */
    private fun FakeCalibrationRepository.reread(writer: FakeBinWriteGateway) {
        val written = writer.writtenBatches.last().second.associateBy { it.first.zAxis.address }
        updateState { state -> state.copy(tables = state.tables.map { written[it.first.zAxis.address] ?: it }) }
        CalibrationMapSlot.entries.forEach { slot ->
            findMap(slot)?.let { pair -> written[pair.first.zAxis.address]?.let { assignSlot(slot, it) } }
        }
    }

    @Test
    fun `opening with stored non-default target leaves zero maps pending and publishes no axis`(@TempDir tmp: File) =
        me7Setup(
            tmp = tmp,
            settings = FakeCarSettingsRepository(initialKfmiop = KfmiopSettings(maxMapPressure = 4000.0, maxBoostPressure = 3000.0))
        ) { ttVm, writer, _, _ ->
            val st = ttVm.uiState.value
            assertEquals(0, st.batchSummary.logicalCount, "Stored settings must NOT dirty KFMIOP on open")
            assertFalse(st.batchSummary.canWrite)
            assertFalse(st.kfmiopState.userActedOnKfmiop)
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals(0, writer.writtenBatches.size)
        }

    @Test
    fun `change scoping writes only KFZW after cell edit and all affected maps after new target`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, cal, _ ->
            val zwVm = assertNotNull(ttVm.kfzw)
            val edited = Map3d(zwVm.uiState.value.outputKfzw!!).also { it.zAxis[1][2] -= 1.5 }
            zwVm.updateSingleCalculated(edited)

            val singleSummary = ttVm.uiState.value.batchSummary
            assertEquals(1, singleSummary.logicalCount)
            assertEquals("KFZW", singleSummary.title)
            assertEquals("KFZW", singleSummary.what)
            assertTrue(singleSummary.canWrite)

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(1, writer.writtenBatches.size)
            assertEquals(listOf("KFZW"), writer.writtenBatches.single().second.map { it.first.tableName })
            cal.reread(writer)
            assertEquals(0, ttVm.uiState.value.batchSummary.logicalCount, "Pending count returns to 0 after write")

            // Now enter a new target -> all torque, inverse, timing, and monitor maps enter ONE batch
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            val fullSummary = ttVm.uiState.value.batchSummary
            assertTrue(fullSummary.canWrite)
            assertTrue("KFMIOP" in fullSummary.labels, "Expected KFMIOP in ${fullSummary.labels}")
            assertTrue("KFMIRL" in fullSummary.labels, "Expected KFMIRL in ${fullSummary.labels}")
            assertTrue("KFZWOP" in fullSummary.labels, "Expected KFZWOP in ${fullSummary.labels}")
            assertTrue("KFZW" in fullSummary.labels, "Expected KFZW in ${fullSummary.labels}")

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(2, writer.writtenBatches.size)
        }

    @Test
    fun `ticking Keep after entering target reverts timing maps to file axis and leaves KFMIOP untouched`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, _, _ ->
            val fileOpAxis = ttVm.kfzwop!!.uiState.value.originalKfzwop!!.xAxis.copyOf()
            val fileZwAxis = ttVm.kfzw!!.uiState.value.originalKfzw!!.xAxis.copyOf()

            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            assertTrue(ttVm.kfzwop!!.uiState.value.editedXAxis[0].last() > fileOpAxis.last() + 5.0)
            assertTrue(ttVm.kfzw!!.uiState.value.editedXAxis[0].last() > fileZwAxis.last() + 5.0)

            ttVm.setKeepKfmiop(true)
            assertContentEquals(fileOpAxis, ttVm.kfzwop!!.uiState.value.editedXAxis[0], "Keep must revert KFZWOP x-axis")
            assertContentEquals(fileZwAxis, ttVm.kfzw!!.uiState.value.editedXAxis[0], "Keep must revert KFZW x-axis")
            // Keep leaves KFMIRL alone to be written: the inverse of the KFMIOP in the file.
            assertEquals(listOf("KFMIRL"), ttVm.uiState.value.batchSummary.labels)

            // Now edit only KFZWOP cell and write -> KFMIOP stays completely out of the batch!
            val opEdited = Map3d(ttVm.kfzwop!!.uiState.value.outputKfzwop!!).also { it.zAxis[0][0] -= 1.5 }
            ttVm.kfzwop!!.updateCalculated(opEdited)
            assertTrue(ttVm.uiState.value.batchSummary.canWrite)
            assertFalse("KFMIOP" in ttVm.uiState.value.batchSummary.labels)

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val names = writer.writtenBatches.single().second.map { it.first.tableName }
            assertFalse("KFMIOP" in names, "KFMIOP must NOT be written when Keep is ticked")
            assertTrue("KFZWOP" in names)
        }

    @Test
    fun `editing only KFZWOP writes KFZWOP without write KFMIOP first refusal`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, _, _ ->
            val opEdited = Map3d(ttVm.kfzwop!!.uiState.value.outputKfzwop!!).also { it.zAxis[0][1] -= 0.75 }
            ttVm.kfzwop!!.updateCalculated(opEdited)

            ttVm.requestWrite()
            val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val names = writer.writtenBatches.single().second.map { it.first.tableName }
            assertTrue("KFZWOP" in names)
            assertFalse("KFMIOP" in names)
        }

    @Test
    fun `hand-editing shared axis on KFZWOP resamples KFMIOP and attaches KFMI_UM follower`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, sharedKfzwopWithKfmiop = true, includeMonitors = true) { ttVm, writer, _, _ ->
            val newAxis = arrayOf(20.0, 60.0, 100.0, 140.0, 220.0)
            ttVm.kfzwop!!.updateXAxis(arrayOf(newAxis))

            ttVm.requestWrite()
            val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
            assertTrue(pending.requiresWriteAnyway, "Shared-axis resampling must require Write anyway")
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val writtenNames = writer.writtenBatches.single().second.map { it.first.tableName }
            assertTrue("KFZWOP" in writtenNames)
            assertTrue("KFMIOP" in writtenNames, "Shared-axis KFMIOP must be resampled in the batch")
            assertTrue("KFMI_UM" in writtenNames, "KFMI_UM must follow resampled KFMIOP in the batch")
        }

    @Test
    fun `conflicting edits on same shared axis address are refused with zero bytes written`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, sharedKfzwopWithKfmiop = true) { ttVm, writer, _, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            // Now hand-edit KFZWOP's shared load axis to a different value than KFMIOP's calculated axis
            ttVm.kfzwop!!.updateXAxis(arrayOf(arrayOf(20.0, 60.0, 100.0, 140.0, 199.0)))

            val summary = ttVm.uiState.value.batchSummary
            assertFalse(summary.canWrite, "Conflicting edits to shared axis must refuse write")
            assertNotNull(summary.refusal)
            assertTrue(summary.refusal!!.contains("conflict", ignoreCase = true))
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals(0, writer.writtenBatches.size)
        }

    @Test
    fun `refuses torque exceeding single count tolerance and never clamps`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, _, _ ->
            // Full torque at a sensor limit well below the file's, with the load axis stretched far past it.
            ttVm.updateDesiredMaxMapPressure("1200")
            ttVm.updateDesiredMaxBoostPressure("3000")
            val summary = ttVm.uiState.value.batchSummary
            assertFalse(summary.canWrite, "Excessive torque must refuse rather than clamp")
            assertNotNull(summary.refusal)
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals(0, writer.writtenBatches.size)
        }

    @Test
    fun `refuses write when no draft is open and leaves zero batches written`(@TempDir tmp: File) =
        me7Setup(
            tmp = tmp,
            writeTarget = WriteTarget.Refused("Open a draft first.")
        ) { ttVm, writer, _, _ ->
            val edited = Map3d(ttVm.kfzw!!.uiState.value.outputKfzw!!).also { it.zAxis[0][0] -= 1.5 }
            ttVm.kfzw!!.updateSingleCalculated(edited)
            assertEquals(1, ttVm.uiState.value.batchSummary.logicalCount)
            assertEquals(0, writer.writtenBatches.size)
        }
}
