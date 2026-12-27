package ui.screens.fueling

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.MapSensorWizard
import domain.model.mlhfm.HousingScaling
import domain.model.mlhfm.MlhfmCurve
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor
import ui.screens.configuration.saveHardware

/** The MAF housing the MLHFM in the file was made for, and the one on the car. */
data class MafHousingUiState(
    val options: List<EcuWorkflowDescriptor.MafHousing> = emptyList(),
    val inFileMm: Double? = null,
    val onCarMm: Double? = null,
    val error: String? = null,
    /** The housing of a curve that was written could not be saved, and can be tried again. */
    val canRetry: Boolean = false,
    /** Which curve [inFileMm] is about. */
    val curveKey: String? = null,
) {
    /** How many times as much flows at each voltage; null until both housings are said. */
    val areaRatio: Double?
        get() = if (inFileMm != null && onCarMm != null) HousingScaling.areaRatio(inFileMm, onCarMm) else null

    /** The car's housing is said and the file's is not: nothing that depends on it can be written. */
    val fileUnknown: Boolean get() = onCarMm != null && inFileMm == null

    /** Either housing is said, so what a page shows depends on which curve the BIN holds. */
    val anySaid: Boolean get() = inFileMm != null || onCarMm != null

    /** Both are said and they differ, so the file's curve is moved to the car's. */
    val differs: Boolean get() = inFileMm != null && onCarMm != null && inFileMm != onCarMm

    fun label(mm: Double): String = housingLabel(options, mm)
}

/** Which of the two curves the page shows and writes, while the car's housing is not the file's. */
enum class CurveChoice(val label: String) { STARTING("Starting curve"), LOG("Log correction") }

internal const val FILE_HOUSING_UNKNOWN = "Choose the MAF housing the file's MLHFM was made for"
internal const val BIN_BEING_READ = "Reading the BIN…"
internal const val LOGS_BEING_READ = "Reading the logs"

/**
 * What the reread of a page's own write may leave on it: the log correction the written curve was taken from, if it
 * still holds, and the edit that was written. Everything else on the page was made from the old bytes.
 */
internal class OwnReadBack(val correction: Any?, val edit: Map3d?)

/**
 * Which housing each MLHFM curve of the car was made for, as Closed Loop and Open Loop use it. A curve is scaled
 * only while the file's and the car's housings are both said and differ, and a curve written for the car's housing
 * is saved as that, so it is never scaled a second time.
 */
internal class MlhfmHousing(private val session: CarSession) {
    /** A write that has not been seen in the BIN yet: what was submitted, and the housings it was made for. */
    private data class Submitted(
        val commit: Long,
        val definition: TableDefinition,
        val curve: Map3d,
        /** The curve the BIN held, which [inFileMm] is about. */
        val fileKey: String?,
        val inFileMm: Double?,
        val onCarMm: Double?,
        /** The computed log correction [curve] was taken from; null for a starting curve. */
        val correction: Any?,
        val edit: Map3d?,
    )

    /** A written curve whose housing the car could not keep. */
    private data class Unsaved(val key: String, val diameterMm: Double, val message: String)

    private var submitted: Submitted? = null
    private var unsaved: Unsaved? = null
    private var error: String? = null

    fun state(curve: Pair<TableDefinition, Map3d>?): MafHousingUiState {
        val key = curve?.let(::keyOf)
        val lost = unsaved?.takeIf { it.key == key }
        return MafHousingUiState(
            options = session.ecuModule.workflow.mafHousings,
            inFileMm = key?.let { session.settings.mlhfmHousingByCurve.value[it] },
            onCarMm = session.settings.hardware.value.mafHousingMm,
            error = lost?.message ?: error,
            canRetry = lost != null,
            curveKey = key,
        )
    }

    /**
     * The offset left out of this page's scaling, correction and fit: the filter's, or, where it names none while
     * the curve is moved to another housing, the one the curve's values carry.
     */
    fun offset(curve: Pair<TableDefinition, Map3d>?, housing: MafHousingUiState, mlofsKgH: Double): Double =
        if (curve != null && housing.differs && mlofsKgH <= 0.0) MlhfmCurve.detectMlofsKgH(curve.second) else mlofsKgH

    /** The file's curve moved to the car's housing; null when there is nothing to move. */
    fun starting(curve: Pair<TableDefinition, Map3d>?, housing: MafHousingUiState, mlofsKgH: Double): Map3d? {
        if (curve == null || !housing.differs) return null
        return HousingScaling.scale(curve.second, housing.inFileMm!!, housing.onCarMm!!, offset(curve, housing, mlofsKgH))
    }

