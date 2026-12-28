package domain.model.drivetrain

import data.model.EcuPlatform
import data.project.CarDefinitions
import domain.model.me7settings.CutBy
import domain.model.me7settings.Me7Settings
import domain.model.me7settings.Me7SettingsFixture
import domain.model.me7settings.RevLimit
import domain.model.me7settings.RevLimitEdits
import domain.port.BinWriteOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies [Me7Settings] passes the open car's [domain.port.CalibrationState.axisFamilies] when planning
 * follower resamples for a moved shared axis (`KFTSRL` RPM axis at `0x1A461`).
 */
class DrivetrainAxisFamiliesTest {
    @TempDir
    lateinit var tmp: File

    private val siblingZAddress = 0x1F800
    private val siblingXAddress = 0x1F820

    private fun secondXdf(): File = File(tmp, "second-me7.xdf").apply {
        writeText(
            """
            <XDFFORMAT version="1.60">
              <XDFTABLE uniqueid="0x1" flags="0x0">
                <title>KFTSRL</title>
                <description>Map: closing time (from load, RPM)</description>
                <XDFAXIS id="x" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x1A46A" mmedelementsizebits="8" mmedmajorstridebits="8" />
                  <indexcount>10</indexcount><units>%</units>
                  <MATH equation="0.750000 * X"><VAR id="X" /></MATH>
                </XDFAXIS>
                <XDFAXIS id="y" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x1A461" mmedelementsizebits="8" mmedmajorstridebits="8" />
                  <indexcount>9</indexcount><units>Upm</units>
                  <MATH equation="40.000000 * X"><VAR id="X" /></MATH>
                </XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x1A474" mmedelementsizebits="8" mmedrowcount="9" mmedcolcount="10" />
                  <units>ms</units>
                  <MATH equation="0.100000 * X"><VAR id="X" /></MATH>
                </XDFAXIS>
              </XDFTABLE>
              <XDFTABLE uniqueid="0x2" flags="0x0">
                <title>KFSIBLING</title>
                <description>Sibling table on KFTSRL RPM axis visible only in a second definition</description>
                <XDFAXIS id="x" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x1F820" mmedelementsizebits="8" mmedmajorstridebits="8" />
                  <indexcount>2</indexcount><units>%</units>
                  <MATH equation="X"><VAR id="X" /></MATH>
                </XDFAXIS>
                <XDFAXIS id="y" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x1A461" mmedelementsizebits="8" mmedmajorstridebits="8" />
                  <indexcount>9</indexcount><units>Upm</units>
                  <MATH equation="40.000000 * X"><VAR id="X" /></MATH>
                </XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x1F800" mmedelementsizebits="8" mmedrowcount="9" mmedcolcount="2" />
                  <units>raw</units>
                  <MATH equation="X"><VAR id="X" /></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
            """.trimIndent(),
        )
    }

    @Test
    fun `moving KFTSRL dwell axis resamples a sibling visible only through the car's second definition`() {
        val bin = File(tmp, "551M-sibling.bin").apply {
            val bytes = Me7SettingsFixture.STOCK.readBytes()
            // x-axis for KFSIBLING: [10, 20]
            bytes[siblingXAddress] = 10.toByte()
            bytes[siblingXAddress + 1] = 20.toByte()
            // 9 rows x 2 cols over stock KFTSRL RPM axis [440, 800, 1000, 2000, 2520, 3000, 4000, 5000, 6000].
            // Row 7 (5000 rpm) = 100, row 8 (6000 rpm) = 200.
            val rowValues = listOf(10, 20, 30, 40, 50, 60, 70, 100, 200)
            rowValues.forEachIndexed { r, v ->
                bytes[siblingZAddress + r * 2] = v.toByte()
                bytes[siblingZAddress + r * 2 + 1] = v.toByte()
            }
            writeBytes(bytes)
        }
        val primaryXdf = File("binaries/me7/8D0907551M-0002.xdf")
        val secondaryXdf = secondXdf()

        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.ME7,
                bin = bin,
                xdf = primaryXdf,
                openDraft = true,
            )
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = secondaryXdf.absolutePath))

            val state = fixture.awaitCalibrationState { s ->
                val kftsrl = s.tableDefinitions.firstOrNull { it.tableName == "KFTSRL" }
                kftsrl != null && s.axisFamilies.on(kftsrl.yAxis!!).maps.any { it.definition.tableName == "KFSIBLING" }
            }

            // Cut at 5600 rpm moves KFTSRL's last two RPM breakpoints from [5000, 6000] to [5560, 5600].
            val snapshot = Me7Settings.read(state, Me7SettingsFixture.REV_LIMIT)
            val plan = RevLimit.plan(snapshot, RevLimitEdits(cutBy = CutBy.IGNITION, rev = 5600.0), null, fixture.binWriter)
            assertNull(plan.refusal, "unexpected refusal: ${plan.refusal}")

            val draftBin = requireNotNull(opened.draft).binFile
            val batch = snapshot.prepare(plan.values, draftBin, fixture.binWriter).getOrThrow()
            assertTrue(
                batch.any { it.first.tableName == "KFSIBLING" },
                "expected KFSIBLING from the car's axisFamilies in batch, got ${batch.map { it.first.tableName }}",
            )

            assertIs<BinWriteOutcome.Success>(fixture.binWriter.writeBatchToDraft(batch))

            // Independent byte readback from the written draft BIN:
            // - KFTSRL y-axis rows 7..8 at 0x1A468..0x1A469 -> 5560/40 = 139 (0x8B), 5600/40 = 140 (0x8C)
            // - KFSIBLING rows 0..6 unchanged [10..70]
            // - KFSIBLING row 7 at 5560 rpm: 100 + (560/1000) * (200 - 100) = 156
            // - KFSIBLING row 8 at 5600 rpm: 100 + (600/1000) * (200 - 100) = 160
            val after = draftBin.readBytes()
            assertEquals(139, after[0x1A468].toInt() and 0xFF)
            assertEquals(140, after[0x1A469].toInt() and 0xFF)
            val expectedRows = listOf(10, 20, 30, 40, 50, 60, 70, 156, 160)
            val actualRows = List(9) { r ->
                (after[siblingZAddress + r * 2].toInt() and 0xFF) to
                    (after[siblingZAddress + r * 2 + 1].toInt() and 0xFF)
            }
            assertEquals(expectedRows.map { it to it }, actualRows)
        }
    }
}
