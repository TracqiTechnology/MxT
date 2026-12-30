package agent

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AgentSymbolLookupTest {

    private fun table(name: String, description: String) = TableDefinition(
        tableName = name, tableDescription = description, xAxis = null, yAxis = null,
        zAxis = AxisDefinition("z", 0, 0, 0, 8, 0, 0, "", "X", "X", emptyList()),
    ) to Map3d(arrayOf(2000.0, 4000.0), arrayOf(40.0, 90.0), Array(2) { Array(2) { 1.0 } })

    @Test
    fun `a symbol is not answered by another symbol's table that only mentions it`(@TempDir dir: File) {
        MxTAgentEngine(dir).use { engine ->
            engine.mapList = listOf(
                table("FZWWLRLN", "Weighting of the warm-up ignition offset KFZWWLNM by engine speed and load"),
            )

            assertNull(engine.findMap("KFZWWLNM"), "the weight is not the offset")
            assertEquals("FZWWLRLN", engine.findMap("FZWWLRLN")?.first?.tableName)
            assertEquals("FZWWLRLN", engine.findMap("warm-up ignition offset")?.first?.tableName, "words still find it")
        }
    }
}
