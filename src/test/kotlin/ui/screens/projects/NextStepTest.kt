package ui.screens.projects

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import ecu.registry.EcuModules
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

    @Test
    fun `a car with only a WinOLS CSV goes on to Setup's maps, and is ready once they are assigned`() {
        val dir = Files.createTempDirectory("mxt-next-step-csv").toFile()
        try {
            val bin = File(dir, "a.bin").also { it.writeBytes(ByteArray(8)) }
            val csv = File(dir, "a.csv").also { it.writeText("x") }
            val csvOnly = car(bin.absolutePath).copy(definitions = CarDefinitions(winOlsCsv = csv.absolutePath))
            assertEquals("Assign maps in Setup", nextStep(csvOnly))
            val every = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog.setupSlots
                .associate { it.slot.storageKey to MapAssignment("Map", "", "") }
            assertEquals("Ready to calibrate", nextStep(csvOnly.copy(setup = CarSetup(maps = every))))
            assertEquals("Add an XDF", nextStep(car(bin.absolutePath)))
        } finally {
            dir.deleteRecursively()
        }
    }
}
