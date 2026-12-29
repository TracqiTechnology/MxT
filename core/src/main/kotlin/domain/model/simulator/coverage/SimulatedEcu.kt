package domain.model.simulator.coverage

import domain.model.simulator.plant.EcuCalibrationSnapshot

/** Which of the signals the ECU half reads the car's logs carry. */
data class LoggedInputs(
    val camAngle: Boolean = false,
    val camFactor: Boolean = false,
    /** The logs show the knock fallback (ME7 `B_kfzk`), under which LDRXNZK and KFTARXZK stand in for LDRXN and KFTARX. */
    val knockFallback: Boolean = false,
    val exhaustTemperature: Boolean = false,
    val fupsrls: Boolean = false,
    val pbrints: Boolean = false,
    val coolant: Boolean = false,
    val batteryVolts: Boolean = false
)

/** An operating point for the ECU's ignition path. [camFactor] is null where nothing says how the cam stood. */
data class IgnitionRequest(
    val rpm: Double,
    val loadPct: Double,
    val camFactor: Double?,
    val iatC: Double,
    val coolantC: Double,
    val calibration: EcuCalibrationSnapshot
)

/** [beforeKnockDeg] is the angle the ECU asks for before knock retard; [optimalDeg] is the MBT angle. */
data class IgnitionAngles(val baseDeg: Double, val warmUpDeg: Double, val beforeKnockDeg: Double, val optimalDeg: Double?)

/** What one ECU family's simulated ECU reads, and how it runs. Every family's simulator adapter is one. */
interface SimulatedEcu {
    /** How often the boost controller runs. */
    val boostControllerCycleMs: Double

    /** False for a family that injects directly only: no injection time is modelled for it. */
    val injectsOnPort: Boolean get() = true

    /** Every map, constant and logged signal this family's simulated functions read. */
    fun inputs(): List<SimulatorInput>

    /** Those of [inputs] this family's simulator does not take from the BIN, whatever the definition holds. */
    fun unread(): Set<SimulatorInput> = emptySet()

    /** What this family calls [input]. */
    fun nameOf(input: SimulatorInput): String = input.boschName

    /** What stands in for [input] on this family when the BIN has none. */
    fun defaultTextOf(input: SimulatorInput): String? = input.defaultText

    /** What it means that this family's simulator leaves out [input], where nothing stands in for it. */
    fun absentNoteOf(input: SimulatorInput): String? = input.absentNote

    /** Whether the I-term limit takes [kfldiopu] with no KFLDIWL to go with it. */
    fun kfldiopuStandaloneAllowed(kfldiopu: domain.math.map.Map3d): Boolean = true

    /** The ECU's ignition path at [request]. */
    fun ignition(request: IgnitionRequest): IgnitionAngles

    /** What [ignition] reads for the angle before knock. */
    val ignitionInputs: Set<SimulatorInput> get() = setOf(SimulatorInput.KFZW)

    /**
     * The inputs a replayed pull does not get to with this BIN and these logs, so a default of theirs is behind no score.
     * [fupsrlsOnEveryRow] and [fupsrlsOnAnyRow]: how much of the pull has `fupsrls_w`.
     */
    fun bypassedInputs(
        snapshot: EcuCalibrationSnapshot, fupsrlsOnEveryRow: Boolean, fupsrlsOnAnyRow: Boolean
    ): Set<SimulatorInput> = emptySet()

    /** Each of [inputs] as read from the BIN, defaulted or not modelled. A logged signal is listed only when the logs lack it. */
    fun coverage(snapshot: EcuCalibrationSnapshot, logs: LoggedInputs): SimulatorCoverage =
        SimulatorCoverage(inputs().flatMap { entriesOf(it, snapshot, logs) })

