package ecu.shared

import data.contract.Me7LogFileContract.Header
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.EcuOptimizerAdapter

/**
 * KFLDRL and KFLDIMX of the one Boost Control proposal, as the changes an Optimizer pass reports: each in the
 * orientation and pressure scale of the map the request analyses, so a caller writes it as it writes the others.
 */
data class OptimizerBoostMaps(
    val kfldrl: MapDelta?,
    val kfldimx: MapDelta?,
    /** Why nothing of KFLDRL is proposed. */
    val kfldrlNote: String?,
    /** Why KFLDIMX is left as it is. */
    val kfldimxNote: String?,
    val warnings: List<String>
) {
    companion object {
        const val NO_LINEARIZABLE_ROW = "No KFLDRL suggestion: no rpm row of these logs could be linearized."

        private val LOG_CHANNELS = listOf(
            Header.RPM_COLUMN_HEADER,
            Header.THROTTLE_PLATE_ANGLE_HEADER,
            Header.WASTEGATE_DUTY_CYCLE_HEADER,
            Header.BAROMETRIC_PRESSURE_HEADER,
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
        )

        fun of(
            request: EcuOptimizerAdapter.AnalysisRequest,
            mode: BoostControlMode,
            wotEntries: List<OptimizerCalculator.WotLogEntry>
        ): OptimizerBoostMaps {
            val feedForward = mode == BoostControlMode.FEED_FORWARD_PRECONTROL
            // Zero duty says nothing about what KFLDIMX should ask of the wastegate.
            val zeroDuty = !feedForward && OptimizerCalculator.isZeroWgdcCondition(wotEntries)
            val fixedNote = when {
                request.kfldimxMap == null -> null
                feedForward -> OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE
                zeroDuty -> OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE
                else -> null
            }
            // KFLDRL is the file's under these two, so say why even where the logs give nothing.
            val keptDrl = !feedForward && request.kfldrlMap != null &&
                (request.invertThroughKfldrl || request.kfldimxFromSteadyDuty)
            val keptNote = OptimizerCalculator.KFLDRL_DUTY_AXIS_REFUSAL.takeIf { keptDrl }
            val unreadable = request.boostUnreadable
            if (unreadable != null && !request.boostFallbackToOwnRows) {
                val reason = "Boost Control cannot read these logs. $unreadable"
                return OptimizerBoostMaps(null, null, reason, reason, listOf("WARNING: $reason"))
            }
            val inputs = inputs(request) ?: return OptimizerBoostMaps(null, null, keptNote, fixedNote, emptyList())
            val ownRows = request.boostUnreadable?.let {
                "INFO: KFLDRL and KFLDIMX read the Optimizer's channels, because Boost Control cannot read these logs. $it"
            }
            val proposal = BoostControlProposal.propose(
                inputs.copy(
                    options = inputs.options.copy(
                        mode = mode,
                        invertThroughKfldrl = request.invertThroughKfldrl,
                        kfldimxFromSteadyDuty = request.kfldimxFromSteadyDuty,
                        toleranceMbar = request.toleranceMbar,
                        overheadPercent = request.kfldimxOverheadPercent,
                        minThrottleAngle = request.minThrottleAngle
                    )
                )
            )
            val kfldrl = if (!proposal.proposesKfldrl) null else restate(
                MapDelta.build("KFLDRL", inputs.kfldrl, proposal.kfldrl, proposal.kfldrlSampleCounts),
                request.kfldrlMap, scaleX = false
            )
            // The steady-duty proposals report their change even where no cell has support.
            val reportsImx = proposal.proposesKfldimx ||
                !feedForward && (request.invertThroughKfldrl || request.kfldimxFromSteadyDuty)
            val kfldimx = if (!reportsImx || zeroDuty) null else restate(
                MapDelta.build("KFLDIMX", inputs.kfldimx, proposal.kfldimx, proposal.kfldimxSampleCounts),
                request.kfldimxMap, scaleX = true
            )
            val kfldrlNote = proposal.kfldrlNote ?: keptNote
                ?: NO_LINEARIZABLE_ROW.takeIf { kfldrl == null && !feedForward }
            return OptimizerBoostMaps(
                kfldrl, kfldimx, kfldrlNote, fixedNote,
                // A demand over 100 % duty is refused whole, and says where.
                listOfNotNull(proposal.kfldrlNote?.takeIf { feedForward }?.let { "WARNING: $it" }, ownRows)
            )
        }

        private fun inputs(request: EcuOptimizerAdapter.AnalysisRequest): BoostControlProposal.Inputs? {
            val inputs = request.boost ?: BoostControlProposal.Inputs(
                values = request.values,
                kfldrl = request.kfldrlMap ?: return null,
                kfldimx = request.kfldimxMap ?: return null
            )
            return inputs.takeIf { LOG_CHANNELS.none { inputs.values[it].isNullOrEmpty() } }
        }

        /** [delta] turned and scaled from the proposal's map into [analysed]'s. */
        private fun restate(delta: MapDelta, analysed: Map3d?, scaleX: Boolean): MapDelta {
            analysed ?: return delta
            val turned = EcuCalibrationSnapshot.isRpmOnXAxis(analysed)
            val loadAxis = if (turned) analysed.yAxis else analysed.xAxis
            // A 5120 file's axis is analysed at twice what it stores; both read the same words, so the ratio is exact.
            // A table listed without axis values has no scale to restate.
            val own = delta.current.xAxis.lastOrNull()?.takeIf { it != 0.0 }
            val factor = if (scaleX && own != null) (loadAxis.lastOrNull() ?: own) / own else 1.0
            fun restated(map: Map3d): Map3d {
                val scaled = if (factor == 1.0) map
                else Map3d(Array(map.xAxis.size) { map.xAxis[it] * factor }, map.yAxis, map.zAxis)
                return if (turned) Map3d.transpose(scaled) else scaled
            }
            val counts = if (!turned) delta.sampleCounts else Array(delta.current.xAxis.size) { column ->
                IntArray(delta.current.yAxis.size) { row -> delta.sampleCounts[row][column] }
            }
            return MapDelta.build(delta.mapName, restated(delta.current), restated(delta.suggested), counts)
        }
    }
}
