package data.project.draft

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import support.TestCarFixture
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The draft's changes name one entry per settings page, from the bytes that differ from the parent. */
class SettingsDraftEntriesTest {

    private fun TestCarFixture.changes() =
        drafts.changedMaps(
            DraftCar(openCar!!.id, store.carDir(openCar!!.id)),
            calibration.state.value.allTableDefinitions,
        ).orEmpty()

    private fun TestCarFixture.write(name: String, value: Double) {
        val definition = defs.first { it.tableName.substringBefore(" (") == name }
        val current = tables.first { it.first == definition }.second
        val cells = Array(current.zAxis.size) { row -> Array(current.zAxis[row].size) { current.zAxis[row][it] } }
        cells[0][0] = value
        assertEquals(
            BinWriteOutcome.Success,
            binWriter.writeToDraft(definition, Map3d(current.xAxis, current.yAxis, cells)),
        )
    }

    private fun car(fixture: TestCarFixture, useKp: Boolean = false) = fixture.openCar(
        family = EcuPlatform.ME7,
        bin = File("binaries/me7/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin")),
        kp = if (useKp) File("example/me7/kp/8D0907551M-20190711.kp").copyTo(File(fixture.root, "defs.kp")) else null,
        winOlsCsv = if (useKp) null else File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(fixture.root, "defs.csv")),
        openDraft = true,
    )

    @Test
    fun `each page's constants are one entry and a reverted one leaves it`() {
        TestCarFixture().use { fixture ->
            car(fixture, useKp = true)
            fixture.write("NMAX", 6960.0)
            fixture.write("NLLM", 1200.0)
            fixture.write("KRKTE", 0.0666)
            assertEquals(listOf("KRKTE", "Rev limit: NMAX", "Idle speed: NLLM"), fixture.changes())
            fixture.write("NMAXF", 7300.0)
            fixture.write("NMAX", 6800.0)
            assertEquals(listOf("KRKTE", "Rev limit: NMAXF", "Idle speed: NLLM"), fixture.changes())
        }
    }

    @Test
    fun `the second word of the export's NMAXOG is its own constant, not a rev limit change`() {
        TestCarFixture().use { fixture ->
            val draft = requireNotNull(car(fixture).draft)
            val bytes = draft.binFile.readBytes()
            bytes[0x16314] = 0x00
            draft.binFile.writeBytes(bytes)
            assertEquals(listOf("NMXDKPU"), fixture.changes())
        }
    }
}
