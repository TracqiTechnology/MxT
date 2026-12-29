package replay

import ui.screens.logs.ExclusionReason
import data.logs.ImportResult
import data.logs.StoredLog
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.resolveToolLogs

/**
 * Which logs still count after a revision changed one of the maps the MAF page writes, on the public 8D0907551M.
 * KFKHFM starts at 0x10CA1, KFMLDMX at 0x1BA86 and MLMAX at 0x1BEB0 (its public XDF).
 */
class MafFuelComparisonReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val log = File("example/me7/logs/me7/log_typical_20200825_141742.csv")

    private val kfkhfm = 0x10CA1
    private val kfmldmx = 0x1BA86
    private val mlmax = 0x1BEB0

    @Test
    fun `logs from before a write of KFKHFM drive no correction`() = withRevisionChanging(kfkhfm) { car ->
        val before = import(car, 0, log)

        val logs = read(car)

        assertEquals(emptyList(), logs.logs.map { it.id }, "${before.name} was recorded with the old KFKHFM")
        assertEquals(ExclusionReason.CORRECTION_FUEL_DIFFERS, logs.revisionExclusionReasons[0])
    }

    @Test
    fun `logs from before a change of KFMLDMX and MLMAX still count`() = withRevisionChanging(kfmldmx, mlmax) { car ->
        val before = import(car, 0, log)

        val logs = read(car)

        assertEquals(listOf(before.id), logs.logs.map { it.id })
        assertEquals(null, logs.revisionExclusionReasons[0])
    }

    @Test
    fun `the first drive after a change of KFKHFM is left out while the trims settle`() =
        withRevisionChanging(kfkhfm) { car ->
            car.fixture.store.setOnTheCar(car.id, 1)
            car.edit { it }
            val first = import(car, 1, oneSampleOf(car, log))

            val logs = read(car)

            assertEquals(setOf(first.id), car.fixture.logLibrary.analysisSnapshot(car.car).stillAdapting)
            assertEquals(emptyList(), logs.logs.map { it.id })
        }

    @Test
    fun `the first drive after a change of KFMLDMX and MLMAX counts`() =
        withRevisionChanging(kfmldmx, mlmax) { car ->
            car.fixture.store.setOnTheCar(car.id, 1)
            car.edit { it }
            val first = import(car, 1, oneSampleOf(car, log))

            val logs = read(car)

            assertEquals(emptySet(), car.fixture.logLibrary.analysisSnapshot(car.car).stillAdapting)
            assertEquals(listOf(first.id), logs.logs.map { it.id })
        }

    /** The car with R0 the stock BIN and, open, R1 with the byte at each of [addresses] one higher. */
    private fun withRevisionChanging(vararg addresses: Int, check: (LogsCar) -> Unit) {
        LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M").use { car ->
            val fixture = car.fixture
            val tables = fixture.awaitTables()
            fixture.selectMap(CalibrationMapSlot.MLHFM, tables.first { it.first.tableName == "MLHFM" }.first)
            val changed = File(car.root, "changed.bin").apply {
                writeBytes(bin.readBytes().also { bytes -> addresses.forEach { bytes[it]++ } })
            }
            fixture.store.importRevision(car.id, changed, "Changed", null, onTheCar = false)
            fixture.controller.openRevision(1)
            car.edit { it }
            awaitFlow(fixture.calibration.state, "R1's calibration") {
                !it.isReading && it.mapSource == fixture.store.revisionBin(car.id, 1)
            }
            check(car)
        }
    }

    private fun import(car: LogsCar, revision: Int, file: File): StoredLog =
        assertIs<ImportResult.Imported>(car.fixture.logLibrary.import(car.car, revision, listOf(file)).single()).log

    /** The header of [source] and its first sample: the learned trims are there and cannot have settled. */
    private fun oneSampleOf(car: LogsCar, source: File): File {
        val lines = source.readLines(Charsets.ISO_8859_1)
        val header = lines.indexOfFirst { it.startsWith("TimeStamp,") }
        // Names, units and aliases, then the samples.
        return File(car.root, "first-drive.csv").apply {
            writeText(lines.take(header + 4).joinToString("\n", postfix = "\n"), Charsets.ISO_8859_1)
        }
    }

    private fun read(car: LogsCar): ToolLogs {
        val library = car.fixture.logLibrary
        val deadline = System.currentTimeMillis() + 60_000
        while (!library.analysisSnapshot(car.car).ready) {
            check(System.currentTimeMillis() < deadline) { "The revisions and logs were not analysed" }
            Thread.sleep(50)
        }
        return resolveToolLogs(car.car, LogTool.MAF, library)
    }
}
