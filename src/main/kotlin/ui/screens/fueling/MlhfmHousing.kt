package ui.screens.fueling

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.MapSensorWizard
import domain.model.mlhfm.HousingScaling
import domain.model.mlhfm.MlhfmCurve
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor
import ui.screens.configuration.saveHardware
import ui.screens.configuration.sizeText

/** The MAF housing the MLHFM in the file was made for, and the one on the car. */
data class MafHousingUiState(
    val options: List<EcuWorkflowDescriptor.MafHousing> = emptyList(),
    val inFileMm: Double? = null,
    val onCarMm: Double? = null,
    val error: String? = null,
) {
    /** How many times as much flows at each voltage; null until both housings are said. */
    val areaRatio: Double?
        get() = if (inFileMm != null && onCarMm != null) HousingScaling.areaRatio(inFileMm, onCarMm) else null

    fun label(mm: Double): String = options.firstOrNull { it.diameterMm == mm }?.label ?: "${sizeText(mm)} mm"
}

/**
 * Which housing each MLHFM curve of the car was made for, as Closed Loop and Open Loop use it. A curve is scaled
 * only while the file's and the car's housings are both said and differ, and a curve written for the car's housing
 * is saved as that, so it is never scaled a second time.
 */
internal class MlhfmHousing(private val session: CarSession) {
    private var readCommit = session.calibration.state.value.readCommit
    private var error: String? = null

    fun state(curve: Pair<TableDefinition, Map3d>?): MafHousingUiState = MafHousingUiState(
        options = session.ecuModule.workflow.mafHousings,
        inFileMm = curve?.let { session.settings.mlhfmHousingByCurve.value[keyOf(it)] },
        onCarMm = session.settings.hardware.value.mafHousingMm,
        error = error,
    )

    /**
     * The file's curve moved to the car's housing; null when there is nothing to move. Where the filter names no
     * MLOFS but the curve carries the offset, the offset found is kept out of the scaling.
     */
    fun starting(curve: Pair<TableDefinition, Map3d>?, housing: MafHousingUiState, mlofsKgH: Double): Map3d? {
        val inFile = housing.inFileMm ?: return null
        val onCar = housing.onCarMm ?: return null
        if (curve == null || inFile == onCar) return null
        val offset = mlofsKgH.takeIf { it > 0.0 } ?: MlhfmCurve.detectMlofsKgH(curve.second)
        return HousingScaling.scale(curve.second, inFile, onCar, offset)
    }

    /**
     * Looks at a BIN read again after a write. If the curve that changed is one this loop offered ([offered], made
     * from [before] for the car's housing), it is saved as that housing's.
     */
    fun noteReadBack(
        before: Pair<TableDefinition, Map3d>?,
        offered: List<Map3d>,
        housing: MafHousingUiState,
        after: Pair<TableDefinition, Map3d>?,
    ) {
        val calibration = session.calibration.state.value
        if (calibration.isRereadPending) return
        val written = calibration.readCommit > readCommit
        readCommit = calibration.readCommit
        if (!written || before == null || after == null || housing.inFileMm == null) return
        val onCar = housing.onCarMm ?: return
        if (after.second == before.second) return
        val step = MapSensorWizard.linearZSlope(after.first) ?: return
        if (offered.none { HousingScaling.isStoredFormOf(it, after.second, step) }) return

        val key = keyOf(after)
        val saved = session.settings.mlhfmHousingByCurve.value[key]
        when (saved) {
            null -> record(key, onCar)
            onCar -> Unit
            else -> error = "This curve is already saved as ${housing.label(saved)}"
        }
    }

    /** The tuner says which housing the file's curve was made for. */
    fun setInFile(curve: Pair<TableDefinition, Map3d>?, mm: Double) {
        if (curve == null) return
        error = null
        record(keyOf(curve), mm)
    }

    fun setOnCar(mm: Double?) {
        error = session.settings.saveHardware { it.copy(mafHousingMm = mm) }
    }

    private fun record(key: String, mm: Double) {
        runCatching { session.settings.recordMlhfmHousing(key, mm) }
            .onFailure { error = "Could not save: ${it.message}" }
    }

    private fun keyOf(curve: Pair<TableDefinition, Map3d>) = HousingScaling.curveKey(curve.first, curve.second)
}
