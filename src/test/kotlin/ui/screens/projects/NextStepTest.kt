package ui.screens.projects

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class NextStepTest {

    private fun car(workingBin: String?, xdf: String? = null) = Car(
        id = "c", customerId = "u", name = "Test car", family = EcuPlatform.ME7,
        workingBin = workingBin, definitions = CarDefinitions(xdf = xdf), createdAt = "2026-01-01T00:00:00Z",
    )

    @Test
    fun `a working BIN that is not on disk is still Pick the stock BIN, however many definitions are set`() {
        val dir = Files.createTempDirectory("mxt-next-step").toFile()
        try {
            val xdf = File(dir, "a.xdf").also { it.writeText("x") }
            assertEquals("Pick the stock BIN", nextStep(car(File(dir, "gone.bin").absolutePath, xdf.absolutePath)))
            assertEquals("Pick the stock BIN", nextStep(car(null)))
            val bin = File(dir, "a.bin").also { it.writeBytes(ByteArray(8)) }
            assertEquals("Assign maps in Setup", nextStep(car(bin.absolutePath, xdf.absolutePath)))
        } finally {
            dir.deleteRecursively()
        }
    }
}
