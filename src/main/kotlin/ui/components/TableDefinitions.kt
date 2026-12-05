package ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import data.parser.a2l.A2lCalibrationParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser

/**
 * The table definitions a screen offers and searches: the same list the BIN is read with, XDF first, then
 * whatever a CSV export, a KP or an A2L adds. A screen that read the XDF alone would offer nothing for a KP or
 * A2L on its own, and would miss shared-axis maps that the writer then demands.
 */
@Composable
fun rememberTableDefinitions(): List<TableDefinition> {
    val xdfDefinitions by XdfParser.tableDefinitions.collectAsState()
    val csvDefinitions by WinOlsCsvParser.definitions.collectAsState()
    val kpDefinitions by KpHintParser.definitions.collectAsState()
    val a2lDefinitions by A2lCalibrationParser.tableDefinitions.collectAsState()
    return remember(xdfDefinitions, csvDefinitions, kpDefinitions, a2lDefinitions) {
        BinParser.mergeDefinitions(xdfDefinitions, csvDefinitions, kpDefinitions, a2lDefinitions)
    }
}
