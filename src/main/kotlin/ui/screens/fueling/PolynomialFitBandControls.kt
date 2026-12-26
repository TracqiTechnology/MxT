package ui.screens.fueling

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import domain.math.CurveFitter
import ui.components.LabelledCheckbox
import ui.components.tq.Kicker
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqShapes
import ui.theme.TqTheme

/**
 * Shared polynomial-fit controls placed inside [ui.components.WriteBand]'s left `controls` slot
 * for Closed Loop and Open Loop MLHFM views (`WriteBand`, `ClosedLoopMlhfm`).
 */
@Composable
internal fun PolynomialFitBandControls(
    prefix: String,
    degreeText: String,
    enforceMonotone: Boolean,
    fitEnabled: Boolean,
    onDegreeChange: (String) -> Unit,
    onStepDegree: (Int) -> Unit,
    onMonotoneChange: (Boolean) -> Unit,
    onFit: () -> Unit,
) {
    val tq = TqTheme.colors
    val currentInt = degreeText.toIntOrNull()
    val decEnabled = (currentInt ?: 6) > 1
    val incEnabled = (currentInt ?: 6) < CurveFitter.MAX_POLYNOMIAL_DEGREE

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Kicker("Polynomial fit")

        Row(
            modifier = Modifier
                .height(38.dp)
                .clip(TqShapes.Pill)
                .background(tq.quietFill, TqShapes.Pill)
                .border(1.dp, tq.outlineBorder, TqShapes.Pill),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .fillMaxHeight()
                    .clickable(enabled = decEnabled, role = Role.Button) { onStepDegree(-1) }
                    .testTag("$prefix-poly-degree-dec"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "−",
                    style = TqTheme.typography.titleMedium,
                    color = if (decEnabled) tq.text else tq.text3.copy(alpha = 0.45f),
                )
            }
            BasicTextField(
                value = degreeText,
                onValueChange = onDegreeChange,
                singleLine = true,
                textStyle = TqTheme.typography.monoNumbers.copy(
                    color = tq.text,
                    textAlign = TextAlign.Center,
                ),
                cursorBrush = SolidColor(tq.amber),
                // The whole height of the stepper takes the click, not only the line of text.
                modifier = Modifier
                    .width(36.dp)
                    .fillMaxHeight()
                    .testTag("$prefix-poly-degree"),
                decorationBox = { inner ->
                    Box(Modifier.fillMaxHeight(), contentAlignment = Alignment.Center) { inner() }
                },
            )
            Box(
                modifier = Modifier
                    .width(34.dp)
                    .fillMaxHeight()
                    .clickable(enabled = incEnabled, role = Role.Button) { onStepDegree(1) }
                    .testTag("$prefix-poly-degree-inc"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+",
                    style = TqTheme.typography.titleMedium,
                    color = if (incEnabled) tq.text else tq.text3.copy(alpha = 0.45f),
                )
            }
        }

        LabelledCheckbox(
            label = "Monotone",
            checked = enforceMonotone,
            onChange = onMonotoneChange,
            modifier = Modifier.testTag("$prefix-fit-monotone"),
        )

        TqOutlineButton(
            text = "Fit MLHFM",
            onClick = onFit,
            enabled = fitEnabled,
            size = TqButtonSize.MEDIUM,
            modifier = Modifier.testTag("$prefix-fit-mlhfm"),
        )
    }
}
