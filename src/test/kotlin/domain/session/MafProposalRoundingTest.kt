package domain.session

import data.adapter.FileBinWriteGateway
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopFuelingCorrection
import domain.model.closedloopfueling.ClosedLoopSample
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class MafProposalRoundingTest {

    private fun axis(name: String, equation: String) = AxisDefinition(name, 0, 0x100, 8, 8, 1, 8, "-", equation, "X", emptyList())
    private fun definition(name: String, equation: String) = TableDefinition(name, "", axis("x", "X"), axis("y", "X"), axis("z", equation))
    private fun curve() = Map3d(arrayOf(0.0), arrayOf(1.0, 3.0), arrayOf(arrayOf(100.0), arrayOf(300.0)))

    @Test
    fun `a KFKHFM cell is proposed at the nearest count, rounded once`() {
        val kfkhfm = definition("KFKHFM", "X/128") to
            Map3d(arrayOf(30.0, 60.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        // MLHFM does not move, so the cell is 1.0 x the trim factor: 130.2 counts of 1/128.
        val closed = ClosedLoopFuelingCorrection(
            curve(), curve(), curve(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(),
            samples = List(50) { ClosedLoopSample(2.0, 2000.0, 30.0, 130.2 / 128) },
        )

        val proposal = proposeMafMaps(
            FileBinWriteGateway(), MafTables(kfkhfm = kfkhfm), definition("MLHFM", "0.1*X"), curve(), null, curve(),
            closed, emptyList(), 0.0, MafTypedCells(), null,
        )

        assertEquals(130.0 / 128, proposal.kfkhfm!!.zAxis[0][0], 1e-12)
    }
}
