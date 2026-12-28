package ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import domain.math.map.Map3d
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MapTableCellWidthTest {
    /** KFTARX of the 551M has six characters in most cells. The handoff pads a cell by 4 dp on each side. */
    @Test
    fun `a six character value keeps clear of the edges of its cell`() {
        val values = listOf("1.0399", "0.9766", "0.8516")
        val map = Map3d(
            arrayOf(-20.25, 0.0, 120.0), arrayOf(2500.0), arrayOf(values.map { it.toDouble() }.toTypedArray())
        )
        for (fontScale in listOf(1f, 1.5f)) runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    MxTTheme {
                        MapTable(map = map, editable = true, decimals = 4, ringed = { _, _ -> true }, typed = { _, c -> c == 0 })
                    }
                }
            }
            for ((column, value) in values.withIndex()) {
                val tag = "map-cell-0-$column"
                val cell = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
                val text = onNode(hasText(value) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                val room = minOf(text.left - cell.left, cell.right - text.right)
                assertTrue(room >= 3.5f, "$value has $room px beside it at text size $fontScale")
            }
        }
    }
}
