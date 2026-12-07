package ui.screens.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import ui.components.StabilityBadge
import ui.theme.TqTheme

/**
 * The one place the customer / car / revision screens and the rail get their look from.
 *
 * Colours and type styles come from the TracQi theme ([TqTheme]); chips, plates, kickers, buttons,
 * fields, rail items and table cells are the shared `ui.components.tq` components, which the screens
 * import directly. What is defined here is only what the project screens need on top of those: the
 * names the screens use for the theme's colours, the tier tag of an ECU family, the initials avatar,
 * a text link and the picker row of New car.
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
fun projectColors(): ProjectColors = TqTheme.colors.let {
    ProjectColors(
        page = it.bg,
        plate = it.plate1,
        border = it.line,
        text = it.text,
        text2 = it.text2,
        text3 = it.text3,
        primary = it.amber,
        onPrimary = it.onAccent,
        onTheCar = it.lime,
        attention = it.amber,
        bad = it.coral,
        selected = it.violetFill,
    )
}

object ProjectType {
    /** H1 of a screen. */
    @Composable fun h1(): TextStyle = TqTheme.typography.headlineLarge
    @Composable fun title(): TextStyle = TqTheme.typography.titleMedium
    @Composable fun body(): TextStyle = TqTheme.typography.bodyMedium
    @Composable fun small(): TextStyle = TqTheme.typography.bodySmall
    /** A file name, a path, a meta line. */
    @Composable fun mono(): TextStyle = TqTheme.typography.monoNumbers
}

/** The family's stability tier (nothing for Stable). */
@Composable
fun TierChip(family: EcuPlatform, modifier: Modifier = Modifier) {
    StabilityBadge(family.stability, modifier, compact = true)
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
