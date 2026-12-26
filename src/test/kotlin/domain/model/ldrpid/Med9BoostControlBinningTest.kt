package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.registry.EcuModules
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #323: MED9 stores KFLDRL and KFLDIMX with rpm on x. A logged row has to land in the cell the ECU would read once
 * the maps are turned round for the calculation.
 */
class Med9BoostControlBinningTest {

    private val definitions =
        File("binaries/med9/1K0907115S.xdf").inputStream().use { XdfParser.parseToList(it).second }
    private val tables =
        File("binaries/med9/1K0907115S_STOCK.bin").inputStream().use { BinParser.parseToList(it, definitions) }

    private fun byRpm(name: String): Map3d {
        val stored = EcuModules.forPlatform(EcuPlatform.MED9).mapCatalog.resolveCanonicalMap(name, tables, false)!!.second
        return if (EcuCalibrationSnapshot.isRpmOnXAxis(stored)) Map3d.transpose(stored) else stored
    }

    @Test
    fun `a logged row lands in the MED9 cell of its rpm, duty and pressure`() {
        val kfldrl = byRpm("KFLDRL")
        val kfldimx = byRpm("KFLDIMX")
        // The stock axes: 1000 to 6500 rpm, KFLDRL over 0 to 95 % duty, KFLDIMX over 100 to 1000 hPa.
        assertEquals(1000.0, kfldrl.yAxis.first())
        assertEquals(6500.0, kfldrl.yAxis.last())
        assertEquals(0.0 to 95.0, kfldrl.xAxis.first() to kfldrl.xAxis.last())
        assertEquals(100.0 to 1000.0, kfldimx.xAxis.first() to kfldimx.xAxis.last())
        assertEquals(4000.0, kfldrl.yAxis[10])
        val columns = mapOf(
            Header.RPM_COLUMN_HEADER to 4020.0,
            Header.THROTTLE_PLATE_ANGLE_HEADER to 95.0,
            Header.WASTEGATE_DUTY_CYCLE_HEADER to 61.0,
            Header.BAROMETRIC_PRESSURE_HEADER to 1000.0,
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to 1705.0,
            Header.REQUESTED_PRESSURE_HEADER to 1705.0
        )
        // Ten samples: fewer and KFLDIMX's steady-duty suggestion does not use them.
        val values = columns.mapValues { (_, value) -> List(10) { value } }

        val proposal = BoostControlProposal.propose(
            values, kfldrl, kfldimx,
            BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID, invertThroughKfldrl = true)
        )

        fun filled(counts: Array<IntArray>) =
            counts.flatMapIndexed { row, cells -> cells.indices.filter { cells[it] > 0 }.map { row to it } }
        assertEquals(listOf(10 to 5), filled(proposal.measured.nonLinearSampleCounts))
        assertEquals(60.0, kfldrl.xAxis[5], 1.0)
        assertEquals(705.0 * 0.0145038, proposal.measured.nonLinearOutput.zAxis[10][5], 0.01)
        assertEquals(700.0, kfldimx.xAxis[5], 25.0)
        assertEquals(listOf(10 to 5), filled(proposal.kfldimxSampleCounts))
    }
}
