package ecu.api

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.PidSimulator

/**
 * ECU-family-specific physics & control-law contract.
 *
 * Isolates the exact mathematical models that differ between Bosch ECU generations so
 * shared calculators (`PidSimulator`, `PidGainOptimizer`, `Kfmiop`, `Plsol`, `Simulator`)
 * never hardcode `if (platform == MED17)` or leak ME7 constants into MED17/MED9.
 */
interface EcuPhysicsModel {

    /** Boost PID controller architecture & unit scaling. */
    enum class PidControlLaw {
        /** ME7 Funktionsrahmen LDRPID: velocity-form `(Q0 - Q2) * lde / 100`, dual dynamic/quasi-stationary mode. */
        ME7_VELOCITY_PER_100_HPA,

        /** MED17/MED9 LDRPID: independent parallel `Q0/Q1/Q2 * lde / 1000` (low-lde columns encode quasi-stationary gains). */
        MED17_PARALLEL_PER_1000_HPA
    }

    /** Inputs for load <-> pressure conversion. */
    data class LoadPressureParams(
        val baroMbar: Double = 1030.0,
        val intakeTempC: Double = 0.0,
        val coolantTempC: Double = 96.0,
        val kfurl: Double = 0.106,
        val fupsrls: Double = 0.1037,
        val pbrintsMbar: Double = 0.0,
        val useNativeMed17Model: Boolean = false
    )

    /** Result of one boost PID controller time step. */
    data class PidStepResult(
        val ldptv: Double,
        val deltaLditv: Double,
        val ldrdtv: Double
    )

    val pidControlLaw: PidControlLaw

    /** True when KFMIOP/KFLMIOP uses an explicit `MDNORM` torque normalization scalar (MED17). */
    val supportsMdnormScaling: Boolean

    /** True when the ECU uses an adaptive VE model (`fupsrls_w` / `pbrints_w`) instead of static `KFURL`/`KFPBRK`. */
    val usesAdaptiveVeModel: Boolean

    /** True when MxT's native checksum verifier/corrector supports this ECU family (ME7.1/ME7.5). */
    val supportsNativeChecksums: Boolean

    /** Fallback KFMIOP storage convention when XDF axes carry no identifying metadata (true on MED9). */
    val defaultKfmiopRpmOnX: Boolean get() = false

    /** Fallback KFMIRL storage convention when XDF axes carry no identifying metadata (true on MED9). */
    val defaultKfmirlRpmOnX: Boolean get() = defaultKfmiopRpmOnX

    /** Default physical engine specs when no profile/car overrides them. */
    val defaultDisplacementLiters: Double
    val defaultDisplacementCc: Double get() = defaultDisplacementLiters * 1000.0
    val defaultCylinders: Int
    val defaultGearRatios: DoubleArray

    /**
     * Evaluate one boost PID step using this ECU's authentic control law and unit scaling.
     */
    fun computePidStep(
        mode: PidSimulator.PidMode,
        stepIndex: Int,
        lde: Double,
        previousLde: Double,
        q0: Double,
        q1: Double,
        q2: Double,
        ldrq0s: Double,
        ldrq1st: Double,
        dtMs: Double,
        referenceCycleMs: Double = 20.0
    ): PidStepResult

    /** Platform-specific sanity checks on `KFLDRQ2` (e.g. ME7 FR Finding 10; empty on MED17). */
    fun validatePidDMap(kfldrq2: Map3d?, effectiveMaxP: Double): List<String>

    /** True when this ECU family forbids non-zero D-gain at [rpm] (e.g. ME7 FR Finding 10: < 2500 RPM). */
    fun isPidDForbiddenAtRpm(rpm: Double): Boolean = false

    /** Default 16-bit encodable upper ceiling for KFLDRQ0/Q1/Q2 when no XDF definition range is supplied. */
    val defaultMaxPidGain: Double? get() = null

    /** Enforce platform-specific `KFLDRQ2` bounds during PID gain optimization. */
    fun enforcePidDConstraints(
        candidate: Double,
        rpm: Double,
        lde: Double,
        referencePMap: Map3d?
    ): Double

    /** Convert manifold/boost pressure (mbar abs) to relative cylinder charge (% load). */
    fun pressureToLoad(pressureMbar: Double, params: LoadPressureParams = LoadPressureParams()): Double

    /** Convert relative cylinder charge (% load) to manifold/boost pressure (mbar abs). */
    fun loadToPressure(loadPercent: Double, params: LoadPressureParams = LoadPressureParams()): Double

    /**
     * True when the BIN stores `KFMIOP` with RPM on the X axis and Load on the Y axis
     * (transposed relative to MxT's canonical `x = Load %, y = RPM`, e.g. Bosch MED9).
     *
     * Precedence — axis identity first, [defaultKfmiopRpmOnX] only as a fallback for unlabeled axes.
     */
    fun isKfmiopStoredRpmOnX(tableDefinition: TableDefinition?): Boolean =
        KfmiopAxisOrientation.resolveStoredRpmOnX(tableDefinition, defaultKfmiopRpmOnX)

