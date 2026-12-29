package ui.screens.displacement

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import di.rememberDisplacementViewModel
import domain.model.displacement.DisplacementCalculation
import kotlinx.coroutines.launch
import ui.components.TypedCellActions
import ui.components.WriteBandValue
import ui.components.parseDecimalOrNull
import ui.components.tq.TqPillField
import ui.components.tq.tqFocusRing
import ui.screens.enginespeed.NotFound
import ui.screens.enginespeed.PlatePair
import ui.screens.enginespeed.SettingsPageScaffold
import ui.screens.enginespeed.SettingsPlate
import ui.screens.enginespeed.SettingsRow
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.math.BigDecimal

@Composable
internal fun DisplacementScreen(viewModel: DisplacementViewModel = rememberDisplacementViewModel()) {
    val state by viewModel.state.collectAsState()
    val scope = rememberCoroutineScope()
    val view = state.view
    val readouts = view?.constants.orEmpty().mapNotNull { constant ->
        val value = constant.value.takeIf(Double::isFinite) ?: return@mapNotNull null
        if (constant.name !in state.changes) return@mapNotNull null
        WriteBandValue(
            label = constant.name,
            before = shown(constant.table.second.zAxis[0][0]),
            after = shown(value),
            unit = "",
        )
    }
    SettingsPageScaffold(
        state = state,
        names = DisplacementCalculation.names,
        tag = "displacement",
        onWrite = {
            val asked = state.target
            scope.launch { viewModel.write(asked) }
        },
        values = readouts,
    ) {
        if (view != null) {
            PlatePair(
                first = { modifier ->
                    SettingsPlate("Engine", modifier) {
                        DisplacementField("Engine Displacement", "L", view.litres, false, "displacement-litres",
                            viewModel::updateDisplacement)
                    }
                },
                second = { modifier ->
                    SettingsPlate("Intake model", modifier) {
                        for (constant in view.constants) {
                            DisplacementField(
                                label = constant.name,
                                unit = "",
                                value = constant.value,
                                typed = constant.name in state.edits,
                                tag = "displacement-${constant.name.lowercase()}",
                                onChange = { viewModel.edit(constant.name, it) },
                            )
                        }
                        NotFound(state.missing)
                        if (state.edits.isNotEmpty()) TypedCellActions(state.edits.size, "displacement", viewModel::reset)
                    }
                },
            )
        }
    }
}

@Composable
private fun DisplacementField(
    label: String,
    unit: String,
    value: Double?,
    typed: Boolean,
    tag: String,
    onChange: (Double?) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    var buffer by remember(typed) { mutableStateOf<String?>(null) }
    val colors = TqTheme.colors
    SettingsRow(label, unit) {
        TqPillField(
            value = buffer ?: shown(value),
            onValueChange = { text ->
                buffer = text
                onChange(if (text.isBlank()) null else text.parseDecimalOrNull() ?: Double.NaN)
            },
            modifier = Modifier.widthIn(max = MxtDimens.sizeInputSm * 4)
                .fillMaxWidth()
                .tqFocusRing(focused || typed, if (focused) colors.text else colors.amber)
                .onFocusChanged {
                    focused = it.isFocused
                    if (!focused) buffer = null
                }
                .semantics { contentDescription = label }
                .testTag(tag),
        )
    }
}

private fun shown(value: Double?): String =
    value?.takeIf(Double::isFinite)?.let { BigDecimal.valueOf(it).round(java.math.MathContext(9)).stripTrailingZeros().toPlainString() }.orEmpty()
