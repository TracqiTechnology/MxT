package data.logs

import data.project.Car
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** An ISO local date at either end overrides that car's rolling default. */
@Serializable
data class LogDateRange(val from: String? = null, val to: String? = null)

object LogRange {
    fun recordedAt(log: StoredLog, zone: ZoneId): LocalDateTime? =
        log.facts.startedAt?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
            ?: localTime(log.addedAt, zone)

    fun dateOf(log: StoredLog, zone: ZoneId): LocalDate? = recordedAt(log, zone)?.toLocalDate()

    fun defaults(car: Car, logs: List<StoredLog>, zone: ZoneId): ClosedRange<LocalDate>? {
        val dates = logs.mapNotNull { dateOf(it, zone) }
        val newest = dates.maxOrNull() ?: return null
        val revision = car.revisions.sortedBy { it.number }.zipWithNext().lastOrNull { (before, after) ->
            car.definitionFor(before.number)?.id != car.definitionFor(after.number)?.id
        }?.second
        val from = localTime(revision?.createdAt, zone)?.toLocalDate() ?: dates.min()
        return from..newest
    }

    fun resolve(car: Car, logs: List<StoredLog>, zone: ZoneId): ClosedRange<LocalDate>? =
        defaults(car, logs, zone)?.let { resolve(car.logRange, it) }

    fun resolve(override: LogDateRange?, defaults: ClosedRange<LocalDate>): ClosedRange<LocalDate> =
        (parse(override?.from) ?: defaults.start)..(parse(override?.to) ?: defaults.endInclusive)

    fun inRange(log: StoredLog, range: ClosedRange<LocalDate>?, zone: ZoneId): Boolean =
        range == null || dateOf(log, zone)?.let { it in range } != false

    fun parse(raw: String?): LocalDate? = raw?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    fun overrideFor(from: LocalDate?, to: LocalDate?, defaults: ClosedRange<LocalDate>): LogDateRange? {
        val range = LogDateRange(
            from = from?.takeUnless { it == defaults.start }?.toString(),
            to = to?.takeUnless { it == defaults.endInclusive }?.toString(),
        )
        return range.takeUnless { it.from == null && it.to == null }
    }

    private fun localTime(instant: String?, zone: ZoneId): LocalDateTime? =
        instant?.let { runCatching { LocalDateTime.ofInstant(Instant.parse(it), zone) }.getOrNull() }
}