    /** Normalize raw BIN-layout `KFMIOP` to canonical algorithm layout (`x = Load %`, `y = RPM`). */
    fun normalizeKfmiop(map: Map3d, tableDefinition: TableDefinition?): Map3d =
        KfmiopAxisOrientation.normalize(map, isKfmiopStoredRpmOnX(tableDefinition))

    /** Restore canonical `KFMIOP` back to its binary layout (`x = RPM`, `y = Load %` on MED9) before BIN write. */
    fun denormalizeKfmiopForWrite(map: Map3d, tableDefinition: TableDefinition?): Map3d =
        KfmiopAxisOrientation.denormalize(map, isKfmiopStoredRpmOnX(tableDefinition))

    /**
     * True when the BIN stores `KFMIRL` with RPM on the X axis and Torque % on the Y axis
     * (transposed relative to MxT's canonical `x = Torque %, y = RPM`, e.g. Bosch MED9).
     */
    fun isKfmirlStoredRpmOnX(tableDefinition: TableDefinition?): Boolean =
        KfmiopAxisOrientation.resolveStoredRpmOnX(tableDefinition, defaultKfmirlRpmOnX)

    /** Normalize raw BIN-layout `KFMIRL` to canonical algorithm layout (`x = Torque %`, `y = RPM`). */
    fun normalizeKfmirl(map: Map3d, tableDefinition: TableDefinition?): Map3d =
        KfmiopAxisOrientation.normalize(map, isKfmirlStoredRpmOnX(tableDefinition))

    /** Restore canonical `KFMIRL` back to its binary layout (`x = RPM`, `y = Torque %` on MED9) before BIN write. */
    fun denormalizeKfmirlForWrite(map: Map3d, tableDefinition: TableDefinition?): Map3d =
        KfmiopAxisOrientation.denormalize(map, isKfmirlStoredRpmOnX(tableDefinition))
}

/**
 * Shared metadata-first orientation resolver for `KFMIOP` axes.
 *
 * Precedence:
 *  1. x is RPM   -> true
 *  2. x is load  -> false
 *  3. y is RPM   -> false
 *  4. y is load  -> true
 *  5. unlabeled  -> [defaultRpmOnX] (true for MED9, false otherwise)
 */
object KfmiopAxisOrientation {
    private val RPM_UNIT = Regex("""rpm|1\s*/\s*min|/\s*min|min-1|min\^-1|u/min""", RegexOption.IGNORE_CASE)
    private val RPM_ID = Regex("""nmot|drehz|rpm""", RegexOption.IGNORE_CASE)
    private val LOAD_UNIT = Regex("""%|mg|load|trq|torque|rl_w|miopt|mifa""", RegexOption.IGNORE_CASE)
    private val LOAD_ID = Regex("""\brl\b|rl_w|load|mifa|miopt|\bmi\b|trq|torque""", RegexOption.IGNORE_CASE)

    fun isRpmAxis(axis: AxisDefinition?): Boolean {
        if (axis == null) return false
        return RPM_UNIT.containsMatchIn(axis.unit) ||
            RPM_ID.containsMatchIn(axis.id) ||
            RPM_ID.containsMatchIn(axis.varId)
    }

    fun isLoadAxis(axis: AxisDefinition?): Boolean {
        if (axis == null) return false
        return LOAD_UNIT.containsMatchIn(axis.unit) ||
            LOAD_ID.containsMatchIn(axis.id) ||
            LOAD_ID.containsMatchIn(axis.varId)
    }

    fun resolveStoredRpmOnX(tableDef: TableDefinition?, defaultRpmOnX: Boolean): Boolean {
        val x = tableDef?.xAxis
        val y = tableDef?.yAxis
        return when {
            isRpmAxis(x) -> true
            isLoadAxis(x) -> false
            isRpmAxis(y) -> false
            isLoadAxis(y) -> true
            else -> defaultRpmOnX
        }
    }

    /** Normalize a raw parsed KFMIOP map to canonical algorithm convention (x=load, y=RPM). */
    fun normalize(map: Map3d, swap: Boolean): Map3d = if (swap) transpose(map) else map

    /** Inverse of [normalize] — restore binary layout (x=RPM, y=load) before writing. */
    fun denormalize(map: Map3d, swap: Boolean): Map3d = if (swap) transpose(map) else map

    private fun transpose(map: Map3d): Map3d {
        if (map.xAxis.isEmpty() || map.yAxis.isEmpty()) return map
        val rows = map.zAxis.size
        val cols = if (rows > 0) map.zAxis[0].size else 0
        if (rows == 0 || cols == 0) return map
        return Map3d(
            map.yAxis,
            map.xAxis,
            Array(cols) { j -> Array(rows) { i -> map.zAxis[i][j] } }
        )
    }
}
