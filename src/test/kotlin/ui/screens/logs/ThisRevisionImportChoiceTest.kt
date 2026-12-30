package ui.screens.logs

import data.logs.ImportResult
import domain.port.CarLogLibraryRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ThisRevisionImportChoiceTest {

    @Test
    fun `same-revision import on THIS_REVISION pages appends to the open revision custom pick`(@TempDir dir: File) {
        for (tool in listOf(LogTool.SIMULATOR, LogTool.WDKUGDN)) {
            TestCarFixture.unconfined(File(dir, "same-${tool.key}")).use { fixture ->
                val bin = File("example/me7/bin/8D0907551M-0002.bin")
                val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
                val id = fixture.openCar(bin = bin, xdf = xdf).car.id
                fixture.store.setOnTheCar(id, 0)
                fun car() = fixture.store.cars.value.single { it.id == id }
                val lib = fixture.logLibrary
                val files = listOf("20180722_131032", "20190714_085416", "20200829_210803")
                    .map { File("example/me7/logs/me7/log_typical_$it.csv") }
                val (kept, excluded) = lib.import(car(), 0, files.take(2)).map { assertIs<ImportResult.Imported>(it).log }
                lib.setChoice(id, tool.choiceKey, CarLogLibraryRepository.ToolLogChoice(0, setOf(kept.id), openRevision = 0))

                val before = resolveToolLogs(car(), tool, lib)
                assertEquals(0, before.importRevision, "${tool.key}: Rev. 0 is on the car with no newer waiting revision")
                assertEquals(0, before.choiceRevision)

                val added = assertIs<ImportResult.Imported>(importInto(before, 0, listOf(files[2]), lib).single()).log

                val after = resolveToolLogs(car(), tool, lib)
                assertEquals(listOf(kept.id, added.id), after.logs.map { it.id }, "${tool.key} should append same-revision import while keeping ${excluded.id} unticked")
                assertEquals(setOf(added.id), lib.getChoice(id, tool.choiceKey)?.autoImportedIds)
            }
        }
    }

    @Test
    fun `newer-revision import on THIS_REVISION pages promotes target while leaving older open revision pick untouched`(@TempDir dir: File) {
        for (tool in listOf(LogTool.SIMULATOR, LogTool.WDKUGDN)) {
            TestCarFixture.unconfined(File(dir, "cross-${tool.key}")).use { fixture ->
                val bin = File("example/me7/bin/8D0907551M-0002.bin")
                val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
                val id = fixture.openCar(bin = bin, xdf = xdf).car.id
                fixture.store.setOnTheCar(id, 0)
                fixture.store.importRevision(id, bin, "Stage 1", null, onTheCar = false, parent = 0)
                fixture.store.setActiveRevision(id, 0)
                fun car() = fixture.store.cars.value.single { it.id == id }
                val lib = fixture.logLibrary
                val files = listOf("20180722_131032", "20190714_085416", "20200829_210803")
                    .map { File("example/me7/logs/me7/log_typical_$it.csv") }
                val (kept, _) = lib.import(car(), 0, files.take(2)).map { assertIs<ImportResult.Imported>(it).log }
                lib.setChoice(id, tool.choiceKey, CarLogLibraryRepository.ToolLogChoice(0, setOf(kept.id), openRevision = 0))

                val before = resolveToolLogs(car(), tool, lib)
                assertEquals(1, before.importRevision)
                assertEquals(0, before.choiceRevision)

                assertIs<ImportResult.Imported>(importInto(before, 1, listOf(files[2]), lib).single())

                assertEquals(1, car().revisions.single { it.onTheCar }.number)
                assertEquals(listOf(kept.id), resolveToolLogs(car(), tool, lib).logs.map { it.id }, "${tool.key} should keep Rev. 0 pick unchanged")
            }
        }
    }
}
