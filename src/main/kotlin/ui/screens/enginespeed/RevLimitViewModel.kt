package ui.screens.enginespeed

import data.parser.xdf.TableDefinition
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.me7settings.CutBy
import domain.model.me7settings.DwellRestore
import domain.model.me7settings.RevLimit
import domain.model.me7settings.RevLimitEdits
import domain.model.me7settings.RevLimitPlan
import domain.model.me7settings.RevLimitState
import domain.model.me7settings.SettingsSnapshot
import domain.port.AppProjectRepository
import domain.port.CalibrationState
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.withContext
import java.io.File

/** The rules' plan beside the values each row shows: the proposed one, else the file's. */
internal class RevLimitView(
    val plan: RevLimitPlan,
    val canCutByIgnition: Boolean,
    val releasedAbove: Double?,
    val overspeed: Double?,
    val fuelCutAbove: Double?,
    /** How long the raised limit holds, in seconds (TNMXH). */
    val timerSeconds: Double?,
    val fileDwell: Map3d?,
    val present: Set<String>,
    /** Revisions the dwell map could not be restored from. */
    val notes: List<String>,
)

internal class RevLimitViewModel(
    session: CarSession,
    private val projects: AppProjectRepository,
) : SettingsViewModel<RevLimitEdits, RevLimitView>(session, CalibrationStepId.REV_LIMIT, RevLimitEdits()) {

    private var restore: DwellRestore? = null
    private var unreadable: List<String> = emptyList()

    init {
        start()
    }

    fun rev(value: Double?) = edit { it.copy(rev = value) }
    fun cutBy(value: CutBy) = edit { it.copy(cutBy = value) }
    fun launch(on: Boolean) = edit { it.copy(launch = on) }
    fun launchAt(value: Double?) = edit { it.copy(launchAt = value) }
    fun releasedAbove(value: Double?) = edit { it.copy(releasedAbove = value) }
    fun overspeed(value: Double?) = edit { it.copy(overspeed = value) }
    fun fuelCutAbove(value: Double?) = edit { it.copy(fuelCutAbove = value) }
    fun dwell(cells: Map<Pair<Int, Int>, Double>) = edit { it.copy(dwell = it.dwell + cells) }
    fun resetDwell() = edit { it.copy(dwell = emptyMap()) }

    override fun plan(snapshot: SettingsSnapshot, edits: RevLimitEdits): SettingsPlan<RevLimitView> {
        val plan = RevLimit.plan(snapshot, edits, restore, gateway)
        fun shown(name: String) = plan.values[name]?.zAxis?.first()?.first() ?: snapshot.value(name)
        val view = RevLimitView(
            plan = plan,
            canCutByIgnition = "KFTSRL" in snapshot.tables,
            releasedAbove = shown("VNMX"),
            overspeed = shown("NMAXF"),
            fuelCutAbove = shown("DNMAXH"),
            timerSeconds = shown("TNMXH"),
            fileDwell = snapshot.tables["KFTSRL"]?.second,
            present = snapshot.tables.keys,
            notes = unreadable.takeIf { plan.file.cutBy == CutBy.IGNITION && plan.cutBy == CutBy.TORQUE }.orEmpty(),
        )
        return SettingsPlan(view, plan.values, plan.refusal)
    }

    override fun RevLimitEdits.without(written: RevLimitEdits) = RevLimitEdits(
        rev = rev.takeIf { it != written.rev },
        cutBy = cutBy.takeIf { it != written.cutBy },
        launch = launch.takeIf { it != written.launch },
        launchAt = launchAt.takeIf { it != written.launchAt },
        releasedAbove = releasedAbove.takeIf { it != written.releasedAbove },
        overspeed = overspeed.takeIf { it != written.overspeed },
        fuelCutAbove = fuelCutAbove.takeIf { it != written.fuelCutAbove },
        dwell = dwell.filter { written.dwell[it.key] != it.value },
    )

    /** With the ignition cut in the file, the nearest ancestor of the open BIN whose dwell map still ends in dwell. */
    override suspend fun load(calibration: CalibrationState, snapshot: SettingsSnapshot) {
        restore = null
        unreadable = emptyList()
        if (RevLimitState.of(snapshot).cutBy != CutBy.IGNITION) return
        val carId = session.context.carId ?: return
        val car = projects.openCar.value?.takeIf { it.id == carId } ?: return
        val workspace = session.workspace.state.value
        val definitions = listOfNotNull(snapshot.definition("KFTSRL"), snapshot.definition("FTOMN"))
        val current = snapshot.tables.getValue("KFTSRL").second
        val open = calibration.binFile?.absoluteFile
        var number = workspace.openDraft?.takeIf { it.binFile.absoluteFile == open }?.parent
            ?: workspace.revisions.firstOrNull { it.file.absoluteFile == open }
                ?.let { revision -> car.revisions.firstOrNull { it.number == revision.number }?.parent }
        val visited = mutableSetOf<Int>()
        val notes = mutableListOf<String>()
        while (number != null && visited.add(number)) {
            val at: Int = number
            number = car.revisions.firstOrNull { it.number == at }?.parent
            if (workspace.revisions.firstOrNull { it.number == at }?.hasOpenDefinition == false) continue
            val found = withContext(session.dispatchers.io) { read(carId, at, definitions, open) }
            val dwell = found?.firstOrNull()
            if (dwell == null || dwell.zAxis.isEmpty()) {
                notes += "${revLabel(at)} could not be read"
                continue
            }
            if (dwell.zAxis.size == current.zAxis.size && dwell.xAxis.contentEquals(current.xAxis) &&
                dwell.yAxis.size == current.yAxis.size && !RevLimitState.endsInZero(dwell)
            ) {
                restore = DwellRestore(dwell, found.getOrNull(1)?.zAxis?.firstOrNull()?.firstOrNull())
                break
            }
        }
        unreadable = notes
    }

    /** A file of another size than the open one, a cut-off copy say, reads as zeros and is no revision to go by. */
    private fun read(carId: String, revision: Int, definitions: List<TableDefinition>, open: File?): List<Map3d>? {
        val bin = session.calibration.findRevisionBin(carId, revision)
            ?.takeIf { it.isFile && it.length() == open?.length() } ?: return null
        return session.calibration.readTablesFromBin(bin, definitions).getOrNull()?.map { it.second }
    }
}
