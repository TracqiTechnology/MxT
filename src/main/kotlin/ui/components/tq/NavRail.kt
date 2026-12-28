package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ui.theme.MxtDimens
import ui.theme.TqTheme

/** Nav rail measurements (design-system.md, "Nav rail"). */
object TqNavDefaults {
    /** Rail width, within the design's ~220-248 px. The rail container is `TqTheme.colors.nav` at 92 % with a right hairline. */
    val Width: Dp = MxtDimens.sizeRail

    /** Item minimum height. */
    val ItemMinHeight: Dp = 40.dp
}

/**
 * Nav rail item: at least 40 px high, radius 16; the active one has a violet 15 % background and
 * tq-text; others tq-text-2. Body 14 px 600 label. `Role.Tab`, selectable, carries [label].
 */
@Composable
fun NavRailItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = TqTheme.colors
    val textColor = when {
        !enabled -> colors.text3.copy(alpha = 0.5f)
        selected -> colors.text
        else -> colors.text2
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = TqNavDefaults.ItemMinHeight)
            .clip(RoundedCornerShape(16.dp))
            .background(if (selected) colors.violetFill else Color.Transparent)
            .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = textColor)
        }
        Text(
            text = label,
            style = TqTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = textColor,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}

/**
 * Nested nav item (the design's car sub-items): mono 12 px 600, indented 18 px, with a 1 px violet
 * 35 % line on its left. Selected: violet 15 % background and tq-text.
 */
@Composable
fun NavRailSubItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = TqTheme.colors
    val textColor = when {
        !enabled -> colors.text3.copy(alpha = 0.5f)
        selected -> colors.text
        else -> colors.text2
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 18.dp)
            .drawBehind {
                drawRect(colors.violetLine, topLeft = Offset.Zero, size = Size(density, size.height))
            }
            .padding(start = 6.dp)
            .heightIn(min = TqNavDefaults.ItemMinHeight)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) colors.violetFill else Color.Transparent)
            .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            style = TqTheme.typography.labelMedium,
            color = textColor,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}
