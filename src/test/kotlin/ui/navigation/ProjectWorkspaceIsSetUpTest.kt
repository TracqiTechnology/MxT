package ui.navigation

import data.parser.csv.WinOlsCsvMapDefinition
import data.parser.kp.KpMapDefinition
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.isSetUp
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit coverage for [ProjectWorkspaceState.isSetUp]: every single definition source,
 * parsed definitions in [CalibrationState], and the draft-BIN `hasBin` override during Finish.
 */
class ProjectWorkspaceIsSetUpTest {

    private fun tempFile(suffix: String) = Files.createTempFile("ws-issetup-", suffix).toFile().apply { deleteOnExit() }

    private fun dummyTable() = TableDefinition(
        tableName = "DUMMY", tableDescription = "", xAxis = null, yAxis = null,
        zAxis = AxisDefinition("z", 0, 0x10, 1, 8, 1, 1, "", "X", "X", emptyList()),
    )

    private fun dummyCsv() = WinOlsCsvMapDefinition(
        id = "DUMMY", rawId = "DUMMY", address = 0x10, name = "DUMMY",
        columns = 1, rows = 1, sizeBits = 8, lsbFirst = true,
        description = "", units = "", xAddress = -1, yAddress = -1,
        xUnits = "", yUnits = "", scale = 1.0, xScale = 1.0, yScale = 1.0,
        valueMin = 0.0, valueMax = 255.0,
    )

    private fun dummyKp() = KpMapDefinition(
        name = "DUMMY", description = "", arAddress = 0x10, columns = 1, rows = 1,
        sizeBits = 8, scale = 1.0, units = "", zAddress = 0x10, xAddress = -1, yAddress = -1,
    )

    @Test
    fun `isSetUp covers every single definition source, parsed definitions and draft-BIN override`() {
        val bin = tempFile(".bin")
        val xdf = tempFile(".xdf")
        val a2l = tempFile(".a2l")
        val kp = tempFile(".kp")
        val csv = tempFile(".csv")
        val missing = File(bin.parentFile, "does-not-exist-${System.nanoTime()}.bin")

        assertFalse(ProjectWorkspaceState(binFile = bin).isSetUp(), "BIN alone")
        assertFalse(ProjectWorkspaceState(xdfFile = xdf).isSetUp(), "XDF without BIN")
        assertFalse(ProjectWorkspaceState(a2lFile = a2l).isSetUp(), "A2L without BIN")
        assertFalse(ProjectWorkspaceState(kpFile = kp).isSetUp(), "KP without BIN")
        assertFalse(ProjectWorkspaceState(csvFile = csv).isSetUp(), "CSV without BIN")

        assertTrue(ProjectWorkspaceState(binFile = bin, xdfFile = xdf).isSetUp(), "BIN + XDF")
        assertTrue(ProjectWorkspaceState(binFile = bin, a2lFile = a2l).isSetUp(), "BIN + A2L")
        assertTrue(ProjectWorkspaceState(binFile = bin, kpFile = kp).isSetUp(), "BIN + KP")
        assertTrue(ProjectWorkspaceState(binFile = bin, csvFile = csv).isSetUp(), "BIN + CSV")

        val binOnly = ProjectWorkspaceState(binFile = bin)
        assertTrue(binOnly.isSetUp(CalibrationState(a2lDefinitions = listOf(dummyTable()))), "parsed A2L")
        assertTrue(binOnly.isSetUp(CalibrationState(kpDefinitions = listOf(dummyKp()))), "parsed KP")
        assertTrue(binOnly.isSetUp(CalibrationState(csvDefinitions = listOf(dummyCsv()))), "parsed CSV")

        val draftGone = ProjectWorkspaceState(binFile = missing, csvFile = csv)
        assertFalse(draftGone.isSetUp(), "missing BIN without override")
        assertTrue(draftGone.isSetUp(hasBin = true), "hasBin = true keeps car set up during Finish")
    }
}
