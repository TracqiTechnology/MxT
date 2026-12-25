package data.logs

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.parser.med17log.Med17LogParser
import data.project.Car
import ecu.api.EcuLogAdapter.LogConsumer
import java.util.Locale

/**
 * Checks whether a [StoredLog]'s header signals contain the channels a [LogConsumer] uses.
 *
 * Uses per-car [LogHeaderConfig] overrides and alias groups matching the real parsers, so a log
 * missing e.g. `tans` or `wnwsrm_w` is flagged ("No tans", "5 without tans") without false flags
 * on alternate column names such as `nmot_w`, `pvdg1_w`/`psrg_w`, or `plsol_w`/`plsol`/`pssol_w`.
 */
object LogChannelCheck {

    private data class ChannelRequirement(
        val displayName: String,
        val aliases: List<String>,
        val prefixAliases: List<String> = emptyList(),
    ) {
        fun presentIn(signals: Set<String>): Boolean {
            if (aliases.any { it.lowercase(Locale.ROOT) in signals }) return true
            if (prefixAliases.any { prefix ->
                    val p = prefix.lowercase(Locale.ROOT)
                    signals.any { it.startsWith(p) }
                }
            ) return true
            return false
        }
    }

    fun headerConfigFor(car: Car): LogHeaderConfig = LogHeaderConfig.fromMaps(
        me7Overrides = car.setup.settings?.logHeaders.orEmpty(),
        med17Overrides = car.setup.settings?.med17LogHeaders.orEmpty(),
    )

