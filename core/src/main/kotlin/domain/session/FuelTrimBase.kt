package domain.session

import data.project.revLabel

/**
 * The revision a fuel trim correction is computed against: the one the logs were taken on, because that
 * is the map the car ran while the trims were recorded. It must be the draft's parent, so the draft ends
 * up as "the parent with these corrections" and applying the same logs again changes nothing. Revisions
 * that hold the same fueling maps ran the same map, so their logs count for any of them.
 */
sealed interface FuelTrimBase {
    /** Correct revision [number]'s rk_w. */
    data class OfRevision(val number: Int) : FuelTrimBase {
        val label: String get() = revLabel(number)
    }

    /** No correction is computed; [reason] is what the screen says. */
    data class Refused(val reason: String) : FuelTrimBase

    /** Nothing to say yet: no logs and no draft. */
    data object Unknown : FuelTrimBase

    companion object {
        /**
         * @param logRevisions the revisions the logs being read belong to
         * @param draftNumber the open draft's number (or the next draft's number when [draftIsOpen] is false), or null when there is none
         * @param draftParent the draft's parent revision, or null when there is no draft target
         * @param sameFuelRevisions revisions whose fueling maps are the same
         * @param referenceRevision the revision to correct when there is no draft
         * @param draftIsOpen true when [draftNumber] already exists as an open draft; false when the first write would open it
         */
        fun resolve(
            logRevisions: Set<Int>,
            draftNumber: Int?,
            draftParent: Int?,
            sameFuelRevisions: Set<Int> = emptySet(),
            referenceRevision: Int? = null,
            draftIsOpen: Boolean = true,
        ): FuelTrimBase {
            val base = draftParent ?: referenceRevision
            if (base != null && base in sameFuelRevisions &&
                logRevisions.isNotEmpty() && sameFuelRevisions.containsAll(logRevisions)
            ) {
                return OfRevision(base)
            }
            if (logRevisions.size > 1) {
                val names = logRevisions.sorted().joinToString(", ") { revLabel(it) }
                return Refused(
                    "These logs come from $names. A correction is computed against one revision's map; " +
                        "Change logs and pick logs from one revision."
                )
            }
            val logRevision = logRevisions.singleOrNull()
            if (logRevision == null) {
                return draftParent?.let { OfRevision(it) } ?: Unknown
            }
            if (draftNumber != null && draftParent != null && draftParent != logRevision) {
                val targetPhrase = if (draftIsOpen) {
                    "the draft ${revLabel(draftNumber)} starts from ${revLabel(draftParent)}"
                } else {
                    "the next draft would start from ${revLabel(draftParent)}"
                }
                return Refused(
                    "These logs were taken on ${revLabel(logRevision)}, but $targetPhrase. " +
                        "A correction fits only the map the car ran when the logs were taken: Change logs and pick " +
                        "${revLabel(draftParent)}'s logs, or start a draft from ${revLabel(logRevision)}."
                )
            }
            return OfRevision(logRevision)
        }
    }
}
