package ui.screens.torquetiming

import data.adapter.FileBinWriteGateway
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarContext
import data.project.Revision
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeAppProjectRepository
import di.FakeCalibrationRepository
import di.FakeCarLogLibraryRepository
import di.FakeProjectWorkspaceRepository
import di.FakeSharedAxisWorkspace
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.WorkspaceRevisionBin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import replay.RawXdf
import replay.SweepOracles
import ui.screens.torquetiming.pedal.PedalViewModel
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Byte-level write proofs of the Pedal tab on the public M-box, through [FileBinWriteGateway]. What is in the file is
 * read back with [RawXdf], which shares no code with MxT's parser or writer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PedalWriteProofTest {
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val stock = File("example/me7/bin/8D0907551M-0002.bin")
    private val log = File("example/me7/logs/me7/log_typical_20200825_141742.csv")
    private val oracle = RawXdf(xdf)
    private val kfped = oracle.tables.first { it.name == "KFPED_0_A" }.z
    private val monitor = oracle.tables.first { it.name == "KFMPED_UM" }.z

    private enum class Reference { STOCK, NONE, OTHER_LAYOUT }

    private inner class Bed(dir: File, scope: TestScope, logs: Boolean = true, reference: Reference = Reference.STOCK) {
        val bin = File(dir, "draft.bin").also { stock.copyTo(it, overwrite = true) }
        private val arrived = File(dir, "R0.bin").also { stock.copyTo(it, overwrite = true) }
        private val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it) }.second
        private fun read(file: File) = FileInputStream(file).use { BinParser.parseToList(it, definitions) }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = read(bin), tableDefinitions = definitions, binFile = bin, mapSource = bin)
        )
        val target: WriteTarget = WriteTarget.ToDraft(Draft("car", 1, 0, bin, Instant.EPOCH))
        val vm: PedalViewModel
        private val koin: org.koin.core.KoinApplication

        init {
            if (reference != Reference.NONE) {
                cal.revisionBins["car" to 0] = arrived
                cal.binTables[arrived] = read(arrived).map { (definition, map) ->
                    if (reference == Reference.OTHER_LAYOUT && definition.tableName.trim() == "KFPED_0_A") {
                        definition to Map3d(map.xAxis.map { it + 100 }.toTypedArray(), map.yAxis, map.zAxis)
                    } else definition to map
                }
            }
            val library = FakeCarLogLibraryRepository()
            if (logs) library.putLogs(
                "car", 0,
                listOf(StoredLog("car", 0, log, LogOrigin.IMPORTED, log.name, null, "public", LogFacts(LogKind.ME7LOGGER_CSV))),
            )
            val writer = FileBinWriteGateway(
                writeTargetFlow = kotlinx.coroutines.flow.MutableStateFlow(target),
                knownDefinitionsProvider = { definitions },
            )
            koin = MxTKoin.createApplication(
                listOf(
                    fakeMxTModule(
                        dispatchers = TestDispatcherProvider(StandardTestDispatcher(scope.testScheduler)),
                        calibration = cal,
                        binWriter = di.FakeBinWriteGateway(target),
                        sharedAxes = FakeSharedAxisWorkspace(),
                        workspace = FakeProjectWorkspaceRepository(
                            ProjectWorkspaceState(openCarId = "car", revisions = listOf(WorkspaceRevisionBin(0, "R0", false, arrived))),
                        ),
                        projects = FakeAppProjectRepository(Car("car", "customer", "S4", EcuPlatform.ME7, createdAt = "2026-01-01T00:00:00Z", revisions = listOf(
                            Revision(0, "R0", binFileName = arrived.name, sourceFileName = arrived.name, createdAt = "2026-01-01T00:00:00Z"),
                        ))),
                        logLibrary = library,
                    ),
                    module {
                        single<domain.port.BinWriteGateway> { writer }
                        scope<di.CarScopeOwner> { scoped<domain.port.BinWriteGateway> { writer } }
                    },
                )
            )
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (carScope, _) = MxTKoin.openCarScope(koin.koin, context, "pedal")
            vm = carScope.get { parametersOf(context) }
            scope.advanceUntilIdle()
        }

        val state get() = vm.uiState.value

        /** The file read again, as the app reads it after a write. */
        fun reread(scope: TestScope) {
            cal.updateState { it.copy(tables = read(bin)) }
            scope.advanceUntilIdle()
        }

        fun typeOverKfped(change: (row: Int, column: Int, value: Double) -> Double) {
            val map = state.maps.single()
            val edited = Map3d(map.shown)
            for (r in edited.zAxis.indices) for (c in edited.zAxis[r].indices) edited.zAxis[r][c] = change(r, c, edited.zAxis[r][c])
            vm.editMap(map.definition.zAxis.address, edited)
        }

        fun write(scope: TestScope): BinWriteOutcome? {
            vm.requestWrite(target)
            val outcome = vm.confirmWrite()
            scope.advanceUntilIdle()
            return outcome
        }

        fun close() = koin.close()
    }

    private fun bytesOf(vararg maps: RawXdf.Axis) = maps.flatMap { it.bytes!!.toList() }.toSet()

    /** KFPED raised by 4 everywhere raises every KFMPED_UM cell by 4: 11 counts up, to the top of its byte. */
    private fun raisedMonitor(before: ByteArray) = List(monitor.rows) { r ->
        List(monitor.cols) { c ->
            val raw = monitor.raw(before, r, c)
            // 254 is within one count of the top: nothing to raise there.
            if (raw >= 254) raw else minOf(raw + 11, 255)
        }
    }

    private fun short(before: ByteArray) =
        (0 until monitor.rows).sumOf { r -> (0 until monitor.cols).count { monitor.raw(before, r, it) < 254 } }

    @Test
    fun `an untouched file opens with no count, no tick and nothing to write`(@TempDir dir: File) = runTest {
        val bed = Bed(dir, this)
        try {
            assertEquals(emptyList(), bed.state.notices)
            assertFalse(bed.state.tickOffered)
            assertFalse(bed.state.canWrite)
            assertEquals("KFPED", bed.state.title)
            assertTrue(bed.state.boostFrom.isNotEmpty(), "the line stands on some engine speeds")
            assertTrue(bed.state.maps.single().changed.isEmpty())
            assertNull(bed.write(this))
            assertContentEquals(stock.readBytes(), bed.bin.readBytes())
        } finally {
            bed.close()
        }
    }

    @Test
    fun `one typed cell writes that cell and nothing else, and the table shows the file again`(@TempDir dir: File) = runTest {
        val bed = Bed(dir, this)
        try {
            val before = bed.bin.readBytes()
            val typed = kfped.values(before)[9][7] - 6.0
            bed.typeOverKfped { r, c, value -> if (r == 9 && c == 7) typed else value }
            assertEquals("KFPED", bed.state.title)
            assertEquals(BinWriteOutcome.Success, bed.write(this))

            val after = bed.bin.readBytes()
            assertTrue(abs(kfped.values(after)[9][7] - typed) <= kfped.oneCount(after))
            val cell = kfped.address!! + 2 * (9 * kfped.cols + 7)
            val changed = SweepOracles.nonChecksumChangedOffsets(before, after)
            assertTrue(changed.isNotEmpty() && changed.all { it in cell..cell + 1 }, "$changed")

            bed.reread(this)
            assertFalse(bed.state.canWrite)
            assertFalse(bed.state.edited)
            assertEquals("0", bed.state.response)
            assertTrue(bed.state.boostFrom.none { it.typed })
        } finally {
            bed.close()
        }
    }

    @Test
    fun `a value the cell cannot store is refused, not clamped`(@TempDir dir: File) = runTest {
        val bed = Bed(dir, this)
        try {
            bed.typeOverKfped { r, c, value -> if (r == 9 && c == 7) 250.0 else value }
            val outcome = bed.write(this)
            assertTrue(outcome is BinWriteOutcome.Error && "Refusing to write" in outcome.message, "$outcome")
            assertContentEquals(stock.readBytes(), bed.bin.readBytes())
        } finally {
            bed.close()
        }
    }

    @Test
    fun `boost from moves the line in the file and leaves the ends and the other columns`(@TempDir dir: File) = runTest {
        val bed = Bed(dir, this)
        try {
            val before = bed.bin.readBytes()
            val knob = bed.state.boostFrom.first()
            val speeds = oracle.tables.first { it.name == "KFPED_0_A" }.x!!.values(before).flatten()
            val column = speeds.indexOfFirst { abs(it - knob.rpm) < 1.0 }
            bed.vm.setBoostFrom(knob.rpm, (knob.value * 0.6).toString())
            assertEquals(BinWriteOutcome.Success, bed.write(this))

            val after = bed.bin.readBytes()
            val old = kfped.values(before)
            val new = kfped.values(after)
            assertEquals(old.first()[column], new.first()[column])
            assertEquals(old.last()[column], new.last()[column])
            assertTrue(new.indices.any { new[it][column] > old[it][column] })
            assertTrue(new.indices.all { new[it][column] >= old[it][column] })
            for (r in 0 until kfped.rows) for (c in 0 until kfped.cols) {
                if (c != column) assertEquals(kfped.raw(before, r, c), kfped.raw(after, r, c), "row $r column $c")
            }
        } finally {
            bed.close()
        }
    }

    @Test
    fun `a Boost from the pedal axis cannot hold is not taken, and an emptied field puts that speed back`(
        @TempDir dir: File,
    ) = runTest {
        val bed = Bed(dir, this)
        try {
            val table = oracle.tables.first { it.name == "KFPED_0_A" }
            val end = table.otherAxis(bed.bin.readBytes()).values(bed.bin.readBytes()).flatten().last()
            assertTrue(end < 96.0, "the case needs a pedal axis that ends under 96 %, this one at $end")
            val opened = bed.state
            val knob = opened.boostFrom.first()
            // Past the axis, at its end, at its start, no number, and an emptied field.
            for (text in listOf("96", "100", "0", "x", "")) {
                bed.vm.setBoostFrom(knob.rpm, (knob.value * 0.6).toString())
                assertTrue(bed.state.canWrite)
                bed.vm.setBoostFrom(knob.rpm, text)
                assertEquals(opened.boostFrom, bed.state.boostFrom, "'$text'")
                assertEquals(opened.lineNow, bed.state.lineNow, "'$text'")
                assertTrue(bed.state.lineFile.isEmpty(), "'$text' moves no line")
                assertFalse(bed.state.canWrite, "'$text'")
                assertFalse(bed.state.edited, "'$text'")
            }
        } finally {
            bed.close()
        }
    }

    @Test
    fun `the tick raises the monitor by as much as the pedal map, in one write`(@TempDir dir: File) = runTest {
        val bed = Bed(dir, this)
        try {
            val before = bed.bin.readBytes()
            bed.typeOverKfped { _, _, value -> value + 4.0 }
            assertTrue(bed.state.tickOffered)
            assertFalse(bed.state.tickOn, "off by default")
            assertTrue("Torque monitor not raised at ${short(before)} points" in bed.state.notices, "${bed.state.notices}")
            assertTrue(bed.state.notices.any { it.startsWith("KFMIZUFIL caps at ") }, "${bed.state.notices}")

            bed.vm.setTick(true)
            assertEquals("KFPED · KFMPED_UM", bed.state.title)
            assertTrue(bed.state.notices.none { it.startsWith("Torque monitor") })
            assertEquals(BinWriteOutcome.Success, bed.write(this))

            val after = bed.bin.readBytes()
            val expected = raisedMonitor(before)
            for (r in 0 until monitor.rows) for (c in 0 until monitor.cols) {
                assertEquals(expected[r][c], monitor.raw(after, r, c), "KFMPED_UM $r $c")
            }
            val changed = SweepOracles.nonChecksumChangedOffsets(before, after)
            assertTrue(changed.all { it in bytesOf(kfped, monitor) }, "changed outside KFPED and KFMPED_UM")
        } finally {
            bed.close()
        }
    }

    @Test
    fun `after a write without the tick it is still offered, off, and writes the monitor alone`(@TempDir dir: File) = runTest {
        val bed = Bed(dir, this)
        try {
            val before = bed.bin.readBytes()
            bed.typeOverKfped { _, _, value -> value + 4.0 }
            assertEquals(BinWriteOutcome.Success, bed.write(this))
            val written = bed.bin.readBytes()
            assertTrue(SweepOracles.nonChecksumChangedOffsets(before, written).all { it in bytesOf(kfped) })

            bed.reread(this)
            assertTrue(bed.state.tickOffered)
            assertFalse(bed.state.tickOn)
            assertFalse(bed.state.canWrite)
            bed.vm.setTick(true)
            assertEquals("KFMPED_UM", bed.state.title)
            assertEquals(BinWriteOutcome.Success, bed.write(this))

            val after = bed.bin.readBytes()
            val changed = SweepOracles.nonChecksumChangedOffsets(written, after)
            assertTrue(changed.isNotEmpty() && changed.all { it in bytesOf(monitor) })
            val expected = raisedMonitor(before)
            for (r in 0 until monitor.rows) for (c in 0 until monitor.cols) assertEquals(expected[r][c], monitor.raw(after, r, c))
        } finally {
            bed.close()
        }
    }

    @Test
    fun `without a log holding both channels there is no tick, and the pedal write stays`(@TempDir dir: File) = runTest {
        val bed = Bed(dir, this, logs = false)
        try {
            bed.typeOverKfped { _, _, value -> value + 4.0 }
            assertFalse(bed.state.tickOffered)
            assertTrue("Pedal sensor voltage not in the logs" in bed.state.notices)
            assertTrue(bed.state.canWrite)
            assertEquals(BinWriteOutcome.Success, bed.write(this))
        } finally {
            bed.close()
        }
    }

    @Test
    fun `where the first revision cannot be read or is laid out otherwise there is no count, and the tick still raises`(
        @TempDir dir: File,
    ) = runTest {
        for (reference in listOf(Reference.NONE, Reference.OTHER_LAYOUT)) {
            val bed = Bed(File(dir, reference.name).apply { mkdirs() }, this, reference = reference)
            try {
                val before = bed.bin.readBytes()
                bed.typeOverKfped { _, _, value -> value + 4.0 }
                assertEquals(emptyList(), bed.state.notices, "$reference")
                assertTrue(bed.state.tickOffered, "$reference")
                bed.vm.setTick(true)
                assertEquals(BinWriteOutcome.Success, bed.write(this))
                val after = bed.bin.readBytes()
                val expected = raisedMonitor(before)
                for (r in 0 until monitor.rows) for (c in 0 until monitor.cols) assertEquals(expected[r][c], monitor.raw(after, r, c))
            } finally {
                bed.close()
            }
        }
    }
}
