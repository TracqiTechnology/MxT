package data.logs

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import data.model.EcuPlatform
import data.parser.med17log.Ds1TimeColumn
import domain.model.CalibrationDefaults.LEARNED_TRIM_SETTLED_MAX_SPAN
import domain.model.CalibrationDefaults.LEARNED_TRIM_SETTLED_MIN_SECONDS
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min

internal object LearnedTrimSettle {
    private const val MAX_TIME_SAMPLES = 512
    data class Span(val min: Double, val max: Double) {
        fun including(other: Span) = Span(min(min, other.min), max(max, other.max))
        val moves: Boolean get() = max > min
        val stable: Boolean get() = max - min <= LEARNED_TRIM_SETTLED_MAX_SPAN + 1e-12
    }

    enum class Signal { MULTIPLICATIVE, ADDITIVE, WHOLE_ADAPTATION }

    data class TrimLog(val spans: Map<Signal, Span>, val seconds: Double)
    private data class Column(val index: Int, val scale: Double = 1.0, val offset: Double = 0.0)

    /** ISO-8859-1 also preserves ASCII channel names in UTF-8 exports, including BOMs handled by the index. */
    fun read(log: StoredLog, family: EcuPlatform, config: LogHeaderConfig): TrimLog? {
        val ds1 = log.facts.kind == LogKind.DS1_CSV
        val med17 = ds1 || (family == EcuPlatform.MED17 && log.facts.kind == LogKind.MXT_LOGGER_CSV)
        val preview = BoostAgreement.readPreviewLines(log.file, 80)
        val timeName = if (med17) config.med17[Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]
            else config.me7[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]
        val delimiter = detectCsvDelimiter(preview, timeName)
        val header = BoostAgreement.findMe7NamesRow(preview, delimiter, timeName)
        if (header < 0) return null
        val names = BoostAgreement.splitHeaderColumns(preview[header], delimiter)
        val index = if (med17) BoostAgreement.buildDs1ColumnIndex(names) else BoostAgreement.buildColumnIndex(names)
        fun col(vararg aliases: String) = BoostAgreement.firstMatchingCol(index, *aliases)
            .takeIf { it >= 0 }?.let { Column(it) }

        val additive = if (med17) Med17LogFileContract.ADDITIVE_ADAPTATION_LABEL else Me7LogFileContract.ADDITIVE_ADAPTATION_LABEL
        val columns = buildMap {
            col(additive)?.let { put(Signal.ADDITIVE, it.copy(scale = 0.01)) }
            if (med17) {
                val fra = Med17LogFileContract.Header.LTFT_COLUMN_HEADER
                val long = Med17LogFileContract.Header.LONG_TERM_FT_HEADER
                val percent = Med17LogFileContract.Header.LTFT_PERCENT_HEADER
                val multiplicative = col(config.med17[fra] ?: fra.defaultHeader, fra.defaultHeader)
                val whole = col(config.med17[long] ?: long.defaultHeader, long.defaultHeader)
                    ?: col(config.med17[percent] ?: percent.defaultHeader, percent.defaultHeader)?.copy(scale = 0.01, offset = 1.0)
                if (multiplicative != null) put(Signal.MULTIPLICATIVE, multiplicative)
                else if (whole != null) put(Signal.WHOLE_ADAPTATION, whole)
            } else {
                val fra = Me7LogFileContract.Header.LTFT_COLUMN_HEADER
                col(config.me7[fra] ?: fra.defaultHeader)?.let { put(Signal.MULTIPLICATIVE, it) }
            }
        }
        val lastColumn = columns.values.maxOfOrNull { it.index } ?: return null
        val spans = mutableMapOf<Signal, Span>()
        var firstTime: Double? = null
        var lastTime: Double? = null
        val sampleTimes = ArrayList<Double>()
        log.file.bufferedReader(Charsets.ISO_8859_1).useLines { lines ->
            for (line in lines.drop(header + 1)) {
                val fields = BoostAgreement.splitRowUpTo(line, delimiter, lastColumn) ?: continue
                val time = parseLogDouble(fields[0], delimiter) ?: continue
                if (ds1 && sampleTimes.size < MAX_TIME_SAMPLES) sampleTimes.add(time)
                var hasTrim = false
                for ((signal, column) in columns) {
                    val raw = parseLogDouble(fields[column.index], delimiter) ?: continue
                    val value = column.offset + raw * column.scale
                    val point = Span(value, value)
                    spans[signal] = spans[signal]?.including(point) ?: point
                    hasTrim = true
                }
                if (hasTrim) {
                    if (firstTime == null) firstTime = time
                    lastTime = time
                }
            }
        }
        if (spans.isEmpty()) return null
        val seconds = ((lastTime ?: 0.0) - (firstTime ?: 0.0)).coerceAtLeast(0.0) *
            if (ds1) Ds1TimeColumn.secondsPerUnit(sampleTimes) else 1.0
        return TrimLog(spans, seconds)
    }

    fun firstDayExclusions(
        changes: Set<Int>,
        logsByRevision: Map<Int, List<StoredLog>>,
        trims: Map<String, TrimLog>,
        zone: ZoneId,
    ): Set<String> = buildSet {
        val revisions = changes.sorted()
        for ((index, changed) in revisions.withIndex()) {
            val next = revisions.getOrNull(index + 1)
            val dated = logsByRevision.asSequence()
                .filter { (rev, _) -> rev >= changed && (next == null || rev < next) }
                .flatMap { (_, logs) -> logs.asSequence() }
                .filter { it.id in trims }
                .mapNotNull { log -> LogRange.recordedAt(log, zone)?.let { log to it } }
                .sortedWith(compareBy({ it.second }, { it.first.name }, { it.first.id }))
                .toList()
            val firstDay = dated.firstOrNull()?.second?.toLocalDate() ?: continue
            val drive = dated.takeWhile { it.second.toLocalDate() == firstDay }.map { it.first }

            var envelope = emptyMap<Signal, Span>()
            var seconds = 0.0
            var runStart = 0
            var settledAt = drive.size
            for ((i, log) in drive.withIndex()) {
                val trim = trims.getValue(log.id)
                if (trim.spans.values.none { it.moves }) continue
                val combined = envelope.toMutableMap()
                for ((signal, range) in trim.spans) {
                    combined[signal] = combined[signal]?.including(range) ?: range
                }
                if (combined.values.all { it.stable }) {
                    if (envelope.isEmpty()) runStart = i
                    envelope = combined
                    seconds += trim.seconds
                } else {
                    runStart = i
                    envelope = trim.spans.takeIf { it.values.all { range -> range.stable } }.orEmpty()
                    seconds = if (envelope.isEmpty()) 0.0 else trim.seconds
                }
                if (seconds >= LEARNED_TRIM_SETTLED_MIN_SECONDS) {
                    settledAt = runStart
                    break
                }
            }
            drive.take(settledAt).mapTo(this) { it.id }
        }
    }
}
