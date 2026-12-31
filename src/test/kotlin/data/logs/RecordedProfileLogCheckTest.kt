package data.logs

import data.model.EcuPlatform
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import domain.port.CarLogLibraryRepository
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.RecordedProfileLogCar
import di.TestDispatcherProvider
import ui.screens.logs.LogTool
import ui.screens.logs.resolveToolLogs
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordedProfileLogCheckTest {
    @Test
    fun `ME7 log picker and revision analysis use the unsaved recorded profile`(@TempDir dir: File) {
        checkProfileLogs(RecordedProfileLogCar(dir, EcuPlatform.ME7))
    }

    @Test
    fun `MED17 log picker and revision analysis use the unsaved recorded profile`(@TempDir dir: File) {
        checkProfileLogs(RecordedProfileLogCar(dir, EcuPlatform.MED17))
    }

    @Test
    fun `tool log checks read a user profile through a library decorator`(@TempDir dir: File) {
        val fixture = RecordedProfileLogCar(dir, EcuPlatform.ME7)
        val dispatcher = StandardTestDispatcher()
        AppProjectController(fixture.store).use { projects ->
            StoreCarLogLibraryRepository(projects, TestDispatcherProvider(dispatcher)).use { logs ->
                projects.openCar(fixture.car.id)
                val car = projects.openCar.value!!
                assertNull(car.setup.settings)
                val picked = assertIs<ImportResult.Imported>(logs.import(car, 0, listOf(fixture.customLog)).single()).log
                val unpicked = assertIs<ImportResult.Imported>(logs.import(car, 0, listOf(fixture.defaultLog)).single()).log
                val library = object : CarLogLibraryRepository by logs {}
                val before = fixture.carJson.readBytes()
                val listing = resolveToolLogs(car, LogTool.LDRPID, library)
                assertEquals(emptyList(), listing.missingChannelsByLogId[picked.id].orEmpty())
                assertEquals(listOf("custom_rpm"), listing.missingChannelsByLogId[unpicked.id])
                assertContentEquals(before, fixture.carJson.readBytes())
            }
        }
    }

    private fun checkProfileLogs(fixture: RecordedProfileLogCar) {
        val scheduler = TestCoroutineScheduler()
        val observedHeaders = mutableMapOf<String, String>()
        val analyzer = RevisionLogAnalyzer(fileAnalyzer = { file, kind, config, halfScale ->
            val headers = if (fixture.family == EcuPlatform.ME7) config.me7 else config.med17
            observedHeaders[file.name] = headers.entries.single { it.key.name == "RPM_COLUMN_HEADER" }.value
            BoostAgreement.extractLogBoost(file, kind, config, halfScale)
        })
        AppProjectController(fixture.store).use { projects ->
            StoreCarLogLibraryRepository(projects, TestDispatcherProvider(StandardTestDispatcher(scheduler)), analyzer = analyzer).use { logs ->
                projects.openCar(fixture.car.id)
                val car = projects.openCar.value!!
                assertNull(car.setup.settings)
                val imported = listOf(fixture.customLog, fixture.defaultLog).map { source ->
                    assertIs<ImportResult.Imported>(logs.import(car, 0, listOf(source)).single()).log
                }
                val (picked, unpicked) = imported
                val before = fixture.carJson.readBytes()
                val listing = resolveToolLogs(car, LogTool.LDRPID, logs)
                assertTrue(listing.missingChannelsByLogId[picked.id].orEmpty().isEmpty(), "Profile log should have all channels: ${listing.missingChannelsByLogId[picked.id]}")
                assertEquals(listOf("custom_rpm"), listing.missingChannelsByLogId[unpicked.id])
                scheduler.advanceUntilIdle()
                assertEquals("custom_rpm", observedHeaders[picked.file.name])
                assertEquals("custom_rpm", observedHeaders[unpicked.file.name])
                assertContentEquals(before, fixture.carJson.readBytes())
            }
        }
    }
}
