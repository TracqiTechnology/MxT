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
import ui.components.tq.TqPicker
import ui.theme.TqTheme
import java.util.Locale

private const val UNSPECIFIED = "Unspecified"

/** "MAF housing" on the MLHFM views: the file's, the car's, and the ratio of their areas. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MafHousingPlate(
    housing: MafHousingUiState,
    onInFile: (Double) -> Unit,
    onOnCar: (Double?) -> Unit,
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
                HousingPicker("In the file", housing, housing.inFileMm, "maf-housing-in-file") { mm -> mm?.let(onInFile) }
                HousingPicker("On the car", housing, housing.onCarMm, "maf-housing-on-car", onOnCar)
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
        }
    }
}

@Composable
private fun HousingPicker(
    label: String,
    housing: MafHousingUiState,
    selected: Double?,
    tag: String,
    onSelect: (Double?) -> Unit,
) {
    val known = housing.options.map { it.diameterMm }
    // "Unspecified" shows until a housing is said; it is not something to go back to.
    val options: List<Double?> = listOfNotNull(selected?.takeIf { it !in known }) + known
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text2)
        TqPicker(
            options = if (selected == null) listOf<Double?>(null) + options else options,
            selected = selected,
            onSelect = onSelect,
            label = { mm -> mm?.let(housing::label) ?: UNSPECIFIED },
            modifier = Modifier.testTag(tag),
            optionTag = { mm -> "$tag-option-${mm?.let(housing::label) ?: UNSPECIFIED}" },
        )
    }
}
