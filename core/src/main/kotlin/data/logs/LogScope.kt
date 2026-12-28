package data.logs

/**
 * Which revisions of a car a tool pools logs from by default (when the user has not made a manual pick).
 */
enum class LogScope {
    /** Default: non-other-ECU logs of the active/default revision only. */
    THIS_REVISION,
    /** The revision marked on the car, falling back to the open revision. */
    ON_THE_CAR,
    /** Every revision whose measured WOT boost agrees with the revision on the car. */
    AGREEING_REVISIONS,
    /** Revisions contiguous with the reference revision whose BIN fueling tables have not changed. */
    SINCE_FUEL_CHANGE,
    /** Every revision unconditionally (wideband logs with no ECU BIN coupling). */
    EVERY_REVISION;

    val pools: Boolean get() = this != THIS_REVISION && this != ON_THE_CAR
}
