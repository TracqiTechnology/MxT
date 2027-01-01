package data.logs

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logger.configuredLogTimeName
import data.parser.med17log.Ds1ColumnName
import data.parser.med17log.Med17LogParser
import data.profile.ConfigurationProfile
import data.project.Car
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.med17.rows.Med17RowChannels
import domain.model.platform.CalibrationPlatform
import domain.model.simulator.plant.PlantLogColumns
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.registry.EcuModules
import java.util.Locale

/**
 * Checks whether a [StoredLog]'s header signals contain the channels a [LogConsumer] uses.
 *
 * Uses per-car [LogHeaderConfig] overrides and alias groups matching the real parsers, so a log
 * missing e.g. `tans` or `wnwsrm_w` is flagged ("No tans", "5 without tans") without false flags
 * on alternate column names such as `nmot_w`, `pvdg1_w`/`psrg_w`, or `plsol_w`/`plsol`/`pssol_w`.
 */
object LogChannelCheck {

    data class StepChannel(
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

    fun headerConfigFor(settings: ConfigurationProfile?): LogHeaderConfig = LogHeaderConfig.fromMaps(
        me7Overrides = settings?.logHeaders.orEmpty(),
        med17Overrides = settings?.med17LogHeaders.orEmpty(),
    )

    /** The time column the owning car names in Setup, including a recorded profile's settings. */
    fun timeNameFor(car: Car, settings: ConfigurationProfile?): String? {
        val name = if (ds1Reader(car)) settings?.med17LogHeaders?.get(Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER.name)
        else settings?.logHeaders?.get(Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER.name)
        return configuredLogTimeName(name)
    }

    /** Normalizes a log's raw signal header list into a lowercase lookup set. */
    private fun normalizedSignals(rawSignals: List<String>, ds1: Boolean): Set<String> = buildSet {
        for (raw in rawSignals) {
            if (ds1) {
                val name = Ds1ColumnName.read(raw)
                if (name.raw.isNotEmpty()) {
                    add(name.raw.lowercase(Locale.ROOT))
                    add(name.signal.lowercase(Locale.ROOT))
                }
            } else {
                val name = raw.trim()
                if (name.isNotEmpty()) add(name.lowercase(Locale.ROOT))
            }
        }
    }

    /**
     * Returns the display names of channels that [consumer] uses but [log] lacks (empty when complete).
     */
    fun missingChannels(
        car: Car,
        consumer: LogConsumer,
        log: StoredLog,
        config: LogHeaderConfig,
        platform: CalibrationPlatform? = null,
    ): List<String> {
        val missing = missingChannels(
            config, consumer, log.facts.kind, log.facts.signals, ds1Reader(car),
        )
        val rowChannels = when (platform) {
            CalibrationPlatform.STOCK -> if (ds1Reader(car)) stockRowChannels(config.med17, consumer) else emptyList()
            CalibrationPlatform.MED17_DS1 -> ds1RowChannels(config.med17, consumer)
            else -> emptyList()
        }
        if (rowChannels.isEmpty()) return missing
        val signals = normalizedSignals(log.facts.signals, usesDs1Names(log.facts.kind, ds1Reader(car)))
        return missing + rowChannels.filterNot { it.presentIn(signals) }.map { it.displayName }
    }

    internal fun usesDs1Names(kind: LogKind, ds1Reader: Boolean): Boolean =
        kind == LogKind.DS1_CSV || (kind == LogKind.MXT_LOGGER_CSV && ds1Reader)

    fun ds1Reader(car: Car): Boolean = LogKind.DS1_CSV in EcuModules.forPlatform(car.family).logs.acceptedLogKinds

    /** The channels Logger can select from the current source, including both kinds of fuel trim. */
    fun stepChannels(
        config: LogHeaderConfig,
        consumer: LogConsumer,
        ds1Reader: Boolean,
        stockDefinition: Boolean = false,
    ): List<StepChannel> {
        if (!ds1Reader) return me7Requirements(config.me7, consumer)
        val required = ds1Requirements(config.med17, consumer)
        val recordingChannels = if (consumer == LogConsumer.FUEL_TRIM) {
            required.dropLast(1) + trimChannels(config.med17)
        } else {
            required
        }
        return recordingChannels + if (stockDefinition) stockRowChannels(config.med17, consumer) else emptyList()
    }

    private fun stockRowChannels(
        headers: Map<Med17LogFileContract.Header, String>,
        consumer: LogConsumer,
    ): List<StepChannel> = if (consumer == LogConsumer.KFZW_KNOCK) {
        Med17RowChannels.STOCK_LOGGER.map { name ->
            val header = Med17LogFileContract.Header.entries.first { it.defaultHeader == name }
            StepChannel(name, listOf(headers[header] ?: name, name))
        }
    } else {
        emptyList()
    }

    /** These channels describe a Dyno Spectrum log, not a signal offered by the Logger. */
    fun ds1OnlyNames(car: Car, config: LogHeaderConfig): Set<String> {
        if (!ds1Reader(car)) return emptySet()
        val names = config.med17
        return listOf(
            Med17LogFileContract.Header.MAP_SWITCH_HEADER,
            Med17LogFileContract.Header.ETHANOL_CONTENT_HEADER,
            Med17LogFileContract.Header.FUEL_BLEND_HEADER,
            Med17LogFileContract.Header.IGNITION_BLEND_HEADER,
            Med17LogFileContract.Header.LOAD_BLEND_HEADER,
        ).flatMap { listOfNotNull(it.defaultHeader, names[it]) }
            .mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    }

    private fun ds1RowChannels(
        headers: Map<Med17LogFileContract.Header, String>,
        consumer: LogConsumer,
    ): List<StepChannel> {
        val blend = when (consumer) {
            LogConsumer.KFZW_KNOCK -> Med17LogFileContract.Header.IGNITION_BLEND_HEADER
            LogConsumer.FUEL_TRIM, LogConsumer.DUAL_INJECTION -> Med17LogFileContract.Header.FUEL_BLEND_HEADER
            LogConsumer.PLSOL -> Med17LogFileContract.Header.LOAD_BLEND_HEADER
            else -> return emptyList()
        }
        return listOf(Med17LogFileContract.Header.MAP_SWITCH_HEADER, Med17LogFileContract.Header.ETHANOL_CONTENT_HEADER, blend).map {
            StepChannel("${it.title.lowercase()} of a DS1 log", listOf(headers[it] ?: it.defaultHeader, it.defaultHeader))
        }
    }

    private fun trimChannels(headers: Map<Med17LogFileContract.Header, String>): List<StepChannel> {
        fun trim(vararg names: Med17LogFileContract.Header) =
            channel(*names.map { headers[it] ?: it.defaultHeader }.toTypedArray())
        return listOf(
            trim(Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER,
                Med17LogFileContract.Header.STFT_COLUMN_HEADER, Med17LogFileContract.Header.STFT_PERCENT_HEADER),
            trim(Med17LogFileContract.Header.LTFT_COLUMN_HEADER,
                Med17LogFileContract.Header.LONG_TERM_FT_HEADER, Med17LogFileContract.Header.LTFT_PERCENT_HEADER),
        )
    }

    fun missingChannels(
        config: LogHeaderConfig,
        consumer: LogConsumer,
        kind: LogKind,
        rawSignals: List<String>,
        ds1Reader: Boolean = kind == LogKind.DS1_CSV,
    ): List<String> {
        if (rawSignals.isEmpty()) return emptyList()
        val signals = normalizedSignals(rawSignals, usesDs1Names(kind, ds1Reader))
        val requirements = when (kind) {
            LogKind.DS1_CSV -> ds1Requirements(config.med17, consumer)
            LogKind.MXT_LOGGER_CSV -> if (ds1Reader) ds1Requirements(config.med17, consumer) else me7Requirements(config.me7, consumer)
            LogKind.ME7LOGGER_CSV -> me7Requirements(config.me7, consumer)
            LogKind.WIDEBAND_CSV, LogKind.UNKNOWN -> emptyList()
        }
        return requirements.filterNot { it.presentIn(signals) }.map { it.displayName }
    }

    /**
     * VE Model reads a log with the Optimizer's parser and, where that gives nothing, with the Alpha-N reader, so it
     * lacks a column only when neither can take the file; the Alpha-N reader's are named then, the shorter list.
     */
    fun missingVeModelChannels(car: Car, log: StoredLog, config: LogHeaderConfig): List<String> {
        val optimizer = missingChannels(car, LogConsumer.OPTIMIZER, log, config)
        if (optimizer.none { it != "tans" }) return optimizer
        val names = config.me7
        val signals = normalizedSignals(log.facts.signals, ds1 = false)
        return listOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER,
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER,
            Me7LogFileContract.Header.THROTTLE_MODEL_AIRFLOW_HEADER,
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER,
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER,
            Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER,
        ).map { channel(names[it] ?: it.defaultHeader) }
            .filterNot { it.presentIn(signals) }
            .map { it.displayName }
    }

