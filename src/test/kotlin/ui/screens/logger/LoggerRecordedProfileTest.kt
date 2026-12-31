package ui.screens.logger

import data.model.EcuPlatform
import di.MxTKoin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import data.project.CarContext
import support.RecordedProfileLogCar
import support.TestCarFixture
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoggerRecordedProfileTest {
    @Test
    fun `the recorded profile updates automatic Logger picks while saved and manual picks take precedence`(@TempDir dir: File) {
        val fixture = RecordedProfileLogCar(dir, EcuPlatform.ME7)
        val ecu = File(dir, "logging.ecu").apply {
            val lines = File("example/me7/ME7_06A906032TE.ecu").readLines()
            val rpm = lines.single { it.startsWith("nmot ") }
            val header = lines.takeWhile { it != "[Measurements]" }
            writeText((header + "[Measurements]" + rpm + listOf("custom_rpm", "next_rpm", "saved_rpm").map {
                rpm.replaceFirst("nmot", it)
            }).joinToString("\n", postfix = "\n"))
        }
        TestCarFixture.unconfined(root = fixture.root, deleteRootOnClose = false).use { app ->
            app.controller.openCar(fixture.car.id)
            val car = app.openCar!!
            assertNull(car.setup.settings)
            val context = CarContext.forCar(car)
            val scope = MxTKoin.openCarScope(app.koin, context, "profile-logger").first
            try {
                scope.get<LoggerViewModel> { parametersOf(context) }.use { logger ->
                    logger.setEcuFile(ecu.absolutePath)
                    assertTrue("custom_rpm" in logger.uiState.value.selectedVariableNames)

                    fun profileWithRpm(name: String) =
                        fixture.profile.copy(logHeaders = mapOf("RPM_COLUMN_HEADER" to name))
                    app.controller.addUserProfile(profileWithRpm("next_rpm"))
                    assertTrue("next_rpm" in logger.uiState.value.selectedVariableNames)

                    fixture.store.reload()
                    app.store.updateCar(car.id) {
                        it.copy(setup = it.setup.copy(settings = profileWithRpm("saved_rpm")))
                    }
                    assertTrue("saved_rpm" in logger.uiState.value.selectedVariableNames)
                    app.controller.addUserProfile(profileWithRpm("custom_rpm"))
                    assertTrue("saved_rpm" in logger.uiState.value.selectedVariableNames)

                    logger.setSelectedVariableNames(setOf("nmot"))
                    app.store.updateCar(car.id) { it.copy(setup = it.setup.copy(settings = null)) }
                    app.controller.addUserProfile(profileWithRpm("next_rpm"))
                    assertEquals(setOf("nmot"), logger.uiState.value.selectedVariableNames)
                }
            } finally {
                scope.close()
            }
        }
    }
}
