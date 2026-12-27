package ui.screens.ldrpid

import data.parser.xdf.TableDefinition
import data.project.draft.FirstDraftWrite
import domain.math.map.Map3d
import domain.port.CalibrationState
import java.io.File

/**
 * The BIN and definitions a boost load was started for. A load that lands after they changed belongs to a car that is
 * no longer on the page (#316). Two BINs can hold the same maps, so the maps alone do not tell.
 */
internal data class BoostCalibrationIdentity(
    val bin: File?,
    val xdf: File?,
    val a2l: File?,
    val a2lDefinitions: File?,
    val definitions: List<TableDefinition>,
    /** The maps the load reads, in the caller's order. */
    val maps: List<Pair<TableDefinition, Map3d>?>
) {
    fun sameSources(other: BoostCalibrationIdentity) =
        bin == other.bin && xdf == other.xdf && a2l == other.a2l && a2lDefinitions == other.a2lDefinitions &&
            definitions == other.definitions

    /** Only editor state follows this move. A load still belongs to the exact BIN it read. */
    fun sameEditorSources(other: BoostCalibrationIdentity, firstDraftWrite: FirstDraftWrite?): Boolean =
        if (firstDraftWrite?.moves(bin, other.bin) == true) sameSources(other.copy(bin = bin)) else sameSources(other)

    companion object {
        fun of(state: CalibrationState, maps: List<Pair<TableDefinition, Map3d>?>) = BoostCalibrationIdentity(
            state.binFile, state.xdfSource, state.a2lFile, state.a2lDefinitionsSourceFile, state.tableDefinitions, maps
        )
    }
}
