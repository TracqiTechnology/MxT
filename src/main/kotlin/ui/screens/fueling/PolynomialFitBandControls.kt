package ui.screens.fueling

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.math.CurveFitter
import ui.components.LabelledCheckbox
import ui.components.tq.Kicker
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqStepper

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
    val currentInt = degreeText.toIntOrNull()
    val decEnabled = (currentInt ?: 6) > 1
    val incEnabled = (currentInt ?: 6) < CurveFitter.MAX_POLYNOMIAL_DEGREE

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Kicker("Polynomial fit")

        TqStepper(
            value = degreeText,
            onDecrement = { onStepDegree(-1) },
            onIncrement = { onStepDegree(1) },
            decrementEnabled = decEnabled,
            incrementEnabled = incEnabled,
            tags = Triple("$prefix-poly-degree-dec", "$prefix-poly-degree", "$prefix-poly-degree-inc"),
            onValueChange = onDegreeChange,
            controlLabel = "polynomial degree",
        )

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
