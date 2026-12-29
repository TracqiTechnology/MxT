package replay

import data.logs.FuelChangeBoundary
import data.logs.ImportResult
import data.model.EcuPlatform
import ui.screens.logs.LogTool
import ui.screens.logs.resolveToolLogs
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The log comparison counts a change to the KFKHFM the MAF page writes, however the definition names it. */
class MafFuelBoundaryReplayTest : ReplayTestBase() {

    /** The public XDF has KFKHFM under its plain name; here it carries a suffix, as other definitions may. */
    @Test
    fun `a changed KFKHFM with a suffix leaves the older revision's logs out of MAF`() = withCar("KFKHFM_0") { car ->
        val fixture = car.fixture
        fixture.controller.markRevisionOnTheCar(0)
        val stock = MafPublicCar.bin.readBytes()
        val tune = File(car.root, "one-kfkhfm-cell.bin").apply {
            writeBytes(stock.copyOf().also { it[MafPublicCar.KFKHFM] = (it[MafPublicCar.KFKHFM].toInt() xor 1).toByte() })
        }
        fixture.store.importRevision(car.id, tune, "One KFKHFM cell", null, onTheCar = false, parent = 0)
        fixture.controller.openRevision(1)
        val changed = fixture.store.revisionBin(car.id, 1)
        fixture.awaitCalibrationState { it.mapSource?.canonicalFile == changed.canonicalFile && !it.isReading }
        val open = checkNotNull(fixture.openCar)
        assertIs<ImportResult.Imported>(fixture.logLibrary.import(open, 0, listOf(File(ClosedOpenLoopW8.ME7_LOG))).single())
        val deadline = System.currentTimeMillis() + 60_000
        while (!fixture.logLibrary.analysisSnapshot(open).let { it.ready && !it.definitionsPending }) {
            check(System.currentTimeMillis() < deadline) { "The revisions and logs were not analysed" }
            Thread.sleep(50)
        }

        val selected = resolveToolLogs(open, LogTool.MAF, fixture.logLibrary)

        assertEquals(emptyList(), selected.logs.map { it.name }, "the log ran with another KFKHFM")
        assertEquals(listOf("Rev. 0 · Fueling differs"), selected.leftOutBadges)
    }

    @Test
    fun `KFKHFM under its plain name is compared once`() = withCar("KFKHFM") { car ->
        val compared = FuelChangeBoundary.selectFuelDefinitions(EcuPlatform.ME7, car.fixture.awaitTables(), emptyMap())

        assertEquals(1, compared.count { it.zAxis.address == MafPublicCar.KFKHFM })
    }

    /** The public car, with its definition naming KFKHFM [name]. */
    private fun withCar(name: String, check: (LogsCar) -> Unit) {
        val directory = Files.createTempDirectory("mxt-kfkhfm").toFile()
        try {
            val text = MafPublicCar.xdf.readText(Charsets.ISO_8859_1)
            val title = "<title>KFKHFM</title>"
            assertEquals(true, title in text)
            val xdf = File(directory, "renamed.xdf")
            xdf.writeText(text.replace(title, "<title>$name</title>"), Charsets.ISO_8859_1)
            LogsCar.install(EcuPlatform.ME7, MafPublicCar.bin, xdf, partNumber = "8D0907551M").use(check)
        } finally {
            directory.deleteRecursively()
        }
    }
}
