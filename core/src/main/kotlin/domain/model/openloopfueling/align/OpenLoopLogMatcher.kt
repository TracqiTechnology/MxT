package domain.model.openloopfueling.align

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import java.util.concurrent.ConcurrentHashMap

/** One ME7 log read for Open Loop. [id] tells two logs of the same [name] apart. */
class OpenLoopMe7Log(
    val id: String,
    val name: String,
    val data: Map<Me7LogFileContract.Header, List<Double>>,
) {
    val rpm: RpmTrace by lazy {
        RpmTrace.of(
            data[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].orEmpty(),
            data[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty(),
        )
    }

    /** When the log started, in seconds past the hour: ME7 log times count from here. */
    val startClock: Double? get() = data[Me7LogFileContract.Header.START_TIME_HEADER]?.firstOrNull()

    /** The log carries its own wideband channel, so it needs no other log. */
    val hasOwnWideband: Boolean get() = !data[Me7LogFileContract.Header.WIDE_BAND_O2_HEADER].isNullOrEmpty()
}

/** One external wideband (Zeitronix) log. */
class OpenLoopWidebandLog(val id: String, val name: String, val data: Map<String, List<Double>>) {
    val rpm: RpmTrace by lazy {
        RpmTrace.of(data[AfrLogFileContract.TIMESTAMP].orEmpty(), data[AfrLogFileContract.RPM_HEADER].orEmpty())
    }
}

/** An ME7 log and a wideband log, by id. */
data class LogPairKey(val me7Id: String, val widebandId: String)

data class WidebandMatch(
    val id: String,
    val name: String,
    val alignment: LogAlignment,
    /** Where the logs belong without the user's shift, if they fit on their own. */
    val automaticOffset: Double?,
)

/** What was found for one ME7 log: its open-loop pulls and the wideband logs that measured them. */
data class OpenLoopLogMatch(
    val id: String,
    val name: String,
    val openLoopPulls: Int,
    val measuredPulls: Int,
    val hasOwnWideband: Boolean,
    /** Every wideband log compared, the ones recorded with this log first, best fit first. */
    val widebands: List<WidebandMatch>,
    /** The names of the wideband logs the AFR of the measured pulls comes from. */
    val measuredBy: List<String>,
) {
    val aligned: List<WidebandMatch> get() = widebands.filter { it.alignment is LogAlignment.Aligned }
}

class OpenLoopLogMatches(val logs: List<OpenLoopLogMatch>, val aligned: List<AlignedLogs>) {
    val measuredPulls: Int get() = logs.sumOf { it.measuredPulls }

    companion object {
        val NONE = OpenLoopLogMatches(emptyList(), emptyList())
    }
}

/**
 * Pairs each ME7 log that holds open-loop pulls with the wideband logs recorded with it. A pair that [LogAligner]
 * cannot confirm is refused: its AFR belongs to another drive. Keeps the alignments it found, so shifting one pair or
 * changing the filter does not compare every log again.
 */
class OpenLoopLogMatcher {
    private val found = ConcurrentHashMap<Pair<OpenLoopMe7Log, OpenLoopWidebandLog>, LogAlignment>()

    /** [manualOffsets] are the pairs the user aligned; [beforeEach] runs before each comparison and may throw to cancel. */
    fun match(
        me7Logs: List<OpenLoopMe7Log>,
        widebandLogs: List<OpenLoopWidebandLog>,
        filter: OpenLoopPullFilter,
        stoichAfr: Double,
        embeddedAfr: (Map<Me7LogFileContract.Header, List<Double>>, Double) -> Map<String, List<Double>>,
        manualOffsets: Map<LogPairKey, Double> = emptyMap(),
        beforeEach: () -> Unit = {},
    ): OpenLoopLogMatches {
        found.keys.retainAll { (me7, wideband) -> me7 in me7Logs && wideband in widebandLogs }
        val aligned = ArrayList<AlignedLogs>()
        val matches = me7Logs.map { me7 ->
            val pulls = OpenLoopPulls.inMe7Log(me7.data, filter).size
            val compared = if (pulls == 0 || me7.hasOwnWideband) emptyList() else widebandLogs.map { wideband ->
                beforeEach()
                val automatic = found.getOrPut(me7 to wideband) { LogAligner.align(me7.rpm, wideband.rpm, me7.startClock) }
                val manual = manualOffsets[LogPairKey(me7.id, wideband.id)]
                wideband to WidebandMatch(
                    wideband.id, wideband.name,
                    if (manual != null) LogAligner.alignManually(me7.rpm, wideband.rpm, manual) else automatic,
                    (automatic as? LogAlignment.Aligned)?.offsetSeconds,
                )
            }.sortedWith(compareBy({ (_, m) -> m.alignment !is LogAlignment.Aligned }, { (_, m) -> difference(m.alignment) }))

            val fitting = compared.filter { (_, m) -> m.alignment is LogAlignment.Aligned }
            val logs = if (me7.hasOwnWideband) AlignedLogs(me7.data, embeddedAfr(me7.data, stoichAfr), 0.0)
            else AlignedLogs(me7.data, fitting.map { (wideband, m) ->
                AlignedWideband(wideband.data, (m.alignment as LogAlignment.Aligned).offsetSeconds)
            })
            val measured = OpenLoopPulls.measured(logs, filter)
            if (measured.isNotEmpty()) aligned.add(logs)
            val sources = measured.map { it.widebandIndex }.toSortedSet()
            OpenLoopLogMatch(
                me7.id, me7.name, pulls, measured.size, me7.hasOwnWideband,
                compared.map { (_, match) -> match },
                if (me7.hasOwnWideband) emptyList() else sources.map { fitting[it].second.name },
            )
        }
        return OpenLoopLogMatches(matches, aligned)
    }

    private fun difference(alignment: LogAlignment): Double = when (alignment) {
        // A pair the user aligned is the one they mean.
        is LogAlignment.Aligned -> if (alignment.manual) -1.0 else alignment.rpmDifference
        is LogAlignment.Refused -> alignment.rpmDifference ?: Double.MAX_VALUE
    }
}