    /**
     * A write is on its way to the BIN and not read back yet, so the page's curve is the old one. That holds for this
     * page's own write whatever the car is said to have since, and for any write while a housing is said.
     */
    fun rereadPending(housing: MafHousingUiState): Boolean {
        val calibration = session.calibration.state.value
        val ownUnread = submitted?.let { calibration.readCommit < it.commit } == true
        return ownUnread || (housing.anySaid && calibration.isRereadPending)
    }

    /**
     * Runs [write], keeping what it submits until the BIN is read back: the housing is saved for the curve that was
     * written, whatever the page offers or the car is said to have by then. [correction] is the computed log correction
     * [curve] was taken from and [edit] the hand edit that [curve] is, each null otherwise.
     */
    fun <T> write(
        definition: TableDefinition,
        curve: Map3d,
        housing: MafHousingUiState,
        correction: Any?,
        edit: Map3d?,
        succeeded: (T) -> Boolean,
        write: () -> T,
    ): T {
        val previous = submitted
        val onCar = session.settings.hardware.value.mafHousingMm
        val inFile = housing.curveKey?.let { session.settings.mlhfmHousingByCurve.value[it] }
        // A car with neither housing said has nothing to keep track of.
        if (onCar != null || inFile != null) {
            submitted = Submitted(
                session.binWriter.commitCount.value + 1, definition, curve, housing.curveKey, inFile, onCar,
                correction, edit,
            )
        }
        var done = false
        try {
            return write().also { done = succeeded(it) }
        } finally {
            if (!done) submitted = previous
        }
    }

    /**
     * Looks at a BIN read again after this page's write, and saves the housing of the curve written. Null when [after]
     * is not that reread.
     */
    fun noteReadBack(after: Pair<TableDefinition, Map3d>?): OwnReadBack? {
        val written = submitted ?: return null
        val calibration = session.calibration.state.value
        if (calibration.isRereadPending || calibration.isReading || calibration.readCommit < written.commit) return null
        submitted = null
        val curve = after?.takeIf {
            it.first.tableName == written.definition.tableName && it.first.zAxis.address == written.definition.zAxis.address
        }
        val step = curve?.let { MapSensorWizard.linearZSlope(it.first) }
        if (curve == null || step == null || !HousingScaling.isStoredFormOf(written.curve, curve.second, step)) {
            return OwnReadBack(correction = null, edit = null)
        }
        // Asked before the written curve's own housing is saved below.
        val sameHousings = session.settings.hardware.value.mafHousingMm == written.onCarMm &&
            written.fileKey?.let { session.settings.mlhfmHousingByCurve.value[it] } == written.inFileMm
        written.onCarMm?.let { onCar ->
            val key = keyOf(curve)
            when (val saved = session.settings.mlhfmHousingByCurve.value[key]) {
                null -> keep(key, onCar)
                onCar -> Unit
                else -> error = "This curve is already saved as ${state(curve).label(saved)}"
            }
        }
        return if (sameHousings) OwnReadBack(written.correction, written.edit) else OwnReadBack(null, null)
    }

    /** Saves the housing of a written curve again. The BIN is not written. */
    fun retry() {
        unsaved?.let { keep(it.key, it.diameterMm) }
    }

    /** The tuner says which housing the file's curve was made for. */
    fun setInFile(curve: Pair<TableDefinition, Map3d>?, mm: Double) {
        if (curve == null) return
        error = null
        val key = keyOf(curve)
        runCatching { session.settings.recordMlhfmHousing(key, mm) }
            .onSuccess { if (unsaved?.key == key) unsaved = null }
            .onFailure { error = "Could not save: ${it.message}" }
    }

    fun setOnCar(mm: Double?) {
        error = session.settings.saveHardware { it.copy(mafHousingMm = mm) }
    }

    private fun keep(key: String, mm: Double) {
        runCatching { session.settings.recordMlhfmHousing(key, mm) }
            .onSuccess { unsaved = null }
            .onFailure { unsaved = Unsaved(key, mm, "MLHFM was written, but its housing was not saved: ${it.message}") }
    }

    private fun keyOf(curve: Pair<TableDefinition, Map3d>) = HousingScaling.curveKey(curve.first, curve.second)
}
