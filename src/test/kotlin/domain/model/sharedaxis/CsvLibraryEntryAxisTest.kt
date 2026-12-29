package domain.model.sharedaxis

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.DefinitionEntry
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** A library entry that is only a WinOLS CSV is read for shared axes like any other (#538). */
class CsvLibraryEntryAxisTest {

    @Test
    fun `a CSV in the library beside the definition in use is read`() {
        val inUse = CarDefinitions(xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").absolutePath)
        val csv = CarDefinitions(winOlsCsv = File("example/me7/kp/8D0907551M-20190711.csv").absolutePath)
        val car = Car(
            id = "c", customerId = "u", name = "S4", family = EcuPlatform.ME7, createdAt = "2026-01-01T00:00:00Z",
            definitions = inUse,
            definitionLibrary = listOf(DefinitionEntry("xdf", "XDF", inUse), DefinitionEntry("csv", "CSV", csv)),
        )
        val bin = File("example/me7/bin/8D0907551M-0002.bin").readBytes()

        val others = CarAxisFamilies().read(car, bin).others

        assertEquals(listOf("csv"), others.map { it.id })
        // The CSV's row "KFZW" has Address 0x11c72.
        val kfzw = others.single().tables.single { it.first.tableName == "KFZW" }
        assertEquals(0x11c72, kfzw.first.zAxis.address)
    }
}
