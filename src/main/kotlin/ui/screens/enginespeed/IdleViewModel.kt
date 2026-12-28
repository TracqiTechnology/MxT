package ui.screens.enginespeed

import domain.math.map.Map3d
import domain.model.me7settings.Idle
import domain.model.me7settings.IdleCurve
import domain.model.me7settings.IdleEdits
import domain.model.me7settings.SettingsSnapshot
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

/** The file's curves and the values the edits give them, by name. */
internal class IdleView(val curves: List<IdleCurve>, val proposed: Map<String, List<Double>>)

internal class IdleViewModel(session: CarSession) :
    SettingsViewModel<IdleEdits, IdleView>(session, CalibrationStepId.IDLE, IdleEdits()) {

    init {
        start()
    }

    fun type(curve: String, cells: Map<Int, Double>) =
        edit { it.copy(typed = it.typed + (curve to (it.typed[curve].orEmpty() + cells))) }

    fun raise(rpm: Double) = edit { it.copy(raise = rpm) }

    /** Drops the typed cells; the raise stays. */
    fun reset() = edit { it.copy(typed = emptyMap()) }

    override fun plan(snapshot: SettingsSnapshot, edits: IdleEdits): SettingsPlan<IdleView> {
        val values = Idle.plan(snapshot, edits)
        val proposed = values.mapValues { (_, map: Map3d) -> map.zAxis.flatten() }
        return SettingsPlan(IdleView(Idle.curves(snapshot), proposed), values)
    }

    override fun IdleEdits.without(written: IdleEdits) = IdleEdits(
        typed = typed.mapValues { (name, cells) -> cells.filter { written.typed[name]?.get(it.key) != it.value } }
            .filterValues { it.isNotEmpty() },
        raise = if (raise == written.raise) 0.0 else raise,
    )

    /** The raise is from the file's rows: read again with other values, it starts over. */
    override fun IdleEdits.reread(before: SettingsSnapshot, after: SettingsSnapshot): IdleEdits =
        if (Idle.curves(before).map { it.values } == Idle.curves(after).map { it.values }) this else copy(raise = 0.0)
}
