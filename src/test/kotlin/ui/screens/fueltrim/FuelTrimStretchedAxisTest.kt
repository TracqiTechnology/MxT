package ui.screens.fueltrim

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.WriteTarget
import di.MxTKoin
import domain.model.fueltrim.FuelTrimBulkApply
import domain.port.BinWriteOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.range.RangeViewModel
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Fuel Trim after Range has stretched the draft's rk_w axes, with the logs of the revision before: the correction is
 * carried onto the new axes. What the file holds is checked through raw bytes read here.
 */
@RequiresPrivateTestData
class FuelTrimStretchedAxisTest {

    private val logName = "logs/2025-01-21_16.24.32_log(1).csv"

    private class Car(
        val fixture: TestCarFixture,
        val viewModel: FuelTrimViewModel,
        val stock: ByteArray,
        var draft: File,
        val log: File,
        var target: WriteTarget,
        val carId: String,
        val range: RangeViewModel,
    ) {
        var logRevisions = setOf(0)

        fun sync() = viewModel.syncToolContext(
            carId = carId, logSignature = log.name, logFiles = listOf(log), logRevisions = logRevisions,
            hasLogs = true, writeTarget = target,
        )

        fun await(what: String, condition: (FuelTrimUiState) -> Boolean): FuelTrimUiState = runBlocking {
            try {
                withTimeout(120_000) { viewModel.uiState.first(condition) }
            } catch (e: Exception) {
                val state = viewModel.uiState.value
                throw AssertionError("$what: ${state.baseProblem} ${state.logStatus} ${state.bulkApplyProgress}", e)
            }
        }
    }

