package ui.screens.optimizer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import ui.components.tq.ChamferShape
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqChip
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqTab
import ui.components.tq.TqTabStrip
import ui.theme.TqTheme

/*
 * The Optimizer screen's whole look comes through this file, as calls to the design system
 * (ui.components.tq, TqTheme): the screen holds no token, font or component of its own.
 */

/** How a chip or kicker reads: fine, to watch, wrong, informative, or neutral. */
internal enum class OptTone { Ok, Warn, Bad, Info, Neutral }

/** "Fix first" is coral (Bad), "Then" amber (Warn). */
@Composable
internal fun optToneColor(tone: OptTone): Color = with(TqTheme.colors) {
    when (tone) {
        OptTone.Ok -> ok
        OptTone.Warn -> amber
        OptTone.Bad -> coral
        OptTone.Info -> info
        OptTone.Neutral -> text3
    }
}

/** The colour of the series a chart plots from the log (violet); the reference is dashed text-2. */
@Composable
internal fun optSeriesColor(): Color = TqTheme.colors.violet

@Composable
internal fun optReferenceColor(): Color = TqTheme.colors.text2

/** The mono face of the design system, for map names, signals and counts. */
internal val optMono: FontFamily
    @Composable get() = TqTheme.typography.monoNumbers.fontFamily ?: FontFamily.Monospace

/**
 * A plate: the surface a part of the screen sits on. [highlighted] marks the selected one; [compact]
 * is the small kind a link card uses (selected: violetLine border on a violetFill tint); [onClick]
 * makes it a button.
 */
@Composable
internal fun OptPlate(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit
) {
    if (!compact) {
        Plate(
            modifier = modifier.fillMaxWidth(),
            variant = if (highlighted) PlateVariant.Highlighted else PlateVariant.Normal,
            onClick = onClick,
            contentPadding = PaddingValues(16.dp),
        ) {
            Column(verticalArrangement = verticalArrangement, content = content)
        }
        return
    }
    val colors = TqTheme.colors
    val shape = ChamferShape(10.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (highlighted) colors.violetFill else colors.plate1)
            .border(if (highlighted) 2.dp else 1.dp, if (highlighted) colors.violetLine else colors.line, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(12.dp),
        verticalArrangement = verticalArrangement,
        content = content
    )
}

/** A notice that holds above every tab (a plate, its text in the warning tone); [modifier] goes on the text. */
@Composable
internal fun OptNotice(text: String, modifier: Modifier = Modifier) {
    OptPlate(highlighted = true) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = optToneColor(OptTone.Warn), modifier = modifier)
    }
}

/** A short label with a tone, drawn as a design-system chip. */
@Composable
internal fun OptChip(text: String, tone: OptTone, modifier: Modifier = Modifier) {
    val kind = when (tone) {
        OptTone.Ok -> ChipKind.Ok
        OptTone.Warn -> ChipKind.Warn
        OptTone.Bad -> ChipKind.Bad
        OptTone.Info -> ChipKind.Info
        OptTone.Neutral -> ChipKind.Neutral
    }
    TqChip(text, kind, modifier.semantics { this.text = AnnotatedString(text) })
}

/** The small tag on a card: "Fix first", "Then". The semantics text stays the source string. */
@Composable
internal fun OptKicker(text: String, tone: OptTone, modifier: Modifier = Modifier) {
    Kicker(text, modifier = modifier.semantics { this.text = AnnotatedString(text) }, color = optToneColor(tone))
}

@Composable
internal fun OptPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    TqPrimaryButton(text = text, onClick = onClick, modifier = modifier, enabled = enabled)
}

@Composable
internal fun OptTabStrip(titles: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    TqTabStrip(modifier = modifier.fillMaxWidth()) {
        titles.forEachIndexed { index, title ->
            TqTab(label = title, selected = selected == index, onClick = { onSelect(index) })
        }
    }
}
