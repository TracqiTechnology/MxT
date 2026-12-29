package ui.screens.maf

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import data.project.draft.DraftCar
import di.rememberAppProjectRepository
import di.rememberBinWriteGateway
import di.rememberCalibrationRepository
import di.rememberDraftRepository
import domain.session.draftChangesFkkvs

/** The `draftFuelDiffers` of the MAF page's logs. Every place that shows those logs passes it, or it shows other ones. */
@Composable
internal fun rememberMafDraftFuelDiffers(carId: String): Boolean {
    val projects = rememberAppProjectRepository()
    val drafts = rememberDraftRepository()
    val draftVersion by drafts.version.collectAsState()
    val written by rememberBinWriteGateway().commitCount.collectAsState()
    val calibration by rememberCalibrationRepository().state.collectAsState()
    return remember(carId, draftVersion, written, calibration.definitionsInBin) {
        draftChangesFkkvs(drafts, DraftCar(carId, projects.carDir(carId)), calibration.definitionsInBin)
    }
}
