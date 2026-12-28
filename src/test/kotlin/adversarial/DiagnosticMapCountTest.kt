package adversarial

import data.diagnostics.DiagnosticCollector
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import kotlin.test.Test
import kotlin.test.assertEquals

class DiagnosticMapCountTest {
    @Test
    fun `XDF maps count once and distinct library switch tables still count`() {
        val xdfSwitch = table("KFMIOP Gasoline 1")
        val librarySwitch = xdfSwitch.copy(zAxis = xdfSwitch.zAxis.copy(address = 0x200))
        assertEquals(
            2, DiagnosticCollector.countMaps(listOf(xdfSwitch), listOf(xdfSwitch, librarySwitch)),
            "A library switch with separate values storage adds a map",
        )
        assertEquals(
            1, DiagnosticCollector.countMaps(listOf(xdfSwitch), listOf(xdfSwitch)),
            "The same switch definition is counted once",
        )

        val xdfMap = table("NLLM")
        val correctedMap = xdfMap.copy(tableName = "nllm", zAxis = xdfMap.zAxis.copy(address = 0x200))
        assertEquals(
            1, DiagnosticCollector.countMaps(listOf(xdfMap), listOf(correctedMap)),
            "The corrected address and title casing do not add a map",
        )
    }

    private fun table(name: String) = TableDefinition(
        tableName = name,
        tableDescription = "",
        xAxis = null,
        yAxis = null,
        zAxis = AxisDefinition(
            id = "z", type = 0, address = 0x100, indexCount = 1,
            sizeBits = 8, rowCount = 1, columnCount = 1,
            unit = "", equation = "X", varId = "X", axisValues = emptyList(), lsbFirst = true,
        ),
    )
}
