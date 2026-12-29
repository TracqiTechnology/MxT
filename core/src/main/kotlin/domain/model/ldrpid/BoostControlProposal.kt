package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.BinWriteGateway

/**
 * The one proposal for KFLDRL and KFLDIMX, chosen by the boost strategy the file runs. Boost Control shows it, and
 * anything else that suggests these two maps is meant to come here.
 *
 * All maps are RPM on the y axis (KFLDRL x: controller duty, KFLDIMX x: relative boost request); a caller whose file
 * stores them turned round transposes before and after.
 *
 * | Strategy | Options | KFLDRL | KFLDIMX |
 * |---|---|---|---|
 * | feed-forward (KFLDIMX the same at every rpm) | read neither | duty of the pulls on target, stepped off target | the file's |
 * | Bosch PID | neither | linearization of the measured boost over duty | the linear boost lines, on the logs' load axis |
 * | Bosch PID | KFLDIMX from steady duty | the file's | steady duty on target |
 * | Bosch PID | inverted through KFLDRL | the file's | steady duty on target, taken back through the file's KFLDRL |
 *
 * The linearization has nothing to write when no rpm row can be linearized; the two steady-duty proposals have nothing
 * without duty, or without enough rows on their boost request.
 */
object BoostControlProposal {

    fun heldRun(kfldrl: Map3d, duty: Double): Map3d =
        Map3d(kfldrl.xAxis, kfldrl.yAxis, Array(kfldrl.zAxis.size) { row -> Array(kfldrl.zAxis[row].size) { duty } })

    /** How far a row may be off its request and still count as steady for KFLDIMX, hPa. */
    private const val STEADY_TOLERANCE_MBAR = 50.0

    data class Options(
        val mode: BoostControlMode = BoostControlMode.AUTO,
        /**
         * Take the file's KFLDRL as the linearization and solve only KFLDIMX upstream of it (Bosch PID only). It
         * already starts from the steady duty, so [kfldimxFromSteadyDuty] changes nothing beside it.
         */
        val invertThroughKfldrl: Boolean = false,
        val correctTo20C: Boolean = true,
        val wastegateSpringPsi: Double? = null,
        val filterTransients: Boolean = false,
        val allowExpandPastNative: Boolean = false,
        val maxEncodableX: Double? = null,
        val toleranceMbar: Double = 30.0,
        val overheadPercent: Double = 8.0,
        val minThrottleAngle: Double = 80.0,
        /** Take KFLDIMX from the steady duty on target and leave KFLDRL as the file has it (Bosch PID only). */
        val kfldimxFromSteadyDuty: Boolean = false
    )

    data class Proposal(
        val strategy: BoostControlMode,
        /** The measured tables (psi over ambient) and what the linearization makes of them. */
        val measured: LdrpidCalculator.LdrpidResult,
        val kfldrl: Map3d,
        val kfldimx: Map3d,
        /** False where the file's map is kept as it is. */
        val proposesKfldrl: Boolean,
        val proposesKfldimx: Boolean,
        val kfldrlNote: String?,
        val kfldimxNote: String?,
        val kfldrlSampleCounts: Array<IntArray>,
        val kfldimxSampleCounts: Array<IntArray>,
        val rowsWithoutTans: Int,
        val correctedTo20C: Boolean,
        /** Feed-forward is refused whole: the logs need a duty that cannot be stored. [kfldrlNote] says where. */
        val kfldrlRefused: Boolean = false,
        val sweepCurve: FixedDutyMeasurements.Curve? = null,
        /** ECU pressure units per physical hPa. Measured curves retain the ECU units used for fitting. */
        val pressureUnit: Double = 1.0,
    ) {
        fun kfldrlToWrite(typed: Map3d?, original: Map3d, binHoldsRun: Boolean): Map3d? =
            typed ?: kfldrl.takeIf { proposesKfldrl } ?: original.takeIf { binHoldsRun }

        /** Neither map has anything the logs support. */
        val nothingToWrite: Boolean get() = !proposesKfldrl && !proposesKfldimx
    }

