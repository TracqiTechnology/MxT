package ui.screens.drivetrain

import domain.model.drivetrain.SpeedLimit
import domain.model.drivetrain.SpeedLimitEdits
import domain.model.drivetrain.SpeedLimitPlan
import domain.model.me7settings.SettingsSnapshot
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.screens.enginespeed.SettingsPlan
import ui.screens.enginespeed.SettingsViewModel

internal class SpeedLimitView(
    val plan: SpeedLimitPlan,
    val present: Set<String>,
)

internal class SpeedLimitViewModel(
    session: CarSession,
) : SettingsViewModel<SpeedLimitEdits, SpeedLimitView>(
    session = session,
    step = CalibrationStepId.SPEED_LIMIT,
    noEdits = SpeedLimitEdits(),
) {
    init {
        start()
    }

    fun enabled(on: Boolean) = edit { it.copy(on = on) }
    fun speed(kmh: Double?) = edit { it.copy(speedKmh = kmh) }

    override fun plan(snapshot: SettingsSnapshot, edits: SpeedLimitEdits): SettingsPlan<SpeedLimitView> {
        val plan = SpeedLimit.plan(snapshot, edits, gateway)
        return SettingsPlan(SpeedLimitView(plan, snapshot.tables.keys), plan.values, plan.refusal)
    }

    override fun SpeedLimitEdits.without(written: SpeedLimitEdits) = SpeedLimitEdits(
        on = on.takeIf { it != written.on },
        speedKmh = speedKmh.takeIf { it != written.speedKmh },
    )
}
