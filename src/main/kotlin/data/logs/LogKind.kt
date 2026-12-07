package data.logs

import data.model.EcuPlatform
import kotlinx.serialization.Serializable

/** The kinds of log file MxT reads. Detected from the content of a file, never from its extension. */
@Serializable
enum class LogKind(
    /** How a screen names the kind. */
    val label: String,
    /** Where the log came from, as the "source" of the Log detail sub-line. */
    val source: String,
    /** The family only this kind belongs to (a DS1 log is a MED17 log); null when several families share the kind. */
    val impliedFamily: EcuPlatform?,
) {
    ME7LOGGER_CSV("ME7Logger CSV", "ME7Logger", null),
    MXT_LOGGER_CSV("MxT Logger CSV", "MxT Logger", null),
    DS1_CSV("Dyno Spectrum DS1", "Dyno Spectrum", EcuPlatform.MED17),
    WIDEBAND_CSV("Zeitronix", "Zeitronix", null),
    UNKNOWN("unknown", "unknown", null),
}

/**
 * What a log file states about itself. Every field is null when the file does not carry it: nothing is
 * defaulted, estimated or derived from another source.
 */
@Serializable
data class LogFacts(
    val kind: LogKind,
    /** For [LogKind.UNKNOWN]: why the file is not a log MxT reads. */
    val reason: String? = null,
    /** ME7Logger "ECU identified with following data" block. */
    val partNumber: String? = null,
    val swVersion: String? = null,
    val hwNumber: String? = null,
    val swNumber: String? = null,
    /** DS1 line 1, field 2. */
    val vin: String? = null,
    /** DS1 line 1, field 3. */
    val ecuIdText: String? = null,
    /** DS1 line 1, field 5 without its "Last flash:" prefix, as carried (a path on the DS1's card). */
    val lastFlash: String? = null,
    /** ISO local date-time of the recording's start, only when the file (or a DS1 file name) states it. */
    val startedAt: String? = null,
    val durationSeconds: Double? = null,
    val rows: Int = 0,
    /** The signal names of the log, as read. */
    val signals: List<String> = emptyList(),
    /** The lines above the signal names, as read. */
    val headerLines: List<String> = emptyList(),
) {
    val recognised: Boolean get() = kind != LogKind.UNKNOWN
}