    /** What one proposal reads. Both maps are RPM on the y axis, scaled as the file scales them. */
    data class Inputs(
        /** The rows of the Boost Control log parse (`parseLdrpidLogs`), on KFLDIMX's own pressure scale. */
        val values: Map<Header, List<Double>>,
        val kfldrl: Map3d,
        val kfldimx: Map3d,
        val options: Options = Options(),
        val storedLoad: (Double) -> Double = { it },
        /** What the file calls one hPa of the rows' pressures: see [pressureUnitOf]. */
        val pressureUnit: Double = pressureUnitOf(values),
        val sweepLogs: List<FixedDutyMeasurements.LogGroup> = emptyList()
    )

    /**
     * What a car calls one hPa in [values]: a half where it counts its pressures in halves for a 5120 hPa sensor,
     * which its ambient pressure shows. The tolerances and the feed-forward step are hPa of real pressure.
     */
    fun pressureUnitOf(values: Map<Header, List<Double>>): Double =
        if (Hack5120Mode.detectHintFromBaro(values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()) != null) 0.5 else 1.0

    /** How the definition scales KFLDIMX's load axis, which decides how a 5120 car's logs are read. */
    fun loadAxisSlope(kfldimx: Pair<TableDefinition, Map3d>): Double? = Hack5120Mode.linearSlope(
        if (EcuCalibrationSnapshot.isRpmOnXAxis(kfldimx.second)) kfldimx.first.yAxis else kfldimx.first.xAxis
    )

