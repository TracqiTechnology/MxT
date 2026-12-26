package ui.screens.dualinjection

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import data.project.draft.WriteTarget
import data.project.revLabel
import di.LocalMxTKoin
import domain.port.DraftRepository

/** The revision whose values the page shows: the open draft, or without one the revision a draft would start from. */
@Composable
internal fun shownRevisionLabel(target: WriteTarget): String {
    if (target is WriteTarget.ToDraft) return target.label
    val koin = LocalMxTKoin.current
    val drafts = remember(koin) { koin.getOrNull<DraftRepository>() } ?: return revLabel(0)
    val car by drafts.car.collectAsState()
    // A finished or deleted draft changes the base without changing the car.
    val version by drafts.version.collectAsState()
    return remember(car, version) { revLabel(car?.let(drafts::baseRevision)?.number ?: 0) }
}
