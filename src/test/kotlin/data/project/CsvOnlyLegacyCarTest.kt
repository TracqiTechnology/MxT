package data.project

import data.project.draft.DraftCar
import data.repository.AppProjectController
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Cars saved while a WinOLS CSV did not count as a definition (#538): `car.json` has no `definitionLibrary`, its
 * revisions no `definitionId`, and `draft/draft.json` may name none.
 */
class CsvOnlyLegacyCarTest {
    private val winOlsCsv = File("example/me7/kp/8D0907551M-20190711.csv").absoluteFile
    private val kp = File("example/me7/kp/8D0907551M-20190711.kp").absoluteFile

    /** `car.json` and `draft/draft.json` written by hand as they were, with [recorded] as the draft's definition. */
    private fun carFromBefore(root: File, definitions: String, recorded: String? = null): File {
        val folder = File(root, "cars/old").apply { mkdirs() }
        fun revision(n: Int, parent: Int?) =
            """{"number":$n,"name":"r$n","parent":$parent,"binFileName":"R$n.bin","sourceFileName":"r$n.bin","createdAt":"2026-12-01T00:00:00Z"}"""
        val draft = File(folder, "draft/R2.bin").apply { parentFile.mkdirs(); writeBytes(ByteArray(64) { 1 }) }
        for (n in 0..1) File(folder, "revisions/R$n.bin").apply { parentFile.mkdirs(); writeBytes(ByteArray(64) { n.toByte() }) }
        File(folder, "car.json").writeText(
            """
            {"id":"old","customerId":"c","name":"S4","family":"ME7","createdAt":"2026-12-01T00:00:00Z",
             "definitions":{$definitions},"activeRevision":1,"workingBin":"${draft.invariantSeparatorsPath}",
             "revisions":[${revision(0, null)},${revision(1, 0)}]}
            """.trimIndent()
        )
        val named = recorded?.let { ""","definitionId":"$it"""" }.orEmpty()
        File(folder, "draft/draft.json").writeText("""{"number":2,"parent":1,"createdAt":"2026-12-01T00:00:00Z"$named}""")
        return folder
    }

    private fun parse(file: File) = Json.parseToJsonElement(file.readText()).jsonObject

    private fun JsonElement.text(key: String): String? = (this as JsonObject)[key]?.jsonPrimitive?.content

    private fun library(car: JsonObject) = car["definitionLibrary"]?.jsonArray.orEmpty()

    private fun revisionIds(car: JsonObject) = car.getValue("revisions").jsonArray.map { it.text("definitionId") }

    private fun open(root: File, block: (AppProjectController) -> Unit) {
        val controller = AppProjectController(ProjectStore(root))
        try {
            controller.openCar("old")
            block(controller)
        } finally {
            controller.close()
        }
    }

    private fun opensUnchangedAndFinishingRecords(
        root: File,
        definitions: String,
        file: File,
        recorded: String? = null,
        source: (CarDefinitions) -> String?,
    ) {
        val folder = carFromBefore(root, definitions, recorded)
        val sidecar = File(folder, "draft/draft.json")
        val written = sidecar.readText()
        open(root) { controller ->
            val opened = assertNotNull(controller.openCar.value)
            for (number in 0..1) {
                val entry = assertNotNull(opened.definitionFor(number), "Rev. $number has no definition")
                assertEquals(Car.LEGACY_DEFINITION_ID, entry.id)
                assertEquals(file.path, source(entry.definitions))
            }
            val onDisk = parse(File(folder, "car.json"))
            assertEquals(0, library(onDisk).size, "Opening wrote a library entry")
            assertEquals(listOf(null, null), revisionIds(onDisk))
            assertEquals(written, sidecar.readText())

            controller.draftService.finish(DraftCar("old", folder), "Finished")

            val after = parse(File(folder, "car.json"))
            val entry = assertNotNull(library(after).singleOrNull(), "Finishing recorded no definition").jsonObject
            assertEquals(Car.LEGACY_DEFINITION_ID, entry.text("id"))
            assertEquals(file.path, source(ProjectStore(root).cars.value.single().definitionLibrary.single().definitions))
            assertEquals(List(3) { Car.LEGACY_DEFINITION_ID }, revisionIds(after))
        }
    }

    @Test
    fun `a car from before with only a CSV opens unchanged, and finishing its draft records the CSV`(@TempDir root: File) =
        opensUnchangedAndFinishingRecords(root, """"winOlsCsv":"${winOlsCsv.invariantSeparatorsPath}"""", winOlsCsv) {
            it.winOlsCsv?.let { path -> File(path).path }
        }

    @Test
    fun `a draft from before that names the legacy entry records the CSV`(@TempDir root: File) =
        opensUnchangedAndFinishingRecords(
            root, """"winOlsCsv":"${winOlsCsv.invariantSeparatorsPath}"""", winOlsCsv, recorded = Car.LEGACY_DEFINITION_ID,
        ) { it.winOlsCsv?.let { path -> File(path).path } }

    @Test
    fun `a car from before with only a KP records it the same way`(@TempDir root: File) =
        opensUnchangedAndFinishingRecords(root, """"kp":"${kp.invariantSeparatorsPath}"""", kp) {
            it.kp?.let { path -> File(path).path }
        }
}
