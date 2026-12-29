package ui.navigation

import domain.port.ProjectWorkspaceState
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #492 / ADR 0003: a BIN and any single definition source (XDF, A2L, KP or WinOLS CSV) is enough
 * to count the car as set up.
 */
class ProjectWorkspaceSetupTest {

    private fun tempFile(suffix: String) = Files.createTempFile("ws-setup-", suffix).toFile().apply { deleteOnExit() }

    @Test
    fun `filesLoaded is true with a BIN and only a WinOLS CSV`() {
        val bin = tempFile(".bin")
        val csv = tempFile(".csv")

        assertFalse(ProjectWorkspaceState(binFile = bin).filesLoaded, "BIN alone is not set up")
        assertFalse(ProjectWorkspaceState(csvFile = csv).filesLoaded, "CSV alone without BIN is not set up")
        assertTrue(ProjectWorkspaceState(binFile = bin, csvFile = csv).filesLoaded, "BIN + CSV only must count as set up")
    }
}
