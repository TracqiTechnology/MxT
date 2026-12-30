package ui.screens.ldrpid

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.ldrpid.FixedDutyRevision
import domain.model.ldrpid.LdrpidCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class FixedDutyProductsTest {
    @Test
    fun `absolute base boost keeps the ambient paired with its rpm despite duplicate breakpoints`() {
        val actual = assertNotNull(finishedSweep().sweepProducts()[FixedDutyMap.CUT]).zAxis
        // The last 2000 rpm row gives 1350 hPa absolute, and 3000 rpm gives 1400 hPa.
        // The 1000 hPa request is below both (base minus 500); 1500 hPa is above both (350).
        assertContentEquals(arrayOf(850.0, 350.0), actual[0])
        assertContentEquals(arrayOf(900.0, 350.0), actual[1])
    }

    @Test
    fun `resolving maps ignores KFTVLDREW and infers missing cut name from baseBoost only`() {
        val axis = AxisDefinition("z", 0, 0x100, 2, 8, 2, 2, "hPa", "10 * X", "X", emptyList())
        val drl = TableDefinition("KFLDRL", "", axis, null, axis) to
            Map3d(arrayOf(0.0, 10.0), arrayOf(2000.0, 3000.0), Array(2) { arrayOf(0.0, 10.0) })
        val fallback = TableDefinition("KFTVLDREW", "", axis, null, axis) to
            Map3d(arrayOf(1400.0, 2000.0), arrayOf(2000.0, 3000.0), Array(2) { arrayOf(8.0, 30.0) })
        val resolved = BoostRunMaps.resolve(listOf(drl, fallback), drl, hack5120 = false)
        assertEquals("KFDLULS", resolved.missingCutName)
        val symbols = finishedSweep().sweepProducts().keys.map { it.symbol }
        assertEquals(listOf("KFDLULS"), symbols)
    }

    @Test
    fun `a typed 5120 baseline reaches the cut map in physical pressure exactly once`() {
        val stock = finishedSweep()
        val proposal = stock.proposal!!
        val curve = proposal.sweepCurve!!
        val halfCurve = curve.copy(older = curve.older.mapValues { (_, cells) ->
            cells.map { it?.copy(boost = it.boost / 2.0, ambient = it.ambient / 2.0) }
        })
        // The tuner entered 500 physical hPa. The measured edit stores 250 in the ECU's units.
        val scaled = stock.copy(
            fixedDuty = stock.fixedDuty!!.copy(pressureHpaPerUnit = 2.0),
            proposal = proposal.copy(sweepCurve = halfCurve, pressureUnit = 0.5),
            measuredBaselineEdits = mapOf(2000.0 to 250.0),
        )
        val cut = assertNotNull(scaled.sweepProducts()[FixedDutyMap.CUT])
        // At the later 2000 rpm breakpoint ambient is 950, so base is 1450 and the 1000 hPa cell is base minus 500.
        assertEquals(950.0, cut.zAxis[0][0])
    }

    private fun finishedSweep(): LdrpidUiState {
        val rpm = arrayOf(2000.0, 2000.0, 3000.0)
        val duty = arrayOf(0.0, 10.0)
        val drl = Map3d(duty, rpm, Array(3) { arrayOf(0.0, 10.0) })
        val imx = Map3d(arrayOf(100.0, 150.0), rpm, Array(3) { arrayOf(20.0, 40.0) })
        val axis = AxisDefinition("z", 0, 0x100, 2, 8, 2, 2, "hPa", "10 * X", "X", emptyList())
        val definition = TableDefinition("KFDLULS", "", axis, null, axis)
        val cut = Map3d(arrayOf(1000.0, 1500.0), arrayOf(2000.0, 3000.0), Array(2) { arrayOf(600.0, 600.0) })
        val cutMap = BoostRunMaps.CutMap("KFDLULS", definition to cut, BoostRunMaps.CutKind.OVER_REQUEST_BY_RPM_AND_REQUEST)
        val maps = BoostRunMaps(
            TableDefinition("KFLDRL", "", null, null, axis) to drl,
            cutMap, null, null, null, null, null, null
        )
        val snapshot = FixedDutyRevision.Snapshot(0, null, maps)
        val curve = FixedDutyMeasurements.Curve(
            rpm = rpm,
            held = emptyMap(),
            older = mapOf(0 to listOf(
                FixedDutyMeasurements.Cell(400.0, 900.0, 4),
                FixedDutyMeasurements.Cell(400.0, 950.0, 4),
                FixedDutyMeasurements.Cell(400.0, 1000.0, 4)
            )),
            nativeDuties = duty
        )
        return LdrpidUiState(
            fixedDuty = FixedDutyContext(maps, FixedDutyRevision.Resolution(snapshot, null, null), 0, false, false, 1.0, 1.0),
            proposal = BoostControlProposal.Proposal(
                BoostControlMode.BOSCH_LINEARIZED_PID,
                LdrpidCalculator.LdrpidResult(drl, drl, drl, imx),
                drl, imx, false, false, null, null, emptyArray(), emptyArray(), 0, false,
                sweepCurve = curve
            )
        )
    }
}
