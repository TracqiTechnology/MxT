package ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import domain.math.CellEdits
import domain.math.map.Map3d
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.theme.MxtDimens
import ui.theme.TqTheme

/** A map as the file holds it, and beside it the one that is written, to be edited there. [onReset] is there once it was. */
@Composable
internal fun OriginalAndCalculated(
    name: String,
    original: Map3d?,
    calculated: Map3d?,
    onEdited: (Map3d) -> Unit,
    onReset: (() -> Unit)?,
    tag: String,
    modifier: Modifier = Modifier,
    decimals: Int = 2,
    onMapPasted: ((Map3d) -> String?)? = null,
    cellColorProvider: ((row: Int, col: Int) -> Color?)? = null,
    ringed: ((row: Int, col: Int) -> Boolean)? = null,
    edits: CellEdits? = null,
    onTyping: ((UnenteredText<Map3d>?) -> Unit)? = null,
) = TwoTables(
    "$name (Original)", original, "$tag-original", "$name (Calculated, Editable)", calculated, modifier,
    decimals = decimals,
    action = {
        if (edits != null || onReset != null) TypedCellActions(edits?.count ?: 0, tag, onReset)
    }
) {
    MapTable(
        map = it, editable = true, onMapChanged = onEdited, onMapPasted = onMapPasted,
        testTagPrefix = "$tag-calculated", decimals = decimals,
        cellColorProvider = cellColorProvider, ringed = ringed,
        typed = edits?.let { it::isTyped },
        onTyping = onTyping,
    )
}

/** Count and Reset for a calculated map or a table of pinned values. */
@Composable
internal fun TypedCellActions(count: Int, tag: String, onReset: (() -> Unit)?) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (count > 0) {
            Text(
                text = "$count by hand",
                modifier = Modifier.testTag("$tag-by-hand"),
                style = TqTheme.typography.dataSmall,
                color = TqTheme.colors.text3,
                maxLines = 1,
            )
        }
        if (onReset != null) {
            TqOutlineButton("Reset", onReset, Modifier.testTag("$tag-reset"), size = TqButtonSize.SMALL)
        }
    }
}

/** Two maps to compare, neither of them to be edited. */
@Composable
internal fun SideBySideTables(
    inputLabel: String,
    inputMap: Map3d?,
    outputLabel: String,
    outputMap: Map3d?,
    modifier: Modifier = Modifier,
    tag: String = "kfmiop",
    decimals: Int = 2,
    ringed: ((row: Int, col: Int) -> Boolean)? = null,
) = TwoTables(inputLabel, inputMap, "$tag-input", outputLabel, outputMap, modifier, decimals = decimals) {
    MapTable(map = it, editable = false, testTagPrefix = "$tag-output", decimals = decimals, ringed = ringed)
}

@Composable
private fun TwoTables(
    leftTitle: String,
    left: Map3d?,
    leftTag: String,
    rightTitle: String,
    right: Map3d?,
    modifier: Modifier,
    decimals: Int = 2,
    action: @Composable () -> Unit = {},
    rightTable: @Composable (Map3d) -> Unit
) = Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Column(Modifier.weight(1f).fillMaxHeight()) {
        TableTitle(leftTitle, MaterialTheme.colorScheme.onSurfaceVariant)
        if (left != null) MapTable(map = left, editable = false, testTagPrefix = leftTag, decimals = decimals) else Text("No map loaded")
    }
    Column(Modifier.weight(1f).fillMaxHeight()) {
        TableTitle(rightTitle, MaterialTheme.colorScheme.primary, action)
        if (right != null) rightTable(right) else Text("No data")
    }
}

// 28 dp, as the draft bar's actions: a taller Reset takes a row from the table at 1100 x 800.
@Composable
private fun TableTitle(text: String, color: Color, action: @Composable () -> Unit = {}) =
    Row(
        Modifier.fillMaxWidth().height(MxtDimens.sizeButtonXs),
        horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = color,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        action()
    }
