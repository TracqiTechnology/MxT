package ui.screens.torquetiming

import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeQuantity
import domain.model.range.RangeSpec
import domain.model.range.RangeStorageKey
import domain.model.range.RangeSyntheticBin
import domain.model.sharedaxis.AxisFamilies
import org.junit.jupiter.api.Test
import ui.screens.torquetiming.med17.Med17TorqueEdits
import ui.screens.torquetiming.med17.Med17TorqueTick
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Med17TorqueControlsTest {
    private val bin = RangeSyntheticBin()
    private val load = bin.axis("x", 0x30, listOf(20, 40, 60, 80, 100, 120))
    private val rpm = bin.axis("y", 0x50, listOf(1000, 2000, 3000))
    private val lambda = bin.axis("x", 0x60, listOf(20, 40, 60, 80, 100, 120))
    private val lambdaRpm = bin.axis("y", 0x70, listOf(1000, 2000, 3000))
    private val timings = List(3) { List(6) { 10 } }
    private val first = bin.map("IGN KFZW", 0x200, load, rpm, timings, unit = "Grad KW")
    private val second = bin.map("IGN KFZW_2", 0x240, load, rpm, timings, unit = "Grad KW")
    private val target = bin.map("LAMBDA KFLBTS", 0x280, lambda, lambdaRpm, List(3) { List(6) { 100 } }, perCount = 0.01)
    private val spec = RangeSpec(
        listOf(
            RangeSyntheticBin.row("ignition-load", RangeAnchorAxis.X, first.tableName),
            RangeSyntheticBin.row("lambda-target-load", RangeAnchorAxis.X, target.tableName),
        ),
        RangeSyntheticBin::kindByName,
    )
    private val cal = bin.calibration().let {
        it.copy(axisFamilies = AxisFamilies(it.tables, isIgnition = { def -> def == first || def == second }))
    }

    @Test
    fun `ignition defaults depend on the file load ceiling and lambda starts off`() {
        val edits = Med17TorqueEdits()
        val unchanged = edits.controls(cal, spec, 120.0, 120.0, false, null, bin.gateway())
        assertFalse(unchanged.ignition)
        assertFalse(unchanged.lambda)
        assertEquals(2, unchanged.axes.rows.ignitionCount)
        assertEquals(1, unchanged.axes.rows.lambdaCount)

        val on = edits.controls(cal, spec, 120.0, 160.0, false, null, bin.gateway())
        assertTrue(on.ignition)
        // A flat timing map has zero interpolation loss on either row. The ranked row keeps
        // the bottom three points and the old top, with the halfway point between the two tops.
        assertEquals(listOf(20.0, 40.0, 60.0, 120.0, 140.0, 160.0), on.ignitionRow(first, RangeQuantity.LOAD))
        assertFalse(on.lambda)
        assertTrue(RangeStorageKey(lambda) !in on.axes.replacements)

        val short = edits.controls(cal, spec, 125.0, 160.0, false, null, bin.gateway())
        assertFalse(short.ignition)
        assertTrue(short.axes.replacements.isEmpty())
        edits.toggle(Med17TorqueTick.IGNITION, true)
        assertTrue(edits.controls(cal, spec, 125.0, 160.0, false, null, bin.gateway()).ignition)
    }

    @Test
    fun `typing an ignition breakpoint enables the tick and unticking restores both rows`() {
        val edits = Med17TorqueEdits()
        val requestedRpm = listOf(1000.0, 2200.0, 3000.0)
        val fileLoad = listOf(20.0, 40.0, 60.0, 80.0, 100.0, 120.0)
        edits.controls(cal, spec, 125.0, 160.0, false, null, bin.gateway())
        edits.type(RangeStorageKey(rpm), requestedRpm)
        val typed = edits.controls(cal, spec, 125.0, 160.0, false, null, bin.gateway())
        assertTrue(typed.ignition)
        assertEquals(requestedRpm, typed.ignitionRow(second, RangeQuantity.RPM))
        assertEquals(fileLoad, typed.ignitionRow(first, RangeQuantity.LOAD))
        assertEquals(setOf(RangeStorageKey(rpm)), typed.axes.replacements.keys)
        assertNotNull(typed.axes.anchors.singleOrNull())

        edits.toggle(Med17TorqueTick.IGNITION, false)
        val off = edits.controls(cal, spec, 125.0, 160.0, false, null, bin.gateway())
        assertFalse(off.ignition)
        assertEquals(listOf(1000.0, 2000.0, 3000.0), off.ignitionRow(first, RangeQuantity.RPM))
        assertEquals(fileLoad, off.ignitionRow(first, RangeQuantity.LOAD))
    }

    @Test
    fun `lambda and ignition load both extend while an rpm breakpoint is typed`() {
        val edits = Med17TorqueEdits()
        val typedRpm = listOf(1000.0, 2200.0, 3000.0)
        edits.type(RangeStorageKey(rpm), typedRpm)
        edits.toggle(Med17TorqueTick.LAMBDA, true)

        val choice = edits.controls(cal, spec, 120.0, 160.0, false, null, bin.gateway())
        assertEquals(
            mapOf(
                RangeStorageKey(load) to listOf(20.0, 40.0, 60.0, 120.0, 140.0, 160.0),
                RangeStorageKey(rpm) to typedRpm,
                RangeStorageKey(lambda) to listOf(20.0, 40.0, 60.0, 120.0, 140.0, 160.0),
            ),
            choice.axes.replacements,
        )
        assertEquals(setOf(first, target), choice.axes.anchors.map { it.first }.toSet())
    }

    @Test
    fun `an rpm breakpoint typed after a raised Max Load keeps the proposed load row`() {
        val edits = Med17TorqueEdits()
        val typedRpm = listOf(1000.0, 2200.0, 3000.0)
        edits.controls(cal, spec, 120.0, 160.0, false, null, bin.gateway())
        edits.type(RangeStorageKey(rpm), typedRpm)

        val choice = edits.controls(cal, spec, 120.0, 160.0, false, null, bin.gateway())
        assertEquals(listOf(20.0, 40.0, 60.0, 120.0, 140.0, 160.0), choice.ignitionRow(first, RangeQuantity.LOAD))
        assertEquals(typedRpm, choice.ignitionRow(first, RangeQuantity.RPM))
        assertEquals(setOf(RangeStorageKey(load), RangeStorageKey(rpm)), choice.axes.replacements.keys)
    }

    @Test
    fun `an rpm breakpoint typed with Max Load unchanged leaves a load axis that stops short`() {
        val edits = Med17TorqueEdits()
        val typedRpm = listOf(1000.0, 2200.0, 3000.0)
        edits.type(RangeStorageKey(rpm), typedRpm)

        val choice = edits.controls(cal, spec, 125.0, 125.0, false, null, bin.gateway())
        assertTrue(choice.ignition)
        assertEquals(mapOf(RangeStorageKey(rpm) to typedRpm), choice.axes.replacements)
    }

    @Test
    fun `a load row typed after a raised Max Load is the row that is written`() {
        val edits = Med17TorqueEdits()
        val typedLoad = listOf(20.0, 40.0, 60.0, 90.0, 130.0, 160.0)
        edits.controls(cal, spec, 120.0, 160.0, false, null, bin.gateway())
        edits.type(RangeStorageKey(load), typedLoad)

        val choice = edits.controls(cal, spec, 120.0, 160.0, false, null, bin.gateway())
        assertEquals(mapOf(RangeStorageKey(load) to typedLoad), choice.axes.replacements)
    }

    @Test
    fun `an rpm breakpoint typed after the tick was set by hand keeps the stretched load row`() {
        val edits = Med17TorqueEdits()
        val typedRpm = listOf(1000.0, 2200.0, 3000.0)
        edits.toggle(Med17TorqueTick.IGNITION, true)
        // The file's axis stops at 120 % under a Max Load of 125 %: the tick takes its top there.
        val ticked = edits.controls(cal, spec, 125.0, 125.0, false, null, bin.gateway()).ignitionRow(first, RangeQuantity.LOAD)
        assertEquals(125.0, ticked?.last())
        edits.type(RangeStorageKey(rpm), typedRpm)

        val choice = edits.controls(cal, spec, 125.0, 125.0, false, null, bin.gateway())
        assertEquals(ticked, choice.ignitionRow(first, RangeQuantity.LOAD))
        assertEquals(typedRpm, choice.ignitionRow(first, RangeQuantity.RPM))
    }
}
