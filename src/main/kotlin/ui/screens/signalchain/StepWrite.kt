package ui.screens.signalchain

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.BinWriteOutcome

/**
 * What one step's page would write now, prepared by the page's own view model, for Signal Chain to write with other
 * steps in one batch. Preparing it changes nothing and asks nothing.
 */
sealed interface StepWrite {

    /** The page has nothing to write; [reason] is what it says about that, where it says anything. */
    data class Nothing(val reason: String? = null) : StepWrite

    /** The page refuses its write. */
    data class Refused(val reason: String) : StepWrite

    class Ready(
        /** The maps the page names, in its order. */
        val names: List<String>,
        /** What the file will take, as the writer takes it. */
        val batch: List<Pair<TableDefinition, Map3d>>,
        /** What the page's own question warns of. */
        val warnings: List<String> = emptyList(),
        /** The page's own account of a write that went in, or was refused. */
        val written: (BinWriteOutcome) -> Unit = {},
    ) : StepWrite
}

/** The line naming the other maps on an axis this write moves, or null where it moves none. */
fun sharedAxisWarning(entries: List<String>): String? =
    entries.takeIf { it.isNotEmpty() }?.let { "Also on a rewritten axis: ${it.joinToString(", ")}" }
