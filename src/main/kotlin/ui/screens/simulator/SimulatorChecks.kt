package ui.screens.simulator

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import domain.model.simulator.checks.CheckId
import domain.model.simulator.checks.CheckResult
import domain.model.simulator.checks.ConditionCase
import domain.model.simulator.plant.KnockInput
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqChip
import ui.components.tq.tqFocusRing
import ui.theme.MxtDimens
import ui.theme.TqTheme
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SimulatorChecks(state: ChecksState, opened: CheckId?, onCheck: (CheckId) -> Unit) {
    val checks = (state as? ChecksState.Done)?.checks
    val title = if (checks != null && checks.cases > 0) "Checks over ${checks.cases} conditions" else "Checks"
    var showPassing by remember(checks) { mutableStateOf(false) }
    val results = checks?.results.orEmpty()
    val passes = results.filter { !it.fails && it.worstValue.isFinite() }
    val fails = results.filter { it.fails }
    val unavailable = results.filter { !it.worstValue.isFinite() }

    Plate(Modifier.fillMaxWidth().testTag("sim-checks"), contentPadding = PaddingValues(MxtDimens.space3)) {
        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space1)) {
            Kicker(title, modifier = Modifier.testTag("sim-checks-title"))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(MxtDimens.space2),
                verticalArrangement = Arrangement.spacedBy(MxtDimens.space2)
            ) {
                when (state) {
                    ChecksState.Running -> TqChip("Running", ChipKind.Neutral, Modifier.testTag("sim-checks-running"))
                    ChecksState.NotRun, is ChecksState.Failed -> TqChip("—", ChipKind.Neutral)
                    is ChecksState.Done -> {
                        val reference = state.checks.reference.takeIf { state.checks.cases > 0 }
                        for (result in fails) CheckChip(result, reference, opened, onCheck)
                        for (result in unavailable) CheckChip(result, reference, opened, onCheck)
                        if (passes.isNotEmpty()) {
                            InteractiveChip(
                                "${passes.size} pass", ChipKind.Neutral, "sim-checks-pass", showPassing, "Checks passed"
                            ) { showPassing = !showPassing }
                        }
                        if (showPassing) for (result in passes) CheckChip(result, reference, opened, onCheck)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CheckChip(result: CheckResult, reference: ConditionCase?, opened: CheckId?, onCheck: (CheckId) -> Unit) {
    val tag = "sim-check-${result.id.name.lowercase(Locale.ROOT)}"
    val available = result.worstValue.isFinite()
    val heldLabel = result.heldAsLogged.heldAsLoggedLabel()
    val details = buildList {
        add(result.id.label)
        if (available) add(result.summary())
        if (reference != null) {
            with(result.worst) {
                if (iatC != reference.iatC) add("${iatC.number()} °C")
                if (baroMbar != reference.baroMbar) add("${baroMbar.number()} mbar")
                if (gear != reference.gear) add(gearOrdinal(gear))
            }
        }
        if (heldLabel != null) add(heldLabel)
    }.joinToString(" · ")
    val status = when {
        !available -> "Unavailable"
        result.fails -> "Fails"
        else -> "Passes"
    }
    val stateDesc = listOfNotNull(
        status,
        "Beyond the logs".takeIf { available && reference != null && result.worst.beyondLogs },
        heldLabel
    ).joinToString(" · ")
    val kind = when {
        !available -> ChipKind.Neutral
        result.fails -> ChipKind.Bad
        else -> ChipKind.Ok
    }
    val label = when {
        !available -> details
        result.fails -> "✕ $details"
        else -> "✓ $details"
    }
    if (available && reference != null) {
        if (result.worst.beyondLogs) {
            TooltipBox(
                positionProvider = TooltipDefaults.rememberTooltipPositionProvider(),
                tooltip = { TqChip("Beyond the logs", ChipKind.Info) },
                state = rememberTooltipState()
            ) {
                InteractiveChip("$label ◇", kind, tag, opened == result.id, stateDesc) { onCheck(result.id) }
            }
        } else {
            InteractiveChip(label, kind, tag, opened == result.id, stateDesc) { onCheck(result.id) }
        }
    } else {
        TqChip(label, kind, Modifier.testTag(tag).semantics { stateDescription = stateDesc })
    }
    if (result.missing.isNotEmpty()) {
        TqChip("${result.missing.joinToString(", ")} not found", ChipKind.Neutral, small = true)
    }
}

internal fun Set<KnockInput>.heldAsLoggedLabel(): String? = when {
    KnockInput.LAMBDA in this && KnockInput.ETHANOL in this -> "Same lambda and ethanol as logged"
    KnockInput.LAMBDA in this -> "Same lambda as logged"
    KnockInput.ETHANOL in this -> "Same ethanol as logged"
    else -> null
}

@Composable
private fun InteractiveChip(
    label: String, kind: ChipKind, tag: String, selected: Boolean, status: String, onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val colors = TqTheme.colors
    TqChip(
        label, kind,
        Modifier.minimumInteractiveComponentSize()
            .testTag(tag)
            .onFocusChanged { focused = it.isFocused }
            .tqFocusRing(focused || selected, if (focused) colors.text else colors.violet, MxtDimens.chamferChip)
            .selectable(selected, role = Role.Button, onClick = onClick)
            .semantics { stateDescription = status }
    )
}

private val CheckId.label: String
    get() = when (this) {
        CheckId.OVERSHOOT -> "Overshoot"
        CheckId.OVERBOOST_CUT -> "Overboost cut"
        CheckId.THROTTLE -> "Throttle"
        CheckId.I_TERM -> "I-term at its limit"
        CheckId.TORQUE_CAP -> "Torque cap"
        CheckId.TORQUE_MONITOR -> "Torque monitor"
        CheckId.LEAN -> "Lean of target"
        CheckId.INJECTOR_DUTY -> "Injector duty"
        CheckId.MAF_VOLTAGE -> "MAF voltage"
        CheckId.KNOCK -> "Expected knock"
    }

private fun CheckResult.summary(): String = when (id) {
    CheckId.OVERSHOOT -> "${worstValue.coerceAtLeast(0.0).number()} mbar"
    CheckId.OVERBOOST_CUT -> if (fails) "Reached at ${where.rpm?.number()} RPM" else "Not reached"
    CheckId.THROTTLE -> if (fails) "Closes ${where.rpm?.number()}–${where.endRpm?.number()} RPM" else "Open"
    CheckId.I_TERM -> "${worstValue.number()}% of pull"
    CheckId.TORQUE_CAP -> if (fails) "From ${where.rpm?.number()} RPM" else "Not reached"
    CheckId.TORQUE_MONITOR -> {
        val amount = kotlin.math.abs(worstValue).number(1)
        val margin = if (!fails) "$amount points clear" else if (where.pedalPct == 100.0) {
            "$amount points over at full pedal"
        } else "$amount points over at part pedal"
        val location = listOfNotNull(where.pedalPct?.let { "${it.number()}% pedal" }, where.rpm?.let { "${it.number()} RPM" })
        (listOf(margin) + location).joinToString(" · ")
    }
    CheckId.LEAN -> "+${worstValue.coerceAtLeast(0.0).number(3)} λ"
    CheckId.INJECTOR_DUTY -> "${worstValue.number()}%"
    CheckId.MAF_VOLTAGE -> "${worstValue.number(2)} V"
    CheckId.KNOCK -> "${worstValue.number(1)}° at ${where.rpm?.number()} RPM"
}

private fun Double.number(decimals: Int = 0): String = String.format(Locale.ROOT, "%.${decimals}f", this)
