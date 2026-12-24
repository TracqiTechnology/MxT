package ui.screens.plotter

import data.logs.RevisionLogStore
import data.logs.StoredLog
import ui.components.LocalizedDates
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The date shown after a revision's label in the data panel: the day the revision was created
 * (`Revision.createdAt`, an instant), as the calendar day in [zone]. `null` for "Car logs", which is no
 * revision, and for a creation time that is missing or unreadable.
 */
internal fun revisionHeaderDate(
    revision: Int,
    createdAt: String?,
    dates: LocalizedDates,
    zone: ZoneId = ZoneId.systemDefault(),
): String? {
    if (revision == RevisionLogStore.UNASSIGNED_REVISION) return null
    val created = createdAt?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
    return dates.date(created.atZone(zone).toLocalDate())
}

/**
 * When a log was recorded, as the file states it (`LogFacts.startedAt`, the recorder's own wall clock, shown
 * as written). `null` when the file states no start time, as with Zeitronix CSVs. The time the log was
 * imported (`StoredLog.addedAt`) is a different fact and is never shown in its place.
 */
internal fun logRecordedAt(log: StoredLog, dates: LocalizedDates): String? =
    log.facts.startedAt
        ?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
        ?.let(dates::dateTime)

/** `Rev. 238 · 10/14/2025`; the label alone when there is no date. */
internal fun groupTitleText(label: String, date: String?): String =
    if (date == null) label else "$label$GROUP_DATE_SEPARATOR$date"

internal const val GROUP_DATE_SEPARATOR = " · "

/** [logRecordedAt] of every log of the panel, by log id, so a row looks its text up instead of re-parsing it. */
internal fun recordedAtByLogId(logsByRevision: List<Pair<Int, List<StoredLog>>>, dates: LocalizedDates): Map<String, String?> =
    logsByRevision.flatMap { it.second }.associate { it.id to logRecordedAt(it, dates) }
