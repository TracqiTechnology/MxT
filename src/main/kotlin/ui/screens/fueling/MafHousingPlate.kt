package ui.screens.fueling

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ui.components.tq.Plate
import ui.components.tq.TqQuietLink
import ui.components.tq.TqSegmented
import ui.theme.TqTheme
import java.util.Locale

/** "MAF housing" on the MLHFM views: the file's, the car's, and the ratio of their areas. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MafHousingPlate(
    housing: MafHousingUiState,
    onInFile: (Double) -> Unit,
    onOnCar: (Double?) -> Unit,
    onRetry: () -> Unit,
) {
    if (housing.options.isEmpty()) return
    val colors = TqTheme.colors
    Plate(modifier = Modifier.fillMaxWidth().testTag("maf-housing")) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text("MAF housing", style = TqTheme.typography.titleMedium, color = colors.text)
                HousingPicker("In the file", housing, housing.inFileMm, housing.curveKey, "maf-housing-in-file") { mm ->
                    mm?.let(onInFile)
                }
                HousingPicker("On the car", housing, housing.onCarMm, Unit, "maf-housing-on-car", onOnCar)
                housing.areaRatio?.let { ratio ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Area", style = TqTheme.typography.bodyMedium, color = colors.text2)
                        Text(
                            "×" + String.format(Locale.ROOT, "%.3f", ratio),
                            style = TqTheme.typography.monoNumbers,
                            color = colors.text,
                            modifier = Modifier.testTag("maf-housing-area"),
                        )
                    }
                }
            }
            housing.error?.let { Text(it, style = TqTheme.typography.bodySmall, color = colors.bad) }
            if (housing.canRetry) {
                TqQuietLink(
                    text = "Save the housing again",
                    onClick = onRetry,
                    underline = true,
                    modifier = Modifier.testTag("maf-housing-retry"),
                )
            }
        }
    }
}

@Composable
private fun HousingPicker(
    label: String,
    housing: MafHousingUiState,
    selected: Double?,
    stateKey: Any?,
    tag: String,
    onSelect: (Double?) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
        // "Unspecified" shows until a housing is said; it is not something to go back to.
        MafHousingPicker(stateKey, housing.options, selected, tag, offerUnspecified = false, onSelect = onSelect)
    }
}

/** Which curve the page shows and writes while the car's housing is not the file's. */
@Composable
internal fun CurveChoiceRow(prefix: String, choice: CurveChoice, onChoose: (CurveChoice) -> Unit) {
    TqSegmented(
        options = CurveChoice.entries,
        selected = choice,
        onSelect = onChoose,
        label = { it.label },
        optionTag = { "$prefix-curve-choice-${it.name.lowercase()}" },
    )
}