    /** A column under one of [names]; the first is what the screen calls it. */
    private fun channel(vararg names: String) = StepChannel(names.first(), names.toList())

    /**
     * The columns each tool's reader takes no file without, in the reader's own names: the profile's where
     * [data.parser.me7log.Me7LogParser] or the WDKUGDN reader reads them, fixed ones where the tool reads the log
     * itself. The time column is left out: a file without one is not recognised as a log. `tans` is the one column
     * listed that a parser does without, where the tool uses it.
     */
    private fun me7Requirements(
        h: Map<Me7LogFileContract.Header, String>,
        consumer: LogConsumer,
    ): List<StepChannel> {
        fun col(header: Me7LogFileContract.Header) = channel(h[header] ?: header.defaultHeader)
        val rpm = col(Me7LogFileContract.Header.RPM_COLUMN_HEADER)
        val tps = col(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER)
        val duty = col(Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER)
        val boost = col(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)
        val baro = col(Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER)
        val tans = col(Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER)
        val load = col(Me7LogFileContract.Header.ENGINE_LOAD_HEADER)
        val plant = PlantLogColumns.forMe7(h)
        fun plantChannel(vararg names: String) = channel(*plant.orderedNames(*names).toTypedArray())

        fun trimmed() = listOf(
            rpm,
            col(Me7LogFileContract.Header.STFT_COLUMN_HEADER),
            col(Me7LogFileContract.Header.LTFT_COLUMN_HEADER),
            col(Me7LogFileContract.Header.MAF_VOLTAGE_HEADER),
            tps,
            col(Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER),
            load,
        )

        return when (consumer) {
            LogConsumer.LDRPID -> listOf(rpm, tps, duty, boost, baro, col(Me7LogFileContract.Header.SELECTED_GEAR_HEADER), tans)
            LogConsumer.OPTIMIZER -> listOf(
                rpm, tps, duty, boost, baro,
                col(Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER),
                col(Me7LogFileContract.Header.REQUESTED_LOAD_HEADER),
                load, tans,
            )
            LogConsumer.PLSOL -> listOf(load, boost, baro, tps)
            LogConsumer.KFVPDKSD -> listOf(rpm, tps, boost, baro)
            LogConsumer.CLOSED_LOOP -> trimmed()
            LogConsumer.OPEN_LOOP -> trimmed() + listOf(
                col(Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER),
                col(Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER),
                col(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER),
            )
            LogConsumer.WDKUGDN -> listOf(rpm, tps, col(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER))
            LogConsumer.INTAKE_TEMP -> listOf(
                plantChannel("nmot", "nmot_w"), plantChannel("wdkba", "wped_w"), plantChannel("tans", "tanslin"),
            )
            LogConsumer.FKKVS -> FkkvsAnalyzer.requiredColumnNames(plant).map { StepChannel(it.first(), it) }
            LogConsumer.KFZW_KNOCK -> listOf(
                plantChannel("nmot", "nmot_w"), plantChannel("rl_w", "rl"),
                StepChannel("dwkrz", emptyList(), prefixAliases = listOf("dwkrz", "wkrdya")),
            )
            LogConsumer.GEARS -> listOf(
                channel(*listOfNotNull(h[Me7LogFileContract.Header.RPM_COLUMN_HEADER]?.trim()?.takeIf { it.isNotEmpty() }, "nmot", "nmot_w").distinct().toTypedArray()),
                channel("vfzg_w", "vfil_w", "vfzg"),
            )
            LogConsumer.FUEL_TRIM, LogConsumer.DUAL_INJECTION, LogConsumer.OPEN_LOOP_AFR, LogConsumer.SIMULATOR ->
                emptyList()
        }
    }

