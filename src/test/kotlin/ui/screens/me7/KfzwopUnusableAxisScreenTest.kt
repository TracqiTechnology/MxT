package ui.screens.me7

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.preferences.kfzwop.KfzwopPreferences
import domain.math.map.Map3d
import support.GlobalTestStateSnapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * A definition can give KFZWOP breakpoints that no ECU map has (the 2019 551M KP read without an XDF does, until
 * its "(AR ...)" maps are read on the stored axes). The screen then has nothing to calculate: it must say so and
 * offer no write. It used to throw out of composition and take the app down.
 */
@OptIn(ExperimentalTestApi::class)
class KfzwopUnusableAxisScreenTest {

    private lateinit var state: GlobalTestStateSnapshot

    @BeforeTest
    fun capture() {
        state = GlobalTestStateSnapshot.capture()
    }

    @AfterTest
    fun restore() = state.restore()

    private fun axis(id: String, address: Int, count: Int) =
        AxisDefinition(id, 0, address, count, 8, 0, 0, "", "X", "", emptyList())

    @Test
    fun `KFZWOP with a load axis that does not rise is refused with a reason instead of crashing`() = runComposeUiTest {
        val definition = TableDefinition(
            "KFZWOP", "", axis("x", 0x100, 3), axis("y", 0x110, 2),
            AxisDefinition("z", 0, 0x120, 6, 8, 2, 3, "grad KW", "X", "", emptyList())
        )
        val map = Map3d(
            arrayOf(10.0, 3.0, 3.0), arrayOf(440.0, 800.0),
            arrayOf(arrayOf(20.0, 18.0, 16.0), arrayOf(22.0, 20.0, 18.0))
        )
        BinParser.setMapListForTesting(listOf(definition to map))
        KfzwopPreferences.setSelectedMap(definition)

        setContent { ui.screens.kfzwop.KfzwopScreen() }

        onNodeWithText("axes are not strictly increasing", substring = true).assertExists()
        onNodeWithText("Write KFZWOP").assertIsNotEnabled()
    }
}
