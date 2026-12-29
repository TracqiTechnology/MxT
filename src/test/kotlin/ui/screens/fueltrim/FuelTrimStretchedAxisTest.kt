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
import domain.model.range.RangeQuantity
import java.io.File
import replay.FuelTrimW3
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
 * Fuel Trim after a draft has stretched the draft's rk_w axes, with the logs of the revision before: the correction is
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
    ) {
        var logRevisions = setOf(0)
        var correctionLog = log

        fun sync() = viewModel.syncToolContext(
            carId = carId, logSignature = correctionLog.name, logFiles = listOf(correctionLog), logRevisions = logRevisions,
            hasLogs = true, writeTarget = target,
        )

        fun await(what: String, condition: (FuelTrimUiState) -> Boolean): FuelTrimUiState = runBlocking {
            try {
                withTimeout(120_000) { viewModel.uiState.first(condition) }
            } catch (e: Exception) {
                val state = viewModel.uiState.value
                throw AssertionError(
                    "$what: refused=${state.baseProblem != null}, analyzed=${state.trimResult != null}, outcome=${state.writeOutcome?.javaClass?.simpleName}",
                    e,
                )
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
            try {
                Car(fixture, viewModel, bin.readBytes(), draft.binFile, logCopy, WriteTarget.ToDraft(draft), opened.car.id)
                    .test()
            } finally {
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

    /** Writes the proposed axes alone, then leaves the same log to exercise carrying from its revision. */
    private fun Car.stretch() {
        fixture.awaitCalibrationState { !it.isRereadPending && !it.isReading }
        val shown = await("the logged axes are proposed") {
            it.trimResult != null && it.axisRows.any { row -> row.values != row.key.original }
        }
        viewModel.clearLogs()
        shown.axisRows.forEach { row ->
            val moved = row.proposed.toMutableList()
            if (row.key.quantity == RangeQuantity.LOAD) {
                val step = 3.0 / 128 // One count of the stored load breakpoint.
                listOf(7, 8).forEach { moved[it] = floor((moved[it] + moved[it + 1]) / 2 / step) * step }
            }
            viewModel.setAxisBreakpoints(row.key, moved)
        }
        val before = draft.readBytes()
        await("the typed axes are writable") { it.canWrite && it.trimResult == null }
        viewModel.executeBulkApply()
        await("the axes were written") { it.writeOutcome is BinWriteOutcome.Success }
        fixture.awaitCalibrationState { !it.isRereadPending && !it.isReading }
        assertTrue(!before.contentEquals(draft.readBytes()))
    }

    private fun Car.applyToEveryTable(): String {
        viewModel.setAllMapSwitches(true)
        sync()
        await("the correction log has a changed batch") {
            it.canWrite && it.hasChangeToWrite && it.trimResult != null &&
                it.selectedTables.size == it.availableRkwTables.size
        }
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

    /** The fraction of a synthetic sample reaching [index] on the file's axis. */
    private fun weightAt(axis: List<Double>, sample: Double, index: Int): Double {
        val (start, fraction) = place(axis, sample)
        return when (index) {
            start -> 1.0 - fraction
            start + 1 -> fraction
            else -> 0.0
        }
    }

    private fun correctionLog(directory: File, samples: List<Pair<Double, Double>>): File =
        directory.resolve("stretched-correction.csv").apply {
            writeText(buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%),STFT(frm_w) (-),LTFT(fra_w) (-)")
                for ((batch, point) in samples.withIndex()) {
                    // 200 steady rows at each point, separated enough for the RPM-rate filter.
                    repeat(200) { row ->
                        appendLine("${batch * 100 + row / 10.0},${point.first},${point.second},1.10,1.0")
                    }
                }
            })
        }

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
        val rows = lines.drop(2).map { it.split(",") }.filter { it.size > maxOf(time, nmot, rl, fr, fra, lambda) }
        val samples = rows.indices.mapNotNull { i ->
            val values = rows[i]
            if (i > 0) {
                val seconds = (values[time].toDouble() - rows[i - 1][time].toDouble()) / 1000
                val moved = abs(values[nmot].toDouble() - rows[i - 1][nmot].toDouble())
                if (seconds > 0 && moved / seconds > 1000) return@mapNotNull null
            }
            val w = weightAt(rpm, values[nmot].toDouble(), row) * weightAt(load, values[rl].toDouble(), column)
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
            val input = viewModel.uiState.value.rkwPair!!.first
            val inputLoad = axis(ranged, input.xAxis!!)
            val inputRpm = axis(ranged, input.yAxis!!)
            val points = listOf(7 to 7, 10 to 8).map { (row, col) ->
                assertTrue(inputLoad[col] !in axis(stock, input.xAxis!!), "the log reaches a new breakpoint")
                inputRpm[row] to inputLoad[col]
            }
            correctionLog = correctionLog(log.parentFile, points)

            val done = applyToEveryTable()
            assertTrue(done.startsWith("✓ Applied corrections to "), "the trim batch must write successfully")
            val corrected = draft.readBytes()
            finished?.let {
                assertTrue(draft != it, "the correction opened a new draft")
                assertContentEquals(ranged, it.readBytes(), "the finished revision keeps its bytes")
            }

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
                    val samples = 200 * points.sumOf { (speed, demand) ->
                        weightAt(rpm, speed, row) * weightAt(load, demand, column)
                    }
                    if (samples < 3.0) {
                        assertEquals(before[i], after[i], "an uncorrected cell keeps the resampled bytes")
                    } else {
                        val base = if (finishFirst) before[i] else carried(table, corrected, row, column)
                        assertTrue(
                            abs(after[i] - base * 1.10) <= 1.0,
                            "Table at 0x${table.zAxis.address.toString(16)}, ($row,$column) uses the logged revision's 10% correction",
                        )
                        if (before[i] != after[i]) changed++
                    }
                }
            }
            assertTrue(changed > 0, "some cells are corrected")

            // The same logs again change nothing.
            val commits = fixture.binWriter.commitCount.value
            assertTrue(!viewModel.uiState.value.hasChangeToWrite)
            viewModel.executeBulkApply()
            assertEquals(commits, fixture.binWriter.commitCount.value)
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
    fun `a real log gives different corrections on two stretched load breakpoints`() = onCar(
        "404E", "MED17_1_62_STOCK.bin", "404E_normal.xdf", "/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json",
    ) {
        correctionLog = FuelTrimW3.fixedGridLog(log)
        stretchAfterReadingTheLogs()
        val stretched = draft.readBytes()
        val table = viewModel.uiState.value.rkwPair!!.first
        val load = axis(stretched, table.xAxis!!)
        val rpm = axis(stretched, table.yAxis!!)
        val cells = listOf(7 to 7, 10 to 8)
        val trim = cells.map { (row, column) ->
            assertTrue(load[column] !in axis(stock, table.xAxis!!), "the cell uses a moved breakpoint")
            trimAt(correctionLog, rpm, load, row, column)
        }
        assertTrue(abs(trim[0] - trim[1]) > 0.5, "the two cells receive different corrections")
        assertTrue(applyToEveryTable().startsWith("✓ Applied corrections to "))
        val corrected = draft.readBytes()
        for ((index, cell) in cells.withIndex()) {
            val (row, column) = cell
            val expected = carried(table, corrected, row, column) * (1 + trim[index] / 100)
            val actual = raw(corrected, table.zAxis, row * table.zAxis.columnCount + column)
            assertEquals(expected, actual.toDouble(), 1.0, "corrected stored word at ($row, $column)")
        }
    }

    @Test
    fun `a sample between the old and the new top reaches a column past the old top`() = onCar(
        "404E", "MED17_1_62_STOCK.bin", "404E_normal.xdf", "/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json",
    ) {
        sync()
        await("the logs are analyzed") { it.trimResult != null && it.gridData != null }
        val oldTop = newTop()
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
