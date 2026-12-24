package domain.port

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.simulator.plant.BinComparisonResult
import java.io.File

/** Lightweight, parser-decoupled handle to a stored log file for closed-loop simulation. */
data class SimulationLogRef(
    val id: String,
    val sha256: String,
    val revision: Int,
    val file: File,
    /** The log is from a BIN in ME7 5120-hack mode; used only when the log has no barometer to tell. */
    val hack5120: Boolean = false,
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
    val allowSupplementalTurboScan: Boolean,
    val sameEcuLogsByRevision: Map<Int, List<SimulationLogRef>>,
    val baroOverrideMbar: Double?,
    val iatOverrideC: Double?,
    val injectorFlowRatio: Double,
    val targetLoadOverridePct: Double?,
    val gear: Int,
    val ds1MapSwitchLabel: String,
    val ds1SwitchAutoDetect: Boolean = false,
    val selectedMaps: Map<String, MapAssignment> = emptyMap()
)

/**
 * Domain port executing closed-loop plant calibration and Base-vs-Candidate BIN comparison.
 */
interface SimulationGateway {
    fun runComparison(request: SimulationRunRequest): BinComparisonResult
}