    private fun onCar(folder: String, stockName: String, xdfName: String, profile: String?, test: Car.() -> Unit) {
        val bin = PrivateTestData.file("example/med17/$folder/$stockName")
        val xdf = PrivateTestData.file("example/med17/$folder/$xdfName")
        val log = PrivateTestData.resource(logName)
        val logCopy = log.copyTo(File(Files.createTempDirectory("mxt-stretched").toFile(), log.name))
        TestCarFixture().use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.MED17, bin = bin, xdf = xdf, openDraft = true)
            if (profile != null) fixture.applyBundledProfile(profile)
            val draft = opened.draft!!
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "stretched-$folder")
            val viewModel = scope.get<FuelTrimViewModel> { parametersOf(context) }
            val range = scope.get<RangeViewModel> { parametersOf(context) }
            try {
                Car(fixture, viewModel, bin.readBytes(), draft.binFile, logCopy, WriteTarget.ToDraft(draft), opened.car.id, range)
                    .test()
            } finally {
                range.close()
                viewModel.close()
                scope.close()
            }
        }
    }

    // ── Raw bytes ────────────────────────────────────────────────────────

    private fun raw(bytes: ByteArray, axis: AxisDefinition, index: Int): Int {
        val size = axis.sizeBits / 8
        val buffer = ByteBuffer.wrap(bytes, axis.address + index * size, size)
            .order(if (axis.lsbFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        return when (size) {
            1 -> if (axis.isSigned) buffer.get().toInt() else buffer.get().toInt() and 0xFF
            else -> if (axis.isSigned) buffer.short.toInt() else buffer.short.toInt() and 0xFFFF
        }
    }

    private fun cells(bytes: ByteArray, table: TableDefinition): List<Int> =
        List(table.zAxis.rowCount * table.zAxis.columnCount) { raw(bytes, table.zAxis, it) }

    /** The axis in engineering units; its equation is a factor alone. */
    private fun axis(bytes: ByteArray, axis: AxisDefinition): List<Double> {
        val factor = requireNotNull(Regex("""X\*([0-9.]+)-0\.0""").matchEntire(axis.equation)) { axis.equation }
            .groupValues[1].toDouble()
        return List(axis.indexCount) { raw(bytes, axis, it) * factor }
    }

    private fun place(axis: List<Double>, value: Double, pastTop: Boolean = false): Pair<Int, Double> {
        if (value <= axis.first()) return 0 to 0.0
        if (value >= axis.last()) {
            // Past the old top along load a map follows its last two breakpoints; along rpm the last value holds.
            val step = axis.last() - axis[axis.size - 2]
            return axis.size - 2 to if (pastTop) 1.0 + (value - axis.last()) / step else 1.0
        }
        val at = (1 until axis.size).first { axis[it] >= value } - 1
        return at to (value - axis[at]) / (axis[at + 1] - axis[at])
    }

    // ── The write under test ─────────────────────────────────────────────

    /** Writes what the Range page proposes for these logs: every axis they run past. */
    private fun Car.stretch() {
        fixture.awaitCalibrationState { !it.isRereadPending && !it.isReading }
        range.syncLogs(log.name, listOf(log))
        runBlocking {
            withTimeout(120_000) { range.uiState.first { it.rows.count { row -> row.ticked } == 4 && it.reason == null } }
        }
        moveLoadBreakpoints()
        range.requestWrite()
        // The question and the Yes are worked out in the background.
        runBlocking { withTimeout(120_000) { range.uiState.first { it.pending != null } } }
        val before = draft.readBytes()
        range.confirmWrite()
        runBlocking { withTimeout(120_000) { range.uiState.first { it.writeOutcome != null } } }
        fixture.awaitCalibrationState { !it.isRereadPending && !it.isReading }
        assertEquals(BinWriteOutcome.Success, range.uiState.value.writeOutcome)
        assertTrue(!before.contentEquals(draft.readBytes()))
    }

    /**
     * Moves two of the proposed fuel mass load breakpoints halfway to the next, so that cells the closed-loop logs
     * reach sit on new load breakpoints too.
     */
    private fun Car.moveLoadBreakpoints() {
        range.select("fuel-mass-load")
        val rows = runBlocking {
            withTimeout(120_000) { range.uiState.first { it.selected?.id == "fuel-mass-load" } }
        }.selected!!.breakpoints
        rows.forEach { row ->
            val step = 3.0 / 128 // what one count of the axis is, per its equation
            val moved = row.new.toMutableList()
            listOf(7, 8).forEach { moved[it] = floor((row.new[it] + row.new[it + 1]) / 2 / step) * step }
            range.setBreakpoints("fuel-mass-load", row.keys, moved)
            runBlocking {
                withTimeout(120_000) {
                    range.uiState.first { state ->
                        state.selected?.breakpoints.orEmpty().any { it.keys == row.keys && it.new == moved }
                    }
                }
            }
        }
    }

    private fun Car.applyToEveryTable(): String {
        viewModel.setSelectActiveSwitchOnly(false)
        sync()
        await("ready to write") { it.canWrite && it.selectedTables.size == it.availableRkwTables.size }
        viewModel.executeBulkApply()
        val done = await("written") { !it.bulkApplyRunning && it.bulkApplyProgress != null }.bulkApplyProgress!!
        fixture.awaitCalibrationState { !it.isRereadPending && !it.isReading }
        // A first write opens the next draft; its BIN is the one to read from here on.
        (fixture.binWriter.resolveWriteTarget() as WriteTarget.ToDraft).let {
            target = it
            draft = it.draft.binFile
        }
        return done
    }

    /** Finishes Range's draft as a revision, which stays open with no draft on it, and returns its BIN. */
    private fun Car.finishDraft(): File {
        val car = requireNotNull(fixture.drafts.car.value)
        val revision = fixture.drafts.finish(car, "Range")
        fixture.controller.openRevision(revision.number)
        fixture.awaitCalibrationState { !it.isReading && !it.isRereadPending && it.mapSource == revision.binFile }
        target = fixture.binWriter.resolveWriteTarget()
        assertTrue(target is WriteTarget.ToNewDraft, "no draft is open: $target")
        draft = revision.binFile
        // The next draft would start from this revision, so the logs from before it fit it no longer.
        sync()
        await("the old logs are refused") { it.baseProblem != null && !it.canWrite }
        // Logged again, on the stretched revision.
        logRevisions = setOf(revision.number)
        sync()
        awaitNewAxes()
        return revision.binFile
    }

    private fun Car.rkwTables() =
        FuelTrimBulkApply.enumerateRkwTables(fixture.tables).map { it.tableDefinition }

    private fun Car.stretchAfterReadingTheLogs() {
        sync()
        await("the logs are analyzed") { it.trimResult != null && it.gridData != null }
        stretch()
        sync()
        awaitNewAxes()
    }

    private fun Car.newTop(): Double {
        val table = viewModel.uiState.value.rkwPair!!.first
        return axis(draft.readBytes(), table.xAxis!!).last()
    }

    private fun Car.awaitNewAxes(): FuelTrimUiState {
        val top = newTop()
        return await("the grid stands on the new axes") {
            it.baseProblem == null && it.gridData?.load?.lastOrNull() == top && it.trimResult != null
        }
    }

    // ── Cells by hand ────────────────────────────────────────────────────

    /**
     * The trim of the cell at [row], [column] on the new axes, from the log's columns: the mean of fr_w × fra_w over
     * the samples around it, each weighted by how near it is. Holds only for a cell all of whose samples are closed
     * loop at stoichiometry and within the outlier tolerance of each other; both are asserted. As the analysis does,
     * it leaves out a row the engine speed reached faster than 1000 rpm/s; this log writes milliseconds under Time(s).
     */
    private fun trimAt(log: File, rpm: List<Double>, load: List<Double>, row: Int, column: Int): Double {
        val lines = log.readLines()
        val header = lines[1].split(",")
        fun column(signal: String) = header.indexOfFirst { "($signal)" in it }
        val (nmot, rl) = column("nmot_w") to column("rl_w")
        val (fr, fra, lambda) = Triple(column("frm_w"), column("fra_w"), column("lamsbg_w"))
        val time = header.indexOf("Time(s)")
        fun weight(axis: List<Double>, value: Double, index: Int): Double {
            val (at, t) = place(axis, value)
            return when (index) {
                at -> 1 - t
                at + 1 -> t
                else -> 0.0
            }
        }
        val rows = lines.drop(2).map { it.split(",") }.filter { it.size > maxOf(time, nmot, rl, fr, fra, lambda) }
        val samples = rows.indices.mapNotNull { i ->
            val values = rows[i]
            if (i > 0) {
                val seconds = (values[time].toDouble() - rows[i - 1][time].toDouble()) / 1000
                val moved = abs(values[nmot].toDouble() - rows[i - 1][nmot].toDouble())
                if (seconds > 0 && moved / seconds > 1000) return@mapNotNull null
            }
            val w = weight(rpm, values[nmot].toDouble(), row) * weight(load, values[rl].toDouble(), column)
            if (w <= 1e-9) return@mapNotNull null
            assertTrue(abs(values[lambda].toDouble() - 1.0) < 0.02, "a sample of the cell is not at stoichiometry")
            w to (values[fr].toDouble() * values[fra].toDouble() - 1) * 100
        }
        assertTrue(samples.sumOf { it.first } >= 3.0, "the cell has samples enough")
        val mean = samples.sumOf { it.first * it.second } / samples.sumOf { it.first }
        assertTrue(samples.all { abs(it.second - mean) < 4.0 }, "no sample is an outlier")
        assertTrue(abs(mean) > 3.0, "the cell is past the threshold")
        return mean
    }

    /** The logged revision's [table] at the new breakpoint, rounded as Range stores it, in counts. */
    private fun Car.carried(table: TableDefinition, after: ByteArray, row: Int, column: Int): Int {
        val (r, v) = place(axis(stock, table.yAxis!!), axis(after, table.yAxis!!)[row])
        val (c, u) = place(axis(stock, table.xAxis!!), axis(after, table.xAxis!!)[column], pastTop = true)
        fun at(y: Int, x: Int) = raw(stock, table.zAxis, y * table.zAxis.columnCount + x).toDouble()
        val low = at(r, c) * (1 - u) + at(r, c + 1) * u
        val high = at(r + 1, c) * (1 - u) + at(r + 1, c + 1) * u
        return floor(low * (1 - v) + high * v + 0.5).toInt()
    }

    private fun check(
        folder: String,
        stockName: String,
        xdfName: String,
        profile: String?,
        finishFirst: Boolean = false,
    ) =
        onCar(folder, stockName, xdfName, profile) {
            stretchAfterReadingTheLogs()
            val finished = if (finishFirst) finishDraft() else null
            val ranged = draft.readBytes()

            val done = applyToEveryTable()
            assertTrue(done.startsWith("✓ Applied corrections to "), done)
            val corrected = draft.readBytes()
            finished?.let {
                assertTrue(draft != it, "the correction opened a new draft")
                assertContentEquals(ranged, it.readBytes(), "the finished revision keeps its bytes")
            }

            val analysis = viewModel.uiState.value.diagnosticResult!!
            val tables = rkwTables()
            var changed = 0
            tables.forEach { table ->
                val before = cells(ranged, table)
                val after = cells(corrected, table)
                val load = axis(corrected, table.xAxis!!)
                val rpm = axis(corrected, table.yAxis!!)
                before.indices.forEach { i ->
                    val row = i / table.zAxis.columnCount
                    val column = i % table.zAxis.columnCount
                    // Which analysis cell a table's cell takes its correction from: the nearest breakpoints.
                    val r = analysis.rpmBins.indices.minByOrNull { abs(analysis.rpmBins[it] - rpm[row]) }!!
                    val c = analysis.loadBins.indices.minByOrNull { abs(analysis.loadBins[it] - load[column]) }!!
                    if (analysis.corrections[r][c] == 0.0) {
                        assertEquals(before[i], after[i], "${table.tableName} ($row,$column) keeps Range's bytes")
                        assertEquals(carried(table, corrected, row, column), after[i], "${table.tableName} ($row,$column)")
                    } else if (before[i] != after[i]) {
                        changed++
                    }
                }
            }
            assertTrue(changed > 0, "some cells are corrected")

            // Two cells of the configured map on new load breakpoints, against the trim worked out here.
            val table = viewModel.uiState.value.rkwPair!!.first
            val load = axis(corrected, table.xAxis!!)
            val rpm = axis(corrected, table.yAxis!!)
            listOf(7 to 7, 10 to 8).forEach { (row, column) ->
                assertTrue(load[column] !in axis(stock, table.xAxis!!), "($row,$column) is on a new load breakpoint")
                val trim = trimAt(log, rpm, load, row, column)
                val expected = carried(table, corrected, row, column) * (1 + trim / 100)
                val written = raw(corrected, table.zAxis, row * table.zAxis.columnCount + column)
                assertTrue(abs(written - expected) <= 1.0, "($row,$column): $written, expected $expected")
            }

            // The same logs again change nothing.
            val again = applyToEveryTable()
            assertTrue(again.startsWith("✓ Applied corrections to "), again)
            assertContentEquals(corrected, draft.readBytes(), "the second write")
        }

    @Test
    fun `404E - the logs of the revision before are carried onto the stretched axes`() = check(
        "404E", "MED17_1_62_STOCK.bin", "404E_normal.xdf",
        "/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json",
    )

    @Test
    fun `404E - with no draft open on the stretched revision the correction opens one and carries the same way`() = check(
        "404E", "MED17_1_62_STOCK.bin", "404E_normal.xdf",
        "/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json", finishFirst = true,
    )

    @Test
    fun `404L - each table is carried onto its own axes`() = check(
        "404L", "MED17_1_62_8S0907404L__0001_STOCK.bin", "404L_normal.xdf",
        "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
    )

    @Test
    fun `a sample between the old and the new top reaches a column past the old top`() = onCar(
        "404E", "MED17_1_62_STOCK.bin", "404E_normal.xdf", "/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json",
    ) {
        sync()
        val before = await("the logs are analyzed") { it.trimResult != null && it.gridData != null }
        val oldTop = before.gridData!!.load.last()
        stretch()
        sync()
        val after = awaitNewAxes()
        val analysis = after.diagnosticResult!!
        assertContentEquals(analysis.loadBins, after.gridData!!.load.toDoubleArray())
        val past = analysis.loadBins.indices.filter { analysis.loadBins[it] > oldTop }
        assertTrue(past.isNotEmpty())
        assertTrue(
            analysis.diagnostics.any { row -> past.any { row[it].rawSampleCount > 0 } },
            "a logged load above $oldTop % is sorted into a column past it",
        )
    }
}