    private fun entriesOf(input: SimulatorInput, snapshot: EcuCalibrationSnapshot, logs: LoggedInputs): List<CoverageEntry> {
        // With a port and a direct constant the fuel model weighs each on its own, so each is listed.
        if (input == SimulatorInput.KRKTE && snapshot.krktePfi != null && snapshot.krkteGdi != null) {
            return listOf(SimulatorInput.KRKTE_PFI, SimulatorInput.KRKTE_GDI).map { side ->
                CoverageEntry(nameOf(side), snapshot.sources[side] ?: CoverageSource.FromBin(nameOf(side), null), side.figures, side)
            }
        }
        return listOfNotNull(entryOf(input, snapshot, logs))
    }

    private fun entryOf(input: SimulatorInput, snapshot: EcuCalibrationSnapshot, logs: LoggedInputs): CoverageEntry? {
        fun absent(): CoverageSource = defaultTextOf(input)?.let { CoverageSource.Defaulted(it) }
            ?: CoverageSource.NotModelled(absentNoteOf(input))

        fun read(): CoverageSource.FromBin = snapshot.sources[input] ?: CoverageSource.FromBin(nameOf(input), null)
        fun taken(other: SimulatorInput) = other !in unread() && other.presentIn(snapshot)

        val source = when (input) {
            SimulatorInput.CAM_ANGLE ->
                if (logs.camAngle || !(hasTwoAxes(snapshot.kfurl) || hasTwoAxes(snapshot.kfprg))) return null else absent()
            SimulatorInput.CAM_FACTOR -> if (logs.camFactor || snapshot.kfzw2 == null) return null else absent()
            SimulatorInput.FUPSRLS -> if (logs.fupsrls) return null else absent()
            SimulatorInput.PBRINTS -> if (logs.pbrints) return null else absent()
            SimulatorInput.EXHAUST_TEMPERATURE -> if (logs.exhaustTemperature) return null else absent()
            SimulatorInput.COOLANT_TEMPERATURE ->
                if (logs.coolant || !(taken(SimulatorInput.KFLDIOPU) && taken(SimulatorInput.KFLDIWL))) return null else absent()
            SimulatorInput.BATTERY_VOLTAGE ->
                if (logs.batteryVolts || !taken(SimulatorInput.KFLDIBS)) return null else absent()
            // KFLDIWL's warm value cancels KFLDIOPU's, so one of them alone may say far more or less than the ECU adds.
            SimulatorInput.KFLDIOPU -> when {
                !taken(input) -> absent()
                taken(SimulatorInput.KFLDIWL) || kfldiopuStandaloneAllowed(checkNotNull(snapshot.kfldiopu)) -> read()
                else -> read().copy(note = "not applied, no KFLDIWL")
            }
            SimulatorInput.KFLDIWL -> when {
                !taken(input) -> absent()
                taken(SimulatorInput.KFLDIOPU) -> read()
                else -> read().copy(note = "not applied, no KFLDIOPU")
            }
            SimulatorInput.CWLDIMX -> when {
                !taken(input) -> absent()
                // Above 0 KFLDIMX's pressure counts from base boost, which is not simulated.
                checkNotNull(snapshot.cwldimx) > 0.0 -> read().copy(note = "no base boost, KFLDIMX read from ambient")
                else -> read()
            }
            // With no KFLDIMX the I-term may go up to the duty ceiling, which is TVLDMX where the BIN has one.
            SimulatorInput.KFLDIMX -> if (input.presentIn(snapshot)) read()
            else snapshot.tvldmx?.let { CoverageSource.Defaulted("$it % (TVLDMX)") } ?: absent()
            SimulatorInput.LDRXNZK, SimulatorInput.KFTARXZK -> when {
                !input.presentIn(snapshot) -> absent()
                logs.knockFallback -> read()
                else -> read().copy(note = "read, not applied")
            }
            else -> if (taken(input)) read() else absent()
        }
        return CoverageEntry(nameOf(input), source, input.figures, input)
    }

    private fun hasTwoAxes(map: domain.math.map.Map3d?): Boolean = map != null && map.xAxis.size > 1 && map.yAxis.size > 1
}
