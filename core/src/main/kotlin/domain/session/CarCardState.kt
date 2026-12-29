package domain.session

import data.logs.CarLogListing
import data.project.Car
import data.project.draft.DraftState
import domain.model.ldrpid.FixedDutyRevision
import java.io.File

sealed interface CarCardState {
    data class WaitingForLogs(val revision: Int) : CarCardState
    data class FixedDutyRun(val revision: Int, val percent: Int) : CarCardState
    data class OscillationRun(val revision: Int) : CarCardState
    data class ToWrite(val count: Int) : CarCardState
    data class ChangesToFinish(val revision: Int, val count: Int) : CarCardState
    data object UpToDate : CarCardState
}

internal fun scannedCardState(
    metadata: CarCardMetadata,
    stops: Collection<StepStatus>,
    changedMaps: Set<String>,
    run: FixedDutyRevision.Resolution?,
): CarCardState? {
    val draft = (metadata.draft as? DraftState.Open)?.draft
    if (metadata.draft is DraftState.Unreadable || metadata.draft is DraftState.Lost) return null
    metadata.waitingRevision?.let { return CarCardState.WaitingForLogs(it) }
    if (draft != null) {
        run?.heldDuty?.let { return CarCardState.FixedDutyRun(draft.number, it) }
        if (run?.holdsOscillationRun == true) return CarCardState.OscillationRun(draft.number)
    }
    val ready = stops.count { it == StepStatus.READY }
    if (ready != 0) return CarCardState.ToWrite(ready)
    if (draft != null && changedMaps.isNotEmpty()) return CarCardState.ChangesToFinish(draft.number, changedMaps.size)
    return CarCardState.UpToDate
}

/** The saved inputs a customer card can check without opening a calibration or reading a log. */
@ConsistentCopyVisibility
data class CarCardMetadata private constructor(
    val draft: DraftState,
    val waitingRevision: Int?,
    private val files: Map<String, FileStamp>,
    private val knownLogs: Map<String, Int>,
) {
    companion object {
        fun read(car: Car, draft: DraftState, logs: CarLogListing): CarCardMetadata {
            val latest = car.latestRevision?.number
            // A log that could not be read is a log all the same: its revision does not wait for one.
            val notRead = logs.unread + logs.unreadable
            val waiting = latest?.takeIf { revision ->
                draft == DraftState.None && logs.byRevision[revision].isNullOrEmpty() &&
                    notRead.none { it.parentFile?.parentFile?.name == "R$revision" }
            }
            val known = logs.byRevision.values.flatten()
            val files = buildList {
                car.workingBin?.let { add(File(it)) }
                (draft as? DraftState.Open)?.draft?.binFile?.let(::add)
                val sources = car.definitions
                listOfNotNull(sources.xdf, sources.kp, sources.a2l, sources.winOlsCsv).mapTo(this, ::File)
                addAll(known.map { it.file })
                addAll(notRead)
            }.associate { it.absolutePath to FileStamp(it.length(), it.lastModified()) }
            return CarCardMetadata(draft, waiting, files, known.associate { it.id to it.revision })
        }
    }

    private data class FileStamp(val size: Long, val modified: Long)
}
