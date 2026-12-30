package ui.screens.torquetiming.med17

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import domain.model.med17.torque.TorqueChange
import ui.components.WriteBandValue
import ui.components.tq.TqSwitch
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.util.Locale

@Composable
internal fun Med17TorqueTicks(state: Med17TorqueControls, onToggle: (Med17TorqueTick, Boolean) -> Unit) {
    val axes = state.axes.rows
    if (axes.ignitionCount > 0) {
        TorqueTick("Ignition × ${axes.ignitionCount}", "med17-ignition-axis-tick", state.ignition) {
            onToggle(Med17TorqueTick.IGNITION, it)
        }
    }
    if (axes.lambdaCount > 0) {
        TorqueTick("Lambda target × ${axes.lambdaCount}", "med17-lambda-axis-tick", state.lambda) {
            onToggle(Med17TorqueTick.LAMBDA, it)
        }
    }
    state.monitor?.let { checked ->
        TorqueTick("Torque monitor", "med17-monitor-tick", checked) { onToggle(Med17TorqueTick.MONITOR, it) }
    }
    state.notices.forEach { message ->
        Text(message, style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn)
    }
}

@Composable
private fun TorqueTick(label: String, tag: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2)) {
        TqSwitch(
            checked = checked,
            onCheckedChange = onChecked,
            modifier = Modifier.testTag(tag).semantics { contentDescription = label },
        )
        Text(label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.text2)
    }
}

internal fun Med17TorqueControls.bandValues(): List<WriteBandValue> {
    val proposal = followers ?: return emptyList()
    fun value(label: String, change: TorqueChange, unit: String) =
        WriteBandValue(label, number(change.before), number(change.after), unit)

    return buildList {
        if (proposal.pedals.isNotEmpty() || monitor != null) {
            proposal.fullPedal?.let { add(value("Full pedal", it, "Nm")) }
        }
        if (monitor == false) {
            proposal.monitorMaximum?.let { add(value("Monitor maximum", it, "Nm")) }
        }
        proposal.limitChanges.map { it.second }.minByOrNull { it.before }?.let {
            add(value("Torque limit", it, "%"))
        }
    }
}

private fun number(value: Double): String = "%.1f".format(Locale.ROOT, value).removeSuffix(".0")
