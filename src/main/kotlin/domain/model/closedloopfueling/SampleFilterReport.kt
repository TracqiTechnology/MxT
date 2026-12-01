package domain.model.closedloopfueling

/**
 * One sample-quality filter of the closed-loop correction.
 *
 * A filter is only [applied] when the ME7 log actually carries its [channel]
 * (ME7Logger channel names, from the repo's ME7 ECU definitions). When the
 * channel is missing the filter is reported as not applied — never silently
 * guessed from other channels.
 */
data class SampleFilterReport(
    val name: String,
    val channel: String,
    val applied: Boolean,
    val removed: Int
)
