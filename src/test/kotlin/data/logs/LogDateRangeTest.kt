package data.logs

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.DefinitionEntry
import data.project.ProjectStore
import data.project.Revision
import data.repository.AppProjectController
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogDateRangeTest {
    private val utc = ZoneId.of("UTC")
    private val base = Car("car", "owner", "S4", EcuPlatform.ME7, createdAt = "2026-12-01T00:00:00Z")

    private fun log(name: String, started: String?, added: String? = null) =
        StoredLog("car", 1, File(name), LogOrigin.IMPORTED, name, added, name,
            LogFacts(kind = LogKind.ME7LOGGER_CSV, startedAt = started))

    @Test
    fun `the last definition change starts the pool and the latest recorded date ends it`() {
        val first = DefinitionEntry("first", "Stock", CarDefinitions())
        val second = DefinitionEntry("second", "Changed", CarDefinitions())
        fun rev(n: Int, definition: DefinitionEntry, date: String) =
            Revision(n, "Rev $n", binFileName = "$n.bin", sourceFileName = "$n.bin", createdAt = date, definitionId = definition.id)
        val revisions = listOf(
            rev(2, second, "2026-12-06T04:00:00Z"),
            rev(0, first, "2026-12-01T04:00:00Z"),
            rev(1, second, "2026-12-04T04:00:00Z"),
        )
        val car = base.copy(definitionLibrary = listOf(first, second), revisions = revisions)
        val oldest = log("older.csv", "2026-12-02T09:00:00", "2026-12-26T09:00:00Z")
        val latest = log("latest.csv", null, "2026-12-22T09:00:00Z")
        val undated = log("undated.csv", null, "unknown")
        val logs = listOf(latest, undated, oldest)
        val defaults = LocalDate.parse("2026-12-04")..LocalDate.parse("2026-12-22")
        assertEquals(defaults, LogRange.resolve(car, logs, utc))
        assertEquals(LocalDate.parse("2026-12-02")..defaults.endInclusive, LogRange.resolve(base, logs, utc))
        assertFalse(LogRange.inRange(oldest, defaults, utc))
        assertTrue(LogRange.inRange(latest, defaults, utc))
        assertTrue(LogRange.inRange(undated, defaults, utc))

        val override = LogRange.overrideFor(LocalDate.parse("2026-12-02"), defaults.endInclusive, defaults)
        assertEquals(LogDateRange(from = "2026-12-02"), override)
        assertTrue(LogRange.inRange(oldest, LogRange.resolve(car.copy(logRange = override), logs, utc), utc))
        assertNull(LogRange.overrideFor(defaults.start, defaults.endInclusive, defaults))
    }

    @Test
    fun `multiple definition changes start the pool at the latest change rather than an earlier one`() {
        val stock = DefinitionEntry("stock", "Stock", CarDefinitions())
        val interim = DefinitionEntry("interim", "Interim", CarDefinitions())
        val finalDef = DefinitionEntry("final", "Final", CarDefinitions())
        fun rev(n: Int, definition: DefinitionEntry, date: String) =
            Revision(n, "Rev $n", binFileName = "$n.bin", sourceFileName = "$n.bin", createdAt = date, definitionId = definition.id)
        val car = base.copy(
            definitionLibrary = listOf(stock, interim, finalDef),
            revisions = listOf(
                rev(0, stock, "2026-12-01T04:00:00Z"),
                rev(1, interim, "2026-12-04T04:00:00Z"),
                rev(2, finalDef, "2026-12-10T04:00:00Z"),
                rev(3, finalDef, "2026-12-14T04:00:00Z"),
            ),
        )
        val stockLog = log("stock.csv", "2026-12-02T09:00:00")
        val interimLog = log("interim.csv", "2026-12-06T09:00:00")
        val finalLog = log("final.csv", "2026-12-11T09:00:00")
        val newestLog = log("newest.csv", "2026-12-22T09:00:00")
        val logs = listOf(stockLog, interimLog, finalLog, newestLog)

        val range = LogRange.resolve(car, logs, utc)
        assertEquals(LocalDate.parse("2026-12-10")..LocalDate.parse("2026-12-22"), range)
        assertFalse(LogRange.inRange(stockLog, range, utc))
        assertFalse(LogRange.inRange(interimLog, range, utc))
        assertTrue(LogRange.inRange(finalLog, range, utc))
        assertTrue(LogRange.inRange(newestLog, range, utc))
    }

    @Test
    fun `a legacy car opens and its edited dates survive reopening the store`(@TempDir root: File) {
        val store = ProjectStore(root)
        val owner = store.addCustomer("Owner")
        val original = store.createCarWithoutBin(owner.id, "S4", EcuPlatform.ME7, null, CarDefinitions(), null, null)
        val json = File(store.carDir(original.id), "car.json")
        json.writeText("""
            {"id":"${original.id}","customerId":"${owner.id}","name":"S4","family":"ME7",
             "createdAt":"2026-12-01T00:00:00Z","unknownKey":true}
        """.trimIndent())
        val reopened = ProjectStore(root)
        assertNull(reopened.cars.value.single().logRange)
        val range = LogDateRange(from = "2026-12-02", to = "2026-12-22")
        AppProjectController(reopened).use { it.setLogRange(original.id, range) }
        assertEquals(range, ProjectStore(root).cars.value.single().logRange)
        AppProjectController(ProjectStore(root)).use { it.setLogRange(original.id, null) }
        assertNull(ProjectStore(root).cars.value.single().logRange)
    }
}