    /** Normalizes a log's raw signal header list into a lowercase lookup set. */
    fun normalizedSignals(rawSignals: List<String>): Set<String> {
        if (rawSignals.isEmpty()) return emptySet()
        val set = HashSet<String>(rawSignals.size * 3)
        for (raw in rawSignals) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            set.add(trimmed.lowercase(Locale.ROOT))
            val beforeParen = trimmed.substringBefore('(').trim()
            if (beforeParen.isNotEmpty()) set.add(beforeParen.lowercase(Locale.ROOT))
            val extracted = Med17LogParser.extractSignalName(trimmed).trim()
            if (extracted.isNotEmpty()) set.add(extracted.lowercase(Locale.ROOT))
        }
        return set
    }

    /**
     * Returns the display names of channels that [consumer] uses but [log] lacks (empty when complete).
     */
    fun missingChannels(car: Car, consumer: LogConsumer, log: StoredLog): List<String> =
        missingChannels(headerConfigFor(car), consumer, log.facts.kind, log.facts.signals)

    fun missingChannels(
        config: LogHeaderConfig,
        consumer: LogConsumer,
        kind: LogKind,
        rawSignals: List<String>,
    ): List<String> {
        if (rawSignals.isEmpty()) return emptyList()
        val signals = normalizedSignals(rawSignals)
        val requirements = when (kind) {
            LogKind.ME7LOGGER_CSV, LogKind.MXT_LOGGER_CSV -> me7Requirements(config.me7, consumer)
            LogKind.DS1_CSV -> ds1Requirements(config.med17, consumer)
            LogKind.WIDEBAND_CSV, LogKind.UNKNOWN -> emptyList()
        }
        return requirements.filterNot { it.presentIn(signals) }.map { it.displayName }
    }

    private fun me7Requirements(
        h: Map<Me7LogFileContract.Header, String>,
        consumer: LogConsumer,
    ): List<ChannelRequirement> {
        fun col(header: Me7LogFileContract.Header) = h[header] ?: header.defaultHeader
        val rpm = ChannelRequirement(col(Me7LogFileContract.Header.RPM_COLUMN_HEADER), listOf(col(Me7LogFileContract.Header.RPM_COLUMN_HEADER), "nmot", "nmot_w"))
        val tps = ChannelRequirement(col(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER), listOf(col(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER)))
        val duty = ChannelRequirement(col(Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER), listOf(col(Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER), "ldtvm", "ldtvm_w"))
        val boost = ChannelRequirement(col(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER), listOf(col(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)))
        val baro = ChannelRequirement(col(Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER), listOf(col(Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER)))
        val tans = ChannelRequirement(col(Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER), listOf(col(Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER)))
        val load = ChannelRequirement(col(Me7LogFileContract.Header.ENGINE_LOAD_HEADER), listOf(col(Me7LogFileContract.Header.ENGINE_LOAD_HEADER), col(Me7LogFileContract.Header.ACTUAL_LOAD_HEADER)))
        val setpoint = ChannelRequirement(
            Me7LogFileContract.SETPOINT_WORD_LABEL,
            listOf(Me7LogFileContract.SETPOINT_WORD_LABEL, Me7LogFileContract.SETPOINT_BYTE_LABEL, col(Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER)),
        )
        val stft = ChannelRequirement(col(Me7LogFileContract.Header.STFT_COLUMN_HEADER), listOf(col(Me7LogFileContract.Header.STFT_COLUMN_HEADER), "fr_w", "frm_w"))
        // The Optimizer's parser takes the profile's own setpoint and requested load, and reads no file without them.
        val requestedPressure = ChannelRequirement(col(Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER), listOf(col(Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER)))
        val requestedLoad = ChannelRequirement(col(Me7LogFileContract.Header.REQUESTED_LOAD_HEADER), listOf(col(Me7LogFileContract.Header.REQUESTED_LOAD_HEADER)))
        val mafV = ChannelRequirement(col(Me7LogFileContract.Header.MAF_VOLTAGE_HEADER), listOf(col(Me7LogFileContract.Header.MAF_VOLTAGE_HEADER)))
        val mafG = ChannelRequirement(col(Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER), listOf(col(Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER)))
        val camName = col(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER)
        val cam = ChannelRequirement(camName, listOf(camName))
        val knock = ChannelRequirement("dwkrz", emptyList(), prefixAliases = listOf("dwkrz_", "wkr_"))

        return when (consumer) {
            LogConsumer.LDRPID -> listOf(rpm, tps, duty, boost, baro, tans)
            LogConsumer.OPTIMIZER -> listOf(rpm, tps, duty, boost, baro, requestedPressure, requestedLoad, load, tans)
            LogConsumer.PLSOL -> listOf(rpm, tps, boost, baro, setpoint)
            LogConsumer.KFVPDKSD -> listOf(rpm, tps, boost, baro)
            LogConsumer.INTAKE_TEMP -> listOf(rpm, tps, tans)
            LogConsumer.WDKUGDN -> listOf(rpm, tps, cam)
            LogConsumer.CLOSED_LOOP -> listOf(rpm, stft, mafV)
            LogConsumer.OPEN_LOOP -> listOf(rpm, tps, mafG)
            LogConsumer.FKKVS -> listOf(rpm, load, stft)
            LogConsumer.KFZW_KNOCK -> listOf(rpm, load, knock)
            LogConsumer.FUEL_TRIM -> listOf(rpm, load, stft)
            LogConsumer.DUAL_INJECTION, LogConsumer.OPEN_LOOP_AFR, LogConsumer.SIMULATOR -> emptyList()
        }
    }

    private fun ds1Requirements(
        h: Map<Med17LogFileContract.Header, String>,
        consumer: LogConsumer,
    ): List<ChannelRequirement> {
        fun col(header: Med17LogFileContract.Header) = h[header] ?: header.defaultHeader
        val rpm = ChannelRequirement(col(Med17LogFileContract.Header.RPM_COLUMN_HEADER), listOf(col(Med17LogFileContract.Header.RPM_COLUMN_HEADER), "nmot_w", "nmot"))
        val tps = ChannelRequirement(col(Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER), listOf(col(Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER)))
        val duty = ChannelRequirement(
            col(Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER),
            listOf(col(Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER), col(Med17LogFileContract.Header.LDR_DUTY_CYCLE_HEADER)),
        )
        val boost = ChannelRequirement(
            col(Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER),
            listOf(col(Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER), col(Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)),
        )
        val baro = ChannelRequirement(col(Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER), listOf(col(Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER)))
        val tans = ChannelRequirement(col(Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER), listOf(col(Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER)))
        val load = ChannelRequirement(col(Med17LogFileContract.Header.ENGINE_LOAD_HEADER), listOf(col(Med17LogFileContract.Header.ENGINE_LOAD_HEADER), col(Med17LogFileContract.Header.ACTUAL_LOAD_HEADER)))
        val stft = ChannelRequirement(
            col(Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER),
            listOf(
                col(Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER),
                col(Med17LogFileContract.Header.STFT_COLUMN_HEADER),
                col(Med17LogFileContract.Header.STFT_BANK1_HEADER),
            ),
        )
        val ltft = ChannelRequirement(
            col(Med17LogFileContract.Header.LTFT_COLUMN_HEADER),
            listOf(col(Med17LogFileContract.Header.LTFT_COLUMN_HEADER), col(Med17LogFileContract.Header.LONG_TERM_FT_HEADER)),
        )
        val pfi = ChannelRequirement(
            col(Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER),
            listOf(
                col(Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_PORT_HEADER),
                col(Med17LogFileContract.Header.PFI_INJECTION_TIME_HEADER),
                col(Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER),
                col(Med17LogFileContract.Header.PORT_FUEL_SHARE_HEADER),
            ),
        )
        val knock = ChannelRequirement("dwkrz", emptyList(), prefixAliases = listOf("dwkrz_", "wkr_"))

        return when (consumer) {
            LogConsumer.LDRPID -> listOf(rpm, tps, duty, boost, baro, tans)
            LogConsumer.OPTIMIZER -> listOf(rpm, tps, boost, baro, load, tans)
            LogConsumer.PLSOL -> listOf(rpm, tps, boost, baro)
            LogConsumer.KFVPDKSD -> listOf(rpm, tps, boost, baro)
            LogConsumer.INTAKE_TEMP -> listOf(rpm, tps, tans)
            LogConsumer.FUEL_TRIM -> listOf(rpm, load, stft, ltft)
            LogConsumer.DUAL_INJECTION -> listOf(rpm, load, pfi)
            LogConsumer.KFZW_KNOCK -> listOf(rpm, load, knock)
            LogConsumer.CLOSED_LOOP, LogConsumer.OPEN_LOOP, LogConsumer.OPEN_LOOP_AFR,
            LogConsumer.WDKUGDN, LogConsumer.FKKVS, LogConsumer.SIMULATOR -> emptyList()
        }
    }
}
