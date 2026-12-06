package ui.screens.projects

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.model.EcuPlatform
import ui.components.StabilityBadge

/**
 * The one place the customer / car / revision screens and the rail get their look from.
 *
 * Everything here maps to the app's current [MaterialTheme] palette and type scale. When the
 * design tokens, fonts and shared components arrive (the Theme member), only this file changes:
 * no colour, type style, shape or chip is defined anywhere else in `ui.screens.projects` or the rail.
 *
 * The slots carry the Theme member's names so the switch is mechanical: [Plate], [Kicker],
 * [TqPrimaryButton], [TqOutlineButton], [StatusDot]; [FamilyChip] and [TierChip] become `TqChip` /
 * `StabilityBadge`, the rail rows `NavRailItem` / `NavRailSubItem`, the search and name fields
 * `TqSearchField` / `TqPillField`. Nothing of Theme's is copied here.
 */
@Immutable
class ProjectColors(
    val page: Color,
    val plate: Color,
    val border: Color,
    val text: Color,
    val text2: Color,
    val text3: Color,
    /** The main action (amber). */
    val primary: Color,
    val onPrimary: Color,
    /** The revision on the car (lime). */
    val onTheCar: Color,
    /** A next step waiting (amber dot). */
    val attention: Color,
    val bad: Color,
    val selected: Color,
)

@Composable
fun projectColors(): ProjectColors = MaterialTheme.colorScheme.let {
    ProjectColors(
        page = it.background,
        plate = it.surfaceContainer,
        border = it.outlineVariant,
        text = it.onSurface,
        text2 = it.onSurfaceVariant,
        text3 = it.outline,
        primary = it.primaryContainer,
        onPrimary = it.onPrimaryContainer,
        onTheCar = it.tertiary,
        attention = it.primaryContainer,
        bad = it.error,
        selected = it.secondaryContainer,
    )
}

object ProjectType {
    /** H1 of a screen. */
    @Composable fun h1(): TextStyle = MaterialTheme.typography.titleLarge.copy(fontSize = 28.sp)
    @Composable fun title(): TextStyle = MaterialTheme.typography.titleMedium
    @Composable fun body(): TextStyle = MaterialTheme.typography.bodyMedium
    @Composable fun small(): TextStyle = MaterialTheme.typography.bodySmall
    /** A file name, a path, a meta line. */
    @Composable fun mono(): TextStyle = MaterialTheme.typography.bodyMedium
    @Composable fun kicker(): TextStyle = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
}

val ProjectPlateShape = RoundedCornerShape(12.dp)
val ProjectPillShape = RoundedCornerShape(50)

enum class PlateVariant { Normal, Highlighted, Amber }

/** A bordered surface holding a group of rows or a form. */
@Composable
fun Plate(
    modifier: Modifier = Modifier,
    variant: PlateVariant = PlateVariant.Normal,
    onClick: (() -> Unit)? = null,
    contentPadding: Dp = 20.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = projectColors()
    val border = if (variant == PlateVariant.Normal) c.border else c.primary
    val color = if (variant == PlateVariant.Amber) c.selected else c.plate
    val body: @Composable () -> Unit = { Column(Modifier.padding(contentPadding), content = content) }
    if (onClick == null) {
        Surface(modifier = modifier, shape = ProjectPlateShape, color = color, border = BorderStroke(1.dp, border), content = body)
    } else {
        Surface(onClick = onClick, modifier = modifier, shape = ProjectPlateShape, color = color, border = BorderStroke(1.dp, border), content = body)
    }
}

