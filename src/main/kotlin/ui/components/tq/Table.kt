package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

/** Table style (design-system.md, "Tables"). */
object TqTableDefaults {
    /** Cell padding 10-12 x 14-16: 11 vertical, 15 horizontal. */
    val CellPadding: PaddingValues = PaddingValues(horizontal = 15.dp, vertical = 11.dp)

    /** Header: kicker style (label-small, tq-text-3 is applied by [TqTableHeaderCell]). */
    val headerStyle: TextStyle
        @Composable get() = TqTheme.typography.labelSmall

    /** Numbers: mono, tabular figures. */
    val numberStyle: TextStyle
        @Composable get() = TqTheme.typography.monoNumbers

    /** Row hairline: rgba(255,255,255,.07) in dark. */
    val rowDivider: Color
        @Composable get() = TqTheme.colors.rowLine
}

/** Header cell in kicker style (uppercase; semantics text stays [text]); [numeric] right-aligns it over a number column. */
@Composable
fun TqTableHeaderCell(text: String, modifier: Modifier = Modifier, numeric: Boolean = false) {
    Box(modifier = modifier.padding(TqTableDefaults.CellPadding)) {
        UppercaseLabel(
            label = text,
            style = TqTableDefaults.headerStyle.let { if (numeric) it.copy(textAlign = TextAlign.End) else it },
            color = TqTheme.colors.text3,
            modifier = if (numeric) Modifier.fillMaxWidth() else Modifier,
        )
    }
}

/** Body cell. [numeric] = mono, right-aligned, tabular figures; otherwise body-medium. */
@Composable
fun TqTableCell(text: String, modifier: Modifier = Modifier, numeric: Boolean = false) {
    val colors = TqTheme.colors
    Text(
        text = text,
        style = if (numeric) TqTableDefaults.numberStyle.copy(textAlign = TextAlign.End) else TqTheme.typography.bodyMedium,
        color = colors.text,
        modifier = modifier.then(if (numeric) Modifier.fillMaxWidth() else Modifier).padding(TqTableDefaults.CellPadding),
    )
}

/** One-pixel row hairline in [TqTableDefaults.rowDivider]. */
@Composable
fun TqTableRowDivider(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth().height(1.dp).background(TqTableDefaults.rowDivider))
}
