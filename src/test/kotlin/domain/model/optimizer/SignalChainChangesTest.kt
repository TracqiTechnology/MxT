package domain.model.optimizer

import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * "Changes for draft" offers only maps the analysis would actually change: a suggestion equal to
 * the BIN (no changed cell) is not a change to write.
 */
class SignalChainChangesTest {

    private val x = arrayOf(1000.0, 2000.0)
    private val y = arrayOf(10.0, 20.0)

    private fun map(vararg rows: Array<Double>) = Map3d(x, y, arrayOf(*rows))

    private fun delta(name: String, current: Map3d, suggested: Map3d) =
        MapDelta.build(name, current, suggested, Array(2) { IntArray(2) })

    private fun result(maps: SuggestedMaps) = OptimizerCalculator.OptimizerResult(
        suggestedKfldrl = null, suggestedKfldimx = null, kfpbrkMultipliers = null,
        pressureErrors = emptyList(), loadErrors = emptyList(), warnings = emptyList(),
        wotEntries = emptyList(), suggestedMaps = maps, ldrxnTarget = 100.0, toleranceMbar = 30.0
    )

    @Test
    fun `a map whose suggestion equals the BIN is not offered, one with a changed cell is`() {
        val bin = map(arrayOf(50.0, 60.0), arrayOf(70.0, 80.0))
        val unchanged = delta("KFLDIMX", bin, map(arrayOf(50.0, 60.0), arrayOf(70.0, 80.0)))
        val oneCell = delta("KFMIOP", bin, map(arrayOf(50.0, 60.0), arrayOf(70.0, 82.5)))
        assertEquals(0, unchanged.cellsModified)
        assertEquals(1, oneCell.cellsModified)

        val offered = SignalChain.changes(result(SuggestedMaps(kfldimx = unchanged, kfmiop = oneCell)))

        assertEquals(listOf(SignalChain.MapKey.KFMIOP), offered.map { it.key })
    }

    @Test
    fun `nothing is offered when no suggested map changes a cell`() {
        val bin = map(arrayOf(50.0, 60.0), arrayOf(70.0, 80.0))
        val unchanged = delta("KFLDIMX", bin, Map3d(bin))

        assertEquals(emptyList(), SignalChain.changes(result(SuggestedMaps(kfldimx = unchanged))))
    }
}
