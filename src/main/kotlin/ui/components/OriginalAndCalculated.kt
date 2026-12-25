package ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.math.map.Map3d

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
    onMapPasted: ((Map3d) -> String?)? = null,
    cellColorProvider: ((row: Int, col: Int) -> Color?)? = null,
    ringed: ((row: Int, col: Int) -> Boolean)? = null
) = TwoTables(
    "$name (Original)", original, "$tag-original", "$name (Calculated, Editable)", calculated, modifier,
    action = {
        if (onReset != null) TextButton(onReset, Modifier.fillMaxHeight().testTag("$tag-reset"), contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text("Reset")
        }
    }
) {
    MapTable(
        map = it, editable = true, onMapChanged = onEdited, onMapPasted = onMapPasted,
        testTagPrefix = "$tag-calculated", cellColorProvider = cellColorProvider, ringed = ringed
    )
}

/** Two maps to compare, neither of them to be edited. */
@Composable
internal fun SideBySideTables(
    inputLabel: String,
    inputMap: Map3d?,
    outputLabel: String,
    outputMap: Map3d?,
    modifier: Modifier = Modifier,
    tag: String = "kfmiop"
) = TwoTables(inputLabel, inputMap, "$tag-input", outputLabel, outputMap, modifier) {
    MapTable(map = it, editable = false, testTagPrefix = "$tag-output")
}

@Composable
private fun TwoTables(
    leftTitle: String,
    left: Map3d?,
    leftTag: String,
    rightTitle: String,
    right: Map3d?,
    modifier: Modifier,
    action: @Composable () -> Unit = {},
    rightTable: @Composable (Map3d) -> Unit
) = Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Column(Modifier.weight(1f).fillMaxHeight()) {
        TableTitle(leftTitle, MaterialTheme.colorScheme.onSurfaceVariant)
        if (left != null) MapTable(map = left, editable = false, testTagPrefix = leftTag) else Text("No map loaded")
    }
    Column(Modifier.weight(1f).fillMaxHeight()) {
        TableTitle(rightTitle, MaterialTheme.colorScheme.primary, action)
        if (right != null) rightTable(right) else Text("No data")
    }
}

// 28 dp, as the draft bar's actions: a taller Reset takes a row from the table at 1100 x 800.
@Composable
private fun TableTitle(text: String, color: Color, action: @Composable () -> Unit = {}) =
    Row(Modifier.fillMaxWidth().height(28.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.labelMedium, color = color)
        action()
    }
