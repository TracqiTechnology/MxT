package domain.model.logplotter

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.med17log.Med17LogParser
import domain.model.simulator.plant.PullSimulationResult

/**
 * A simulated base and candidate pull, to look at in the Plotter beside the car's real logs. They are held in memory only:
 * no file, no place among the car's logs, and nothing that fits an engine model or a map reads them.
 */
data class PlotterRun(
    val carId: String,
    /** Tells one opening of a run from the next. */
    val runId: String,
    val base: LogTable,
    val candidate: LogTable,
) {
    val tables: List<LogTable> get() = listOf(base, candidate)

    companion object {
        const val SIDE_PREFIX = "sim:"
        const val BASE_ID = "sim:base"
        const val CANDIDATE_ID = "sim:candidate"

        /** One side of a run as a table, under the column names [headers] set for this platform's logs. */
        fun table(
            id: String,
            label: String,
            revision: Int?,
            platform: EcuPlatform,
            result: PullSimulationResult,
            headers: Map<Me7LogFileContract.Header, String> = emptyMap(),
        ): LogTable {
            val dynoSpectrum = LogKind.DS1_CSV in ecu.registry.EcuModules.forPlatform(platform).logs.acceptedLogKinds
            val channels = if (dynoSpectrum) result.toMed17LogMap().channels else result.toMe7LogMap(headers).channels
            val time = DoubleArray(result.steps.size) { result.steps[it].timeSec }
            // What the scenario is: the pedal is down for the whole run, in one gear.
            fun held(name: String, unit: String, value: Double) = LogChannel(name, name, unit, values = DoubleArray(time.size) { value })
            // The run has its gear already, unless Setup names that column otherwise; the pulls are read by this name.
            val scenario = listOf(held("wped_w", "%", 100.0), held("gangi", "", result.conditions.gear.toDouble()))
                .filterNot { added -> channels.any { it.name == added.name } }
            return UniversalLogLoader.assemble(
                id, label, revision, sourceFile = null, kind = if (dynoSpectrum) LogKind.DS1_CSV else LogKind.ME7LOGGER_CSV,
                timeSec = time, rawChannels = channels + scenario
            )
        }

        /**
         * [table] with each channel under the id, name and unit a real log in [real] has for the same signal, since a
         * pane draws by channel id: a Dyno Spectrum header reads `Eng spd(nmot_w) (1/min)`.
         */
        fun namedAs(table: LogTable, real: List<LogTable>): LogTable {
            if (real.isEmpty()) return table
            val bySignal = HashMap<String, LogChannel>()
            real.forEach { log ->
                log.channels.filterNot { it.isDerived }.forEach {
                    bySignal.putIfAbsent(Med17LogParser.extractSignalName(it.name).trim().lowercase(), it)
                }
            }
            val taken = HashSet<String>()
            val channels = table.channels.filterNot { it.isDerived }.map { channel ->
                val match = bySignal[channel.name.lowercase()]?.takeIf { it.id !in taken } ?: return@map channel
                taken += match.id
                // Airflow is the one quantity loggers write in more than one unit under one name.
                val perHour = match.unit.contains("kg/h", ignoreCase = true) && channel.unit == "g/s"
                LogChannel(
                    id = match.id, name = match.name, unit = match.unit.ifBlank { channel.unit }, alias = match.alias,
                    values = if (perHour) DoubleArray(channel.values.size) { channel.values[it] * 3.6 } else channel.values
                )
            }
            return UniversalLogLoader.assemble(table.id, table.label, table.revision, null, table.kind, table.timeSec, channels)
        }
    }
}