/** A small label in capitals; [trailing] follows it on the same line (a tier chip, say). */
@Composable
fun Kicker(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = projectColors().text3,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val label: @Composable () -> Unit = {
        Text(
            text = text.uppercase(), style = ProjectType.kicker(), color = color,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
    if (trailing == null) {
        Box(modifier) { label() }
    } else {
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            label()
            trailing()
        }
    }
}

enum class ChipKind { Ok, Warn, Bad, Info, Neutral }

/** A short word in a chip (the ECU family's name, for one). */
@Composable
fun TqChip(text: String, kind: ChipKind = ChipKind.Neutral, modifier: Modifier = Modifier, small: Boolean = false) {
    val c = projectColors()
    val tone = when (kind) {
        ChipKind.Ok -> c.onTheCar
        ChipKind.Warn -> c.primary
        ChipKind.Bad -> c.bad
        ChipKind.Info, ChipKind.Neutral -> c.text2
    }
    Surface(modifier = modifier, shape = ProjectPillShape, color = Color.Transparent, border = BorderStroke(1.dp, if (kind == ChipKind.Neutral) c.border else tone)) {
        Text(
            text = text,
            style = (if (small) ProjectType.small() else ProjectType.small()).copy(fontWeight = FontWeight.Bold),
            color = tone, maxLines = 1,
            modifier = Modifier.padding(horizontal = if (small) 8.dp else 10.dp, vertical = 2.dp),
        )
    }
}

/** The family's stability tier (nothing for Stable). */
@Composable
fun TierChip(family: EcuPlatform, modifier: Modifier = Modifier) {
    StabilityBadge(family.stability, modifier)
}

@Composable
fun Avatar(name: String, size: Int = 40, modifier: Modifier = Modifier) {
    val c = projectColors()
    val initials = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        .take(2).joinToString("") { it.first().uppercase() }.ifEmpty { "?" }
    Box(
        modifier = modifier.size(size.dp).clip(CircleShape).background(c.selected),
        contentAlignment = Alignment.Center,
    ) {
        Text(initials, style = ProjectType.small().copy(fontWeight = FontWeight.Bold), color = c.text)
    }
}

enum class StatusKind { Ok, Warn, Bad, Recording }

@Composable
fun StatusDot(kind: StatusKind, modifier: Modifier = Modifier, size: Dp = 8.dp) {
    val c = projectColors()
    val color = when (kind) {
        StatusKind.Ok -> c.onTheCar
        StatusKind.Warn -> c.attention
        StatusKind.Bad, StatusKind.Recording -> c.bad
    }
    Box(modifier.size(size).clip(CircleShape).background(color))
}

@Composable
fun TqPrimaryButton(
    text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    small: Boolean = false, leadingIcon: ImageVector? = null,
) {
    val c = projectColors()
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = ProjectPillShape,
        colors = ButtonDefaults.buttonColors(containerColor = c.primary, contentColor = c.onPrimary),
        contentPadding = if (small) PaddingValues(horizontal = 14.dp, vertical = 6.dp) else PaddingValues(horizontal = 20.dp, vertical = 10.dp),
    ) {
        leadingIcon?.let { Icon(it, contentDescription = null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)) }
        Text(text, maxLines = 1)
    }
}

@Composable
fun TqOutlineButton(
    text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    small: Boolean = false, leadingIcon: ImageVector? = null,
) {
    val c = projectColors()
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = ProjectPillShape,
        border = BorderStroke(1.dp, c.border),
        contentPadding = if (small) PaddingValues(horizontal = 12.dp, vertical = 4.dp) else PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        leadingIcon?.let { Icon(it, contentDescription = null, modifier = Modifier.size(16.dp), tint = c.text2); Spacer(Modifier.width(6.dp)) }
        Text(text, maxLines = 1, color = if (enabled) c.text else c.text3)
    }
}

/** A single-line pill-shaped text field. */
@Composable
fun TqPillField(
    value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier, placeholder: String? = null,
    enabled: Boolean = true, singleLine: Boolean = true, leadingIcon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value, onValueChange = onValueChange, modifier = modifier, enabled = enabled, singleLine = singleLine,
        shape = ProjectPillShape,
        placeholder = placeholder?.let { { Text(it) } },
        leadingIcon = leadingIcon?.let { { Icon(it, contentDescription = null) } },
        trailingIcon = trailing,
    )
}

@Composable
fun TqSearchField(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier, placeholder: String? = null) {
    TqPillField(value, onValueChange, modifier, placeholder)
}

/** A row of the rail. */
@Composable
fun NavRailItem(
    label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier,
    icon: ImageVector? = null, enabled: Boolean = true, trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val c = projectColors()
    Row(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(if (selected) c.selected else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        icon?.let { Icon(it, contentDescription = null, modifier = Modifier.size(18.dp), tint = c.text2) }
        Text(
            label, style = ProjectType.body(), color = if (enabled) c.text else c.text3,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
        trailing?.invoke(this)
    }
}

/** A row under a rail item, indented. */
@Composable
fun NavRailSubItem(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    NavRailItem(label, selected, onClick, modifier.padding(start = 22.dp), enabled = enabled)
}

/** A header cell of a table of rows. */
@Composable
fun TqTableHeaderCell(text: String, modifier: Modifier = Modifier) = Kicker(text, modifier)

/** A body cell; [numeric] right-aligns it. */
@Composable
fun TqTableCell(text: String, modifier: Modifier = Modifier, numeric: Boolean = false) {
    Text(
        text, style = ProjectType.body(), color = projectColors().text, maxLines = 1, overflow = TextOverflow.Ellipsis,
        textAlign = if (numeric) TextAlign.End else TextAlign.Start, modifier = modifier,
    )
}

@Composable
fun TqTableRowDivider() = HorizontalDivider(color = projectColors().border)

/** A text-only link-style action. */
@Composable
fun LinkText(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = ProjectType.body(),
        color = projectColors().primary,
        modifier = modifier.clip(RoundedCornerShape(4.dp)).clickable(onClick = onClick).padding(horizontal = 2.dp, vertical = 2.dp),
    )
}

/** A selectable row used by the pickers in New car. */
@Composable
fun ChoiceRow(selected: Boolean, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = projectColors()
    Row(
        modifier = modifier.clip(RoundedCornerShape(8.dp))
            .background(if (selected) c.selected else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(if (selected) "●" else "○", color = if (selected) c.primary else c.text3, style = ProjectType.body())
        Text(label, style = ProjectType.body(), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun SectionColumn(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) { content() }
}
