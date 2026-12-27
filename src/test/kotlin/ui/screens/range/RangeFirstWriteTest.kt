package ui.screens.range

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.WriteTarget
import di.MxTKoin
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Range on the real store with no draft open: the first write opens the next revision from the one on screen. */
@RequiresPrivateTestData
class RangeFirstWriteTest {

    private class Car(val fixture: TestCarFixture, val range: RangeViewModel, val r0: File) {
        val stock: ByteArray = r0.readBytes()

        fun await(what: String, condition: (RangeUiState) -> Boolean): RangeUiState = runBlocking {
            try {
                withTimeout(120_000) { range.uiState.first(condition) }
            } catch (e: Exception) {
                val state = range.uiState.value
                throw AssertionError("$what: ${state.reason} ${state.writeOutcome} ${state.rows}", e)
            }
        }

        fun row(id: String) = range.uiState.value.rows.first { it.id == id }

        fun select(id: String): RangeSelectionUi {
            range.select(id)
            return await("$id is selected") { it.selected?.id == id }.selected!!
        }

        fun ask(): RangePendingWrite {
            range.requestWrite()
            return await("Range asks") { it.pending != null }.pending!!
        }

        fun answerYes(): BinWriteOutcome {
            range.confirmWrite()
            return await("Yes is answered") { it.writeOutcome != null }.writeOutcome!!
        }

        /** A row typed by hand for [id]: the proposed one with the breakpoint below the top moved down. */
        fun typeRow(id: String): List<Double> {
            val rows = select(id).breakpoints.first()
            val step = 3.0 / 128 // what one count of the load axes is, per their equation
            val typed = rows.new.toMutableList()
            val at = typed.lastIndex - 1
            typed[at] = floor((typed[at - 1] + typed[at]) / 2 / step) * step
            range.setBreakpoints(id, rows.keys, typed)
            await("$id shows the typed row") { it.selected?.breakpoints?.firstOrNull()?.new == typed }
            return typed
        }
    }

    private fun onCar(test: Car.() -> Unit) {
        val log = PrivateTestData.resource("logs/2025-01-21_16.24.32_log(1).csv")
        val logCopy = log.copyTo(File(Files.createTempDirectory("mxt-first-write").toFile(), log.name))
        TestCarFixture().use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
                xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
            )
            fixture.controller.openRevision(0)
            val r0 = opened.r0Bin!!
            fixture.awaitCalibrationState { it.mapSource == r0 && it.tables.isNotEmpty() }
            fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DAZA.mxtprofile.json")
            val context = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "range-first-write")
            val range = scope.get<RangeViewModel> { parametersOf(context) }
            try {
                val car = Car(fixture, range, r0)
                range.syncLogs(logCopy.name, listOf(logCopy))
                car.await("the log runs past four axes") { it.rows.count { row -> row.ticked } == 4 && it.reason == null }
                car.test()
            } finally {
                range.close()
                scope.close()
            }
        }
    }

    private fun draftOpen(car: Car) = assertIs<WriteTarget.ToDraft>(car.fixture.binWriter.resolveWriteTarget()).draft

    @Test
    fun `with no draft the question names the next revision and Yes creates it with exactly the shown batch`() = onCar {
        assertIs<WriteTarget.ToNewDraft>(fixture.binWriter.resolveWriteTarget())
        val question = ask()
        assertTrue(question.title.endsWith(" to Rev. 1?"), question.title)
        assertEquals(BinWriteOutcome.Success, answerYes())

        val draft = draftOpen(this)
        assertEquals(1 to 0, draft.number to draft.parent)
        // What the question showed, written by hand into a copy of the revision it was worked out from.
        val expected = File.createTempFile("range-expected", ".bin").apply { writeBytes(stock); deleteOnExit() }
        fixture.binWriter.writeBatchToFile(expected, question.batch)
        assertContentEquals(expected.readBytes(), draft.binFile.readBytes())
        assertContentEquals(stock, r0.readBytes())
    }

    @Test
    fun `a draft opened while the question was open is not written and the page says why`() = onCar {
        ask()
        val draft = fixture.openDraft()
        fixture.awaitCalibrationState { !it.isReading && !it.isRereadPending && it.mapSource == draft.binFile }

        assertEquals(BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED), answerYes())

        assertContentEquals(stock, draft.binFile.readBytes())
        assertNull(range.uiState.value.pending)
    }

    @Test
    fun `what was chosen for an axis that did not move survives Range's own first write`() = onCar {
        listOf("ignition-load", "lambda-target-load", "fuel-mass-rpm").forEach { range.setTicked(it, false) }
        val ignition = typeRow("ignition-load")
        range.setTop("lambda-target-load", "300")
        // Below what the log reaches, so once it is written there is something to propose again.
        range.setTop("fuel-mass-load", "420")
        await("the lower top is taken") { state -> state.rows.first { it.id == "fuel-mass-load" }.newTop == 420.0 }
        val mass = typeRow("fuel-mass-load")
        val oldTop = row("fuel-mass-load").fileTop!!

        ask()
        assertEquals(BinWriteOutcome.Success, answerYes())
        await("the draft is read") { state -> state.rows.first { it.id == "fuel-mass-load" }.fileTop!! > oldTop }

        assertFalse(row("ignition-load").ticked, "ignition stays unticked")
        assertFalse(row("lambda-target-load").ticked, "lambda target stays unticked")
        assertFalse(row("fuel-mass-rpm").ticked, "rpm stays unticked")
        assertEquals(300.0, row("lambda-target-load").newTop)
        assertEquals(ignition, select("ignition-load").breakpoints.first().new)
        // The axis that was written holds what was typed, and what was typed for it is gone: the log is proposed for.
        val written = select("fuel-mass-load").breakpoints.first()
        assertEquals(mass, written.old)
        assertTrue(written.new.last() > 420.0, "proposed: ${written.new}")
        assertTrue(row("fuel-mass-load").ticked)
    }

    @Test
    fun `what was chosen survives a first write made by another page`() = onCar {
        range.setTicked("ignition-load", false)
        val ignition = typeRow("ignition-load")
        range.setTop("lambda-target-load", "300")
        await("the typed top is taken") { state -> state.rows.first { it.id == "lambda-target-load" }.newTop == 300.0 }
        val (definition, map) = owner("ignition-load")
        val shown = select("ignition-load").preview!!.zAxis[0][0]
        val changed = Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { r -> map.zAxis[r].clone() })
        changed.zAxis[0][0] -= 0.75

        assertEquals(
            BinWriteOutcome.Success,
            fixture.binWriter.writeToDraft(definition, changed, fixture.binWriter.resolveWriteTarget()),
        )
        val draft = draftOpen(this)
        fixture.awaitCalibrationState { !it.isReading && !it.isRereadPending && it.mapSource == draft.binFile }
        await("the page has the draft's maps") { state ->
            state.selected?.preview?.zAxis?.get(0)?.get(0).let { it != null && it != shown }
        }

        assertFalse(row("ignition-load").ticked, "ignition stays unticked")
        assertEquals(300.0, row("lambda-target-load").newTop)
        assertEquals(ignition, select("ignition-load").breakpoints.first().new)
    }

    /** The first map the definition reads off the [id] row's axis, as the page's owner label names it. */
    private fun Car.owner(id: String): Pair<TableDefinition, Map3d> {
        val name = select(id).breakpoints.first().owner
        return fixture.tables.first { it.first.tableName == name }
    }
}