    /** As [me7Requirements], for what [Med17LogParser] takes no file without. */
    private fun ds1Requirements(
        h: Map<Med17LogFileContract.Header, String>,
        consumer: LogConsumer,
    ): List<StepChannel> {
        fun name(header: Med17LogFileContract.Header) = h[header] ?: header.defaultHeader
        fun col(vararg headers: Med17LogFileContract.Header) = channel(*headers.map(::name).toTypedArray())
        val rpm = col(Med17LogFileContract.Header.RPM_COLUMN_HEADER)
        val tps = col(Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER)
        val duty = col(
            Med17LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER,
            Med17LogFileContract.Header.LDR_DUTY_CYCLE_HEADER,
        )
        val boost = col(
            Med17LogFileContract.Header.PRE_THROTTLE_PRESSURE_HEADER,
            Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER,
        )
        val baro = channel(name(Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER), "pus_w")
        val tans = channel(name(Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER), "tanslin")
        val load = col(Med17LogFileContract.Header.ENGINE_LOAD_HEADER)
        val plant = PlantLogColumns.forMed17(h)
        fun plantChannel(vararg names: String) = channel(*plant.orderedNames(*names).toTypedArray())

        return when (consumer) {
            LogConsumer.LDRPID -> listOf(rpm, tps, duty, boost, baro, tans)
            LogConsumer.OPTIMIZER -> listOf(
                rpm, tps, duty, boost, baro,
                col(Med17LogFileContract.Header.REQUESTED_PRESSURE_HEADER),
                col(Med17LogFileContract.Header.REQUESTED_LOAD_HEADER, Med17LogFileContract.Header.REQUESTED_LOAD_ALT_HEADER),
                load, tans,
            )
            // The PLSOL reader takes its boost from the absolute pressure channel only.
            LogConsumer.PLSOL -> listOf(load, col(Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER), baro, tps)
            LogConsumer.KFVPDKSD -> listOf(rpm, tps, boost, baro)
            LogConsumer.INTAKE_TEMP -> listOf(
                plantChannel("nmot_w", "nmot"), plantChannel("wdkba", "wped_w"), plantChannel("tans", "tanslin"),
            )
            LogConsumer.FUEL_TRIM -> listOf(
                rpm, load,
                channel(*trimChannels(h).flatMap { it.aliases }.toTypedArray()),
            )
            LogConsumer.DUAL_INJECTION -> listOf(
                rpm,
                col(
                    Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER,
                    Med17LogFileContract.Header.PFI_SPLIT_FACTOR_UNLIM_HEADER,
                ),
            )
            LogConsumer.KFZW_KNOCK -> listOf(
                plantChannel("nmot_w", "nmot"), plantChannel("rl_w", "rl"),
                StepChannel(
                    "dwkrz", emptyList(),
                    prefixAliases = listOf("dwkrz", "wkrv", "wkrmav", "wkrdya", "igctl_agknkcor"),
                ),
            )
            LogConsumer.CLOSED_LOOP, LogConsumer.OPEN_LOOP, LogConsumer.OPEN_LOOP_AFR,
            LogConsumer.WDKUGDN, LogConsumer.FKKVS, LogConsumer.GEARS, LogConsumer.SIMULATOR -> emptyList()
        }
    }
}