    /** [Inputs] from the two maps as the file has them: turned to RPM on the y axis, with what the file can store. */
    fun inputs(
        values: Map<Header, List<Double>>,
        kfldrl: Map3d,
        kfldimx: Pair<TableDefinition, Map3d>,
        gateway: BinWriteGateway,
        options: Options = Options()
    ): Inputs {
        val imxRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kfldimx.second)
        val loadAxis = if (imxRpmOnX) kfldimx.first.yAxis else kfldimx.first.xAxis
        return Inputs(
            values = values,
            kfldrl = if (EcuCalibrationSnapshot.isRpmOnXAxis(kfldrl)) Map3d.transpose(kfldrl) else kfldrl,
            kfldimx = if (imxRpmOnX) Map3d.transpose(kfldimx.second) else kfldimx.second,
            options = options.copy(maxEncodableX = loadAxis?.let { gateway.encodableRange(it)?.endInclusive }),
            storedLoad = { value ->
                if (loadAxis != null && loadAxis.address != 0 && loadAxis.sizeBits > 0) {
                    runCatching { gateway.storedValue(loadAxis, value) }.getOrNull()?.takeIf { it.isFinite() } ?: value
                } else value
            }
        )
    }

    fun propose(inputs: Inputs): Proposal =
        propose(inputs.values, inputs.kfldrl, inputs.kfldimx, inputs.options, inputs.storedLoad, inputs.pressureUnit, inputs.sweepLogs)

    fun propose(
        values: Map<Header, List<Double>>,
        kfldrl: Map3d,
        kfldimx: Map3d,
        options: Options = Options(),
        storedLoad: (Double) -> Double = { it },
        pressureUnit: Double = pressureUnitOf(values),
        sweepLogs: List<FixedDutyMeasurements.LogGroup> = emptyList()
    ): Proposal {
        val pooled = pooledValues(values, options)
        val sweep = sweepLogs.takeIf { it.isNotEmpty() }?.let {
            FixedDutyMeasurements.prepare(
                it,
                LdrpidCalculator.deriveRpmAxis(pooled.values, kfldrl.yAxis),
                LdrpidCalculator.deriveDutyAxis(kfldrl.xAxis),
                options.correctTo20C && pooled.correctedTo20C,
                options.minThrottleAngle,
                options.filterTransients
            )
        }
        val directSamples = sweep?.directSamples
        val measured = LdrpidCalculator.calculateWithCounts(
            values = directSamples ?: pooled.values,
            kfldrlMap = kfldrl,
            kfldimxMap = kfldimx,
            storedLoad = storedLoad,
            wastegateSpringPsi = options.wastegateSpringPsi?.times(pressureUnit),
            filterTransients = directSamples == null && options.filterTransients,
            allowExpandPastNative = options.allowExpandPastNative,
            maxEncodableX = options.maxEncodableX,
            sweepCurve = sweep?.curve?.takeIf { directSamples != null }
        ).let {
            // Tracking figures are about what the car did, so they read the log as it was recorded.
            it.copy(
                logDiagnostics = LdrpidCalculator.analyzeLogDiagnostics(
                    values, it.nonLinearOutput.yAxis, it.nonLinearSampleCounts, pressureUnit
                )
            )
        }
        return choose(values, pooled, kfldrl, kfldimx, measured, options, pressureUnit)
            .copy(sweepCurve = sweep?.curve, pressureUnit = pressureUnit)
    }

    /**
     * The proposal after the measured boost was edited from what [previous] shows to [edited]. Only the Bosch
     * linearization reads that table, so the feed-forward and inverted proposals stay as they were.
     */
    fun repropose(
        previous: Proposal,
        edited: Map3d,
        kfldrl: Map3d,
        kfldimx: Map3d,
        options: Options = Options(),
        storedLoad: (Double) -> Double = { it }
    ): Proposal {
        val measured = LdrpidCalculator.recompute(
            previous = previous.measured.nonLinearOutput,
            edited = edited,
            counts = previous.measured.nonLinearSampleCounts,
            kfldrlMap = kfldrl,
            kfldimxMap = kfldimx,
            storedLoad = storedLoad,
            wastegateSpringPsi = options.wastegateSpringPsi?.times(previous.pressureUnit),
            allowExpandPastNative = options.allowExpandPastNative,
            maxEncodableX = options.maxEncodableX
        ).copy(
            logDiagnostics = previous.measured.logDiagnostics,
            nonLinearAmbient = previous.measured.nonLinearAmbient
        )
        if (previous.strategy == BoostControlMode.FEED_FORWARD_PRECONTROL ||
            options.invertThroughKfldrl || options.kfldimxFromSteadyDuty
        ) {
            return previous.copy(measured = measured)
        }
        return linearized(measured, previous.rowsWithoutTans, previous.correctedTo20C).copy(sweepCurve = previous.sweepCurve, pressureUnit = previous.pressureUnit)
    }

    private fun pooledValues(values: Map<Header, List<Double>>, options: Options): LdrpidTansCorrection.Result =
        if (options.correctTo20C) LdrpidTansCorrection.apply(values, options.minThrottleAngle)
        else LdrpidTansCorrection.Result(values, 0, false)

    private fun choose(
        values: Map<Header, List<Double>>,
        pooled: LdrpidTansCorrection.Result,
        kfldrl: Map3d,
        kfldimx: Map3d,
        measured: LdrpidCalculator.LdrpidResult,
        options: Options,
        pressureUnit: Double,
    ): Proposal {
        val (_, rowsWithoutTans, correctedTo20C) = pooled
        val strategy = OptimizerCalculator.resolveBoostControlMode(options.mode, kfldimx, kfldrl)
        fun kept(map: Map3d) = Array(map.yAxis.size) { IntArray(map.xAxis.size) }
        if (strategy == BoostControlMode.FEED_FORWARD_PRECONTROL) {
            val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(
                wotEntries(pooled.values, options.minThrottleAngle), kfldrl, kfldimx, options.toleranceMbar * pressureUnit, pressureUnit
            )
            val supported = delta.refusal == null && delta.sampleCounts.any { row -> row.any { it > 0 } }
            return Proposal(
                strategy, measured,
                kfldrl = if (supported) delta.suggested else kfldrl,
                kfldimx = kfldimx,
                proposesKfldrl = supported,
                proposesKfldimx = false,
                kfldrlNote = delta.refusal ?: delta.note,
                kfldimxNote = OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE,
                kfldrlSampleCounts = delta.sampleCounts,
                kfldimxSampleCounts = kept(kfldimx),
                rowsWithoutTans = rowsWithoutTans,
                correctedTo20C = correctedTo20C,
                kfldrlRefused = delta.refusal != null
            )
        }
        if (!options.invertThroughKfldrl && !options.kfldimxFromSteadyDuty) {
            return linearized(measured, rowsWithoutTans, correctedTo20C)
        }
        val inverted = options.invertThroughKfldrl
        // Steady-duty KFLDIMX compares actual vs requested pressure as the ECU controller saw them (#525):
        // LdrpidTansCorrection shifts only actual boost to 20 °C, which would push on-target cold/hot pulls
        // outside the tracking tolerance and drop them. Measured Boost above still uses pooled.values at 20 °C.
        val entries = wotEntries(values, options.minThrottleAngle)
        val zeroDuty = OptimizerCalculator.isZeroWgdcCondition(entries)
        val delta = if (zeroDuty || entries.isEmpty()) null else OptimizerCalculator.suggestKfldimxDelta(
            entries, null, kfldimx, options.overheadPercent,
            trackingToleranceMbar = STEADY_TOLERANCE_MBAR * pressureUnit,
            currentKfldrl = kfldrl.takeIf { inverted }, invertThroughKfldrl = inverted
        )
        val supported = delta?.sampleCounts?.any { row -> row.any { it > 0 } } == true
        return Proposal(
            strategy, measured,
            kfldrl = kfldrl,
            kfldimx = if (supported) delta!!.suggested else kfldimx,
            proposesKfldrl = false,
            proposesKfldimx = supported,
            kfldrlNote = OptimizerCalculator.KFLDRL_DUTY_AXIS_REFUSAL,
            kfldimxNote = OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE.takeIf { zeroDuty },
            kfldrlSampleCounts = kept(kfldrl),
            kfldimxSampleCounts = if (supported) delta!!.sampleCounts else kept(kfldimx),
            rowsWithoutTans = rowsWithoutTans,
            correctedTo20C = correctedTo20C
        )
    }

    private fun linearized(
        measured: LdrpidCalculator.LdrpidResult,
        rowsWithoutTans: Int,
        correctedTo20C: Boolean
    ): Proposal {
        val supported = measured.rowOutcomes.any { !it.isKept }
        return Proposal(
            BoostControlMode.BOSCH_LINEARIZED_PID, measured,
            kfldrl = measured.kfldrl,
            kfldimx = measured.kfldimx,
            proposesKfldrl = supported,
            proposesKfldimx = supported,
            kfldrlNote = null,
            kfldimxNote = null,
            kfldrlSampleCounts = measured.kfldrlSampleCounts,
            kfldimxSampleCounts = measured.kfldimxSampleCounts,
            rowsWithoutTans = rowsWithoutTans,
            correctedTo20C = correctedTo20C
        )
    }

    /**
     * The full-throttle rows the steady-duty suggestions read. Boost Control's logs have no load channels, so these
     * carry none; the two suggestions used here do not read load.
     */
    private fun wotEntries(
        values: Map<Header, List<Double>>,
        minThrottleAngle: Double
    ): List<OptimizerCalculator.WotLogEntry> {
        val rpm = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val actual = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val requested = values[Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val ambient = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val duty = values[Header.WASTEGATE_DUTY_CYCLE_HEADER].orEmpty()
        val relative = values[Header.RELATIVE_REQUESTED_PRESSURE_HEADER].orEmpty()
        val rows = listOf(rpm, throttle, actual, requested, ambient, duty).minOf { it.size }
        return (0 until rows).mapNotNull { row ->
            val inUse = listOf(rpm[row], actual[row], requested[row], ambient[row], duty[row]).all { it.isFinite() }
            if (!inUse || !(throttle[row] >= minThrottleAngle) || requested[row] <= 0.0) return@mapNotNull null
            OptimizerCalculator.WotLogEntry(
                rpm = rpm[row],
                requestedLoad = 0.0,
                actualLoad = 0.0,
                requestedMap = requested[row],
                actualMap = actual[row],
                barometricPressure = ambient[row],
                wgdc = duty[row],
                throttleAngle = throttle[row],
                loggedRelativeRequest = relative.getOrNull(row)?.takeIf { it.isFinite() }
            )
        }
    }
}
