package domain.port

import data.contract.Me7LogFileContract
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.logplotter.VehicleDynoProfile
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.HeldOutAccuracy
import domain.model.simulator.replay.ReplayReport
import java.io.File

/** Lightweight, parser-decoupled handle to a stored log file for closed-loop simulation. */
data class SimulationLogRef(
    val id: String,
    val sha256: String,
    val revision: Int,
    val file: File,
    /** The log is from a BIN in ME7 5120-hack mode; used only when the log has no barometer to tell. */
    val hack5120: Boolean = false,
    /** What the log is, where that is known already; null leaves it to be read from the file. */
    val kind: LogKind? = null,
)

/** Selectable BIN source for Base or Candidate comparison in the simulator. */
data class SimulationBinChoice(
    val id: String,
    val label: String,
    val file: File,
    /** This BIN stores half the pressure (ME7 5120-hack mode). */
    val hack5120: Boolean,
)

/** Full immutable input request for one closed-loop Base-vs-Candidate simulation run. */
data class SimulationRunRequest(
    val platform: EcuPlatform,
    /** 5120-hack mode of the open BIN, for a side with no BIN chosen. */
    val hack5120: Boolean,
    val hasOpenCar: Boolean,
    val openCarProfileName: String?,
    val allProfiles: List<ConfigurationProfile>,
    val primaryDisplacementLiters: Double,
    val primaryNumCylinders: Int,
    val activeBinFile: File?,
    val activeTables: List<Pair<TableDefinition, Map3d>>,
    val activeDefinitions: List<TableDefinition>,
    val baseChoice: SimulationBinChoice?,
    val candidateChoice: SimulationBinChoice?,
    val baseRevisionNumber: Int?,
    val effectiveLogs: List<SimulationLogRef>,
    /** Learn the turbo from the car's other revisions too; off when the user picked the logs to read. */
    val useCarHistory: Boolean,
    val sameEcuLogsByRevision: Map<Int, List<SimulationLogRef>>,
    val baroOverrideMbar: Double?,
    val iatOverrideC: Double?,
    val injectorFlowRatio: Double,
    val targetLoadOverridePct: Double?,
    val gear: Int,
    val ds1MapSwitchLabel: String,
    val ds1SwitchAutoDetect: Boolean = false,
    val selectedMaps: Map<String, MapAssignment> = emptyMap(),
    /** The BIN of each revision of the car, for the check against logs the simulator has not seen. */
    val revisionBins: Map<Int, SimulationBinChoice> = emptyMap(),
    /** The car's saved boost-control strategy choice; false is Bosch PID. */
    val feedForward: Boolean = false,
    /** The car's own dyno setup; null is the platform's preset. */
    val dynoProfile: VehicleDynoProfile? = null,
    /** The intake cam angle column Setup → Log Headers names. */
    val camAngleColumn: String = Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.defaultHeader,
    /** Engine speed the pull starts and ends at (rpm); null takes them from the logs. */
    val startRpmOverride: Double? = null,
    val endRpmOverride: Double? = null,
    /** Ethanol in the fuel of a what-if (%); null is the fuel the logs ran on. */
    val ethanolPctOverride: Double? = null
)

/**
 * The logs Simulate reads where none were picked by hand: the base revision's, else [open] (those of the open
 * revision), else the newest revision's at or below the base, else the newest of all. A wideband log alone calibrates
 * nothing.
 */
fun defaultSimulationLogs(
    byRevision: Map<Int, List<SimulationLogRef>>,
    open: List<SimulationLogRef>,
    baseRevision: Int?
): List<SimulationLogRef> = defaultSimulationLogs(byRevision, baseRevision) { open }

/** Resolve the open revision's automatic picks only when the base revision has no ECU logs. */
fun defaultSimulationLogs(
    byRevision: Map<Int, List<SimulationLogRef>>,
    baseRevision: Int?,
    pickOpenLogs: () -> List<SimulationLogRef>,
): List<SimulationLogRef> {
    fun List<SimulationLogRef>.orNone() = takeIf { logs -> logs.any { it.kind != LogKind.WIDEBAND_CSV } }.orEmpty()
    val fromBase = baseRevision?.let { byRevision[it] }.orEmpty().orNone()
    if (fromBase.isNotEmpty()) return fromBase
    val open = pickOpenLogs().orNone()
    if (open.isNotEmpty()) return open

    val candidates = byRevision.entries.mapNotNull { (rev, list) -> list.orNone().takeIf { it.isNotEmpty() }?.let { rev to it } }
    val prior = baseRevision?.let { base -> candidates.filter { it.first <= base }.maxByOrNull { it.first } }
    return (prior ?: candidates.maxByOrNull { it.first })?.second.orEmpty()
}

/**
 * Domain port executing closed-loop plant calibration and Base-vs-Candidate BIN comparison.
 */
interface SimulationGateway {
    fun runComparison(request: SimulationRunRequest): BinComparisonResult

    /**
     * How far off the simulator is on this car: it predicts the last revisions up to the base revision, each from the ones
     * before it, and compares with their logs. Null without two revisions with full-throttle pulls and a BIN.
     */
    fun heldOutAccuracy(request: SimulationRunRequest): HeldOutAccuracy?

    /** [heldOutAccuracy] with each half of the simulator scored on its own beside it. */
    fun replayReport(request: SimulationRunRequest): ReplayReport = ReplayReport(heldOutAccuracy(request))
}
