package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SuggestedMaps
import org.junit.jupiter.api.Tag
import support.TestCarFixture
import ui.screens.optimizer.SignalChainTab
import kotlin.test.Test
import kotlin.test.assertEquals
import support.runReplayUiTest

/**
 * #254, the third reason of the empty Changes plate: the logs have WOT rows, every map is assigned, and no map's
 * suggestion differs from what the BIN holds. No public log reaches this through the screen, so the plate is
 * drawn from a result made by hand: one WOT row and a KFLDIMX whose suggestion equals the table it came from.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerChangesNoCellTest {

    private fun unchangedKfldimx(): MapDelta {
        val x = arrayOf(125.0, 250.0)
        val y = arrayOf(1000.0, 2000.0)
        fun map() = Map3d(x, y, arrayOf(arrayOf(10.0, 20.0), arrayOf(30.0, 40.0)))
        return MapDelta.build("KFLDIMX", map(), map(), Array(2) { IntArray(2) })
    }

    private val result = OptimizerCalculator.OptimizerResult(
        suggestedKfldrl = null, suggestedKfldimx = null, kfpbrkMultipliers = null,
        pressureErrors = emptyList(), loadErrors = emptyList(), warnings = emptyList(),
        wotEntries = listOf(
            OptimizerCalculator.WotLogEntry(
                rpm = 3000.0, requestedLoad = 150.0, actualLoad = 140.0, requestedMap = 1800.0, actualMap = 1750.0,
                barometricPressure = 1000.0, wgdc = 60.0, throttleAngle = 90.0
            )
        ),
        suggestedMaps = SuggestedMaps(kfldimx = unchangedKfldimx())
    )

    @Test
    fun `a result no map of which changes a cell says so`() = TestCarFixture().use { fixture ->
        runReplayUiTest {
            setContent { fixture.ProvideKoin { SignalChainTab(result, EcuPlatform.ME7, hasVeTab = true, onOpenTab = {}) } }
            waitForIdle()
            assertEquals("No corrections to write: no map's suggestion changes a cell.", textOfTag("opt-changes-empty"))
        }
    }

    @Test
    fun `with KFURL defined twice the plate says KFPBRK waits for an assignment in Setup`() = TestCarFixture().use { fixture ->
        runReplayUiTest {
            setContent { fixture.ProvideKoin { SignalChainTab(result, EcuPlatform.ME7, hasVeTab = true, onOpenTab = {}, kfurlDefinedTwice = true) } }
            waitForIdle()
            assertEquals(
                "No corrections to write: no map's suggestion changes a cell. KFPBRK is not suggested until a KFURL is assigned in Setup.",
                textOfTag("opt-changes-empty")
            )
        }
    }
}
