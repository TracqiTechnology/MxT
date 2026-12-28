package ui.screens.drivetrain

import data.parser.xdf.TableDefinition
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.drivetrain.AsrMode
import domain.model.drivetrain.Traction
import domain.model.drivetrain.TractionEdits
import domain.model.drivetrain.TractionPlan
import domain.model.drivetrain.TractionRestore
import domain.model.me7settings.SettingsSnapshot
import domain.port.AppProjectRepository
import domain.port.CalibrationState
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.withContext
import ui.screens.enginespeed.SettingsPlan
import ui.screens.enginespeed.SettingsViewModel
import java.io.File

internal class TractionView(
    val plan: TractionPlan,
    val present: Set<String>,
    val restore: TractionRestore,
    val fileKldmasrl: Map3d?,
    val fileNasnotkl: Map3d?,
    val notes: List<String>,
)

internal class TractionViewModel(
    session: CarSession,
    private val projects: AppProjectRepository,
) : SettingsViewModel<TractionEdits, TractionView>(
    session = session,
    step = CalibrationStepId.TRACTION,
    noEdits = TractionEdits(),
) {
    private var restore: TractionRestore = TractionRestore()
    private var unreadable: List<String> = emptyList()

    init {
        start()
    }

    fun asr(mode: AsrMode) = edit { it.copy(asr = mode) }
    fun msr(on: Boolean) = edit { it.copy(msrOn = on) }
    fun leftFootBraking(on: Boolean) = edit { it.copy(leftFootBraking = on) }
    fun kldmasrl(cells: Map<Int, Double>) = edit { it.copy(kldmasrl = it.kldmasrl + cells) }
    fun resetKldmasrl() = edit { it.copy(kldmasrl = emptyMap()) }
    fun nasnotkl(cells: Map<Int, Double>) = edit { it.copy(nasnotkl = it.nasnotkl + cells) }
    fun resetNasnotkl() = edit { it.copy(nasnotkl = emptyMap()) }
    fun nwpmbbr(value: Double?) = edit { it.copy(nwpmbbr = value) }
    fun vwpmbbr(value: Double?) = edit { it.copy(vwpmbbr = value) }

    override fun plan(snapshot: SettingsSnapshot, edits: TractionEdits): SettingsPlan<TractionView> {
        val plan = Traction.plan(snapshot, edits, restore, gateway)
        val view = TractionView(
            plan = plan,
            present = snapshot.tables.keys,
            restore = restore,
            fileKldmasrl = snapshot.tables[Traction.KLDMASRL]?.second,
            fileNasnotkl = snapshot.tables[Traction.NASNOTKL]?.second,
            notes = unreadable.takeIf { plan.missingRestores.isNotEmpty() || plan.needsManualKldmasrl || plan.needsManualNasnotkl || plan.needsManualNwpmbbr || plan.needsManualVwpmbbr }.orEmpty(),
        )
        return SettingsPlan(view, plan.values, plan.refusal)
    }

    override fun TractionEdits.without(written: TractionEdits) = TractionEdits(
        asr = asr.takeIf { it != written.asr },
        msrOn = msrOn.takeIf { it != written.msrOn },
        leftFootBraking = leftFootBraking.takeIf { it != written.leftFootBraking },
        kldmasrl = kldmasrl.filter { written.kldmasrl[it.key] != it.value },
        nasnotkl = nasnotkl.filter { written.nasnotkl[it.key] != it.value },
        nwpmbbr = nwpmbbr.takeIf { it != written.nwpmbbr },
        vwpmbbr = vwpmbbr.takeIf { it != written.vwpmbbr },
    )

    /** Off picked while a write turns ASR on is no longer offered once the file is read again. */
    override fun TractionEdits.reread(before: SettingsSnapshot, after: SettingsSnapshot): TractionEdits {
        val offered = Traction.offeredAsr(Traction.state(after, gateway).asr, after.tables.keys)
        return copy(asr = asr?.takeIf { it in offered })
    }

    override suspend fun load(calibration: CalibrationState, snapshot: SettingsSnapshot) {
        restore = TractionRestore()
        unreadable = emptyList()
        val fileState = Traction.state(snapshot, gateway)
        var needKld = fileState.kldmasrlTopped && Traction.KLDMASRL in snapshot.tables
        var needNas = fileState.nasnotklAboveBound && Traction.NASNOTKL in snapshot.tables
        var needNw = fileState.nwpmbbrTopped && Traction.NWPMBBR in snapshot.tables
        var needVw = fileState.vwpmbbrTopped && Traction.VWPMBBR in snapshot.tables
        if (!needKld && !needNas && !needNw && !needVw) return

        val carId = session.context.carId ?: return
        val car = projects.openCar.value?.takeIf { it.id == carId } ?: return
        val workspace = session.workspace.state.value
        val open = calibration.binFile?.absoluteFile

        var number = workspace.openDraft?.takeIf { it.binFile.absoluteFile == open }?.parent
            ?: workspace.revisions.firstOrNull { it.file.absoluteFile == open }
                ?.let { revision -> car.revisions.firstOrNull { it.number == revision.number }?.parent }

        val kldPair = snapshot.tables[Traction.KLDMASRL]
        val nasPair = snapshot.tables[Traction.NASNOTKL]
        val nwDef = snapshot.definition(Traction.NWPMBBR)
        val vwDef = snapshot.definition(Traction.VWPMBBR)

        var foundKld: Map3d? = null
        var foundKldRev: Int? = null
        var foundNas: Map3d? = null
        var foundNasRev: Int? = null
        var foundNw: Double? = null
        var foundNwRev: Int? = null
        var foundVw: Double? = null
        var foundVwRev: Int? = null

        val visited = mutableSetOf<Int>()
        val notes = mutableListOf<String>()

        while (number != null && visited.add(number) && (needKld || needNas || needNw || needVw)) {
            val at: Int = number
            number = car.revisions.firstOrNull { it.number == at }?.parent
            if (workspace.revisions.firstOrNull { it.number == at }?.hasOpenDefinition == false) continue

            val defs = buildList {
                if (needKld && kldPair != null) add(kldPair.first)
                if (needNas && nasPair != null) add(nasPair.first)
                if (needNw && nwDef != null) add(nwDef)
                if (needVw && vwDef != null) add(vwDef)
            }
            val read = withContext(session.dispatchers.io) { readMaps(carId, at, defs, open) }
            if (read == null) {
                notes += "${revLabel(at)} could not be read"
                continue
            }

            if (needKld && kldPair != null) {
                val cand = read[kldPair.first]
                if (cand != null &&
                    Traction.curveMatchesShapeAndAxes(cand, kldPair.second) &&
                    !Traction.isCurveTopped(cand, kldPair.first.zAxis, gateway)
                ) {
                    foundKld = cand
                    foundKldRev = at
                    needKld = false
                }
            }
            if (needNas && nasPair != null) {
                val cand = read[nasPair.first]
                if (cand != null &&
                    Traction.curveMatchesShapeAndAxes(cand, nasPair.second) &&
                    !Traction.isNasnotklAboveBound(cand)
                ) {
                    foundNas = cand
                    foundNasRev = at
                    needNas = false
                }
            }
            if (needNw && nwDef != null) {
                val cand = read[nwDef]?.zAxis?.firstOrNull()?.firstOrNull()
                if (cand != null && cand.isFinite() && !Traction.isScalarTopped(cand, nwDef.zAxis, gateway)) {
                    foundNw = cand
                    foundNwRev = at
                    needNw = false
                }
            }
            if (needVw && vwDef != null) {
                val cand = read[vwDef]?.zAxis?.firstOrNull()?.firstOrNull()
                if (cand != null && cand.isFinite() && !Traction.isScalarTopped(cand, vwDef.zAxis, gateway)) {
                    foundVw = cand
                    foundVwRev = at
                    needVw = false
                }
            }
        }

        restore = TractionRestore(
            kldmasrl = foundKld,
            nasnotkl = foundNas,
            nwpmbbr = foundNw,
            vwpmbbr = foundVw,
            kldmasrlFrom = foundKldRev,
            nasnotklFrom = foundNasRev,
            nwpmbbrFrom = foundNwRev,
            vwpmbbrFrom = foundVwRev,
        )
        unreadable = notes
    }

    private fun readMaps(
        carId: String,
        revision: Int,
        definitions: List<TableDefinition>,
        open: File?,
    ): Map<TableDefinition, Map3d>? {
        val bin = session.calibration.findRevisionBin(carId, revision)
            ?.takeIf { it.isFile && (open == null || it.length() == open.length()) }
            ?: return null
        val parsed = session.calibration.readTablesFromBin(bin, definitions).getOrNull() ?: return null
        return parsed.toMap()
    }
}
