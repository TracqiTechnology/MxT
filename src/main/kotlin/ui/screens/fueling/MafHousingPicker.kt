package ui.screens.fueling

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ecu.api.EcuWorkflowDescriptor.MafHousing
import ui.components.parseDecimalOrNull
import ui.components.tq.TqPicker
import ui.components.tq.TqPillField
import ui.screens.configuration.sizeText
import ui.theme.TqTheme

private val DIAMETER_FIELD_WIDTH = 80.dp

/** A housing as the pages name it: the family's name for a listed diameter, else the diameter itself. */
internal fun housingLabel(options: List<MafHousing>, diameterMm: Double): String =
    options.firstOrNull { it.diameterMm == diameterMm }?.label ?: "${sizeText(diameterMm)} mm"

private sealed interface HousingChoice {
    data object Unspecified : HousingChoice
    data class Size(val diameterMm: Double) : HousingChoice
    data object Other : HousingChoice
}

/**
 * One MAF housing: the family's [options], or "Other" with a field for its inner diameter. A number above 0 is
 * saved as it is typed; anything else, and choosing "Other" alone, saves nothing. A saved diameter the list does
 * not have opens on "Other" with its number. What is half typed is kept while [stateKey] stays the same.
 */
@Composable
internal fun MafHousingPicker(
    stateKey: Any?,
    options: List<MafHousing>,
    selected: Double?,
    tag: String,
    offerUnspecified: Boolean,
    onSelect: (Double?) -> Unit,
) {
    val listed = options.map { it.diameterMm }
    var other by remember(stateKey) { mutableStateOf(false) }
    // "Other" is chosen and no diameter has been typed since.
    var awaiting by remember(stateKey) { mutableStateOf(false) }
    var draft by remember(stateKey) { mutableStateOf(selected?.takeIf { it !in listed }?.let(::sizeText).orEmpty()) }
    val fieldShown = other || (selected != null && selected !in listed)
    LaunchedEffect(stateKey, selected) {
        if (!awaiting && draft.parseDecimalOrNull() != selected) draft = selected?.let(::sizeText).orEmpty()
    }

    fun name(choice: HousingChoice): String = when (choice) {
        HousingChoice.Unspecified -> "Unspecified"
        is HousingChoice.Size -> housingLabel(options, choice.diameterMm)
        HousingChoice.Other -> "Other"
    }

    val unspecified = listOfNotNull(HousingChoice.Unspecified.takeIf { offerUnspecified || selected == null })
    val unlisted = listOfNotNull(selected?.takeIf { it !in listed }?.let(HousingChoice::Size))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TqPicker(
            options = unspecified + listed.map(HousingChoice::Size) + unlisted + HousingChoice.Other,
            selected = when {
                awaiting -> HousingChoice.Other
                selected != null -> HousingChoice.Size(selected)
                else -> HousingChoice.Unspecified
            },
            onSelect = { choice ->
                other = choice == HousingChoice.Other
                awaiting = other
                draft = ""
                when (choice) {
                    HousingChoice.Unspecified -> onSelect(null)
                    is HousingChoice.Size -> onSelect(choice.diameterMm)
                    HousingChoice.Other -> Unit
                }
            },
            label = ::name,
            modifier = Modifier.testTag(tag),
            optionTag = { "$tag-option-${name(it)}" },
        )
        if (fieldShown) {
            TqPillField(
                value = draft,
                onValueChange = { typed ->
                    draft = typed
                    typed.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { diameter ->
                        // The field stays open when what is typed passes through a listed diameter.
                        other = true
                        awaiting = false
                        onSelect(diameter)
                    }
                },
                modifier = Modifier.width(DIAMETER_FIELD_WIDTH * LocalDensity.current.fontScale.coerceAtLeast(1f))
                    .testTag("$tag-other"),
            )
            Text("mm", style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3)
        }
    }
}
