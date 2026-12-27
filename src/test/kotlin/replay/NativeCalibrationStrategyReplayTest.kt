package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.repository.PinnedBinWriteGateway
import domain.math.map.Map3d
import domain.model.med17.Med17Checksum
import domain.model.med17.Med17ChecksumTest
import domain.port.BinWriteOutcome
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Tag

/** Public strategy cases with no private files. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class NativeCalibrationStrategyReplayTest : ProjectReplayTest() {
    @Test
    fun `replacing a BIN clears manual choices and a family switch cannot carry MED17 strategy to ME7`() {
        val store = firstStart()
        val chooser = FakeFileChooser()
        val dir = tempDir()
        val first = File(dir, "original.bin").apply { writeBytes(ByteArray(4096) { 0x11 }) }
        val second = File(dir, "replacement.bin").apply { writeBytes(ByteArray(4096) { 0x22 }) }
        app(chooser) {
            addCustomer("No definitions")
            click("customer-home-new-car")
            chooser.queueOpen(first)
            click("new-car-choose-bin")
            waitForTag("new-car-no-family")
            typeInto("new-car-name", "Workshop")
            click("new-car-family-MED17")
            click("new-car-profile-none")
            assertTrue(text("strategy-hint").contains("No strategy identified"))
            assertEnabled("new-car-create", false)
            click("strategy-OEM")
            assertEnabled("new-car-create", true)
            chooser.queueOpen(second)
            click("new-car-replace-bin")
            waitForTag("new-car-no-family")
            click("new-car-family-MED17")
            click("new-car-profile-none")
            assertTrue(text("strategy-hint").contains("No strategy identified"))
            assertEnabled("new-car-create", false)
            click("strategy-DS1")
            click("new-car-family-ME7")
            assertFalse(exists("strategy-hint"))
            click("new-car-profile-none")
            click("new-car-create")
            waitForTag("revisions-title")
            val car = projectFixture!!.openCar!!
            assertEquals(EcuPlatform.ME7, car.family)
            assertContentEquals(second.readBytes(), store.revisionBin(car.id, 0).readBytes())
            val record = Json.parseToJsonElement(File(store.carDir(car.id), "car.json").readText()).jsonObject
            assertEquals(JsonNull, record.getValue("setup").jsonObject["calibrationStrategy"])
            openSection("Setup")
            assertFalse(exists("strategy-active"))
        }
    }

    private fun nativeXdf() = """
            <XDFFORMAT version="1.50">
              <XDFHEADER><baseoffset>0</baseoffset></XDFHEADER>
              <XDFTABLE uniqueid="0x0" flags="0x0">
                <title>KFZW</title>
                <XDFAXIS id="x">
                  <EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedmajorstridebits="8"/>
                  <indexcount>2</indexcount><embedinfo type="1"/>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
                <XDFAXIS id="y">
                  <EMBEDDEDDATA mmedaddress="0x110" mmedelementsizebits="8" mmedmajorstridebits="8"/>
                  <indexcount>2</indexcount><embedinfo type="1"/>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
        """.trimIndent()

    @Test
    fun `OEM uses corrected BIN addresses and still excludes corrected switch maps`() {
        firstStart()
        val fixture = projectFixture!!
        val dir = tempDir()
        // The definition points to the [nx, ny] count header. X, Y and Z start two bytes later.
        val bin = File(dir, "inline.bin").apply {
            val bytes = ByteArray(0x1000)
            byteArrayOf(2, 2, 10, 20, 50, 60, 12, 13, 14, 15).copyInto(bytes, 0x100)
            writeBytes(bytes)
        }
        val shifted = nativeXdf().replace("0x110", "0x102").replace("0x120", "0x104")
        val xdf = File(dir, "inline.xdf").apply { writeText(shifted) }
        val switched = File(dir, "bank.xdf").apply {
            writeText(shifted.replace("KFZW", "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"))
        }
        val opened = fixture.openCar(EcuPlatform.MED17, bin, xdf, profileName = Car.NO_PROFILE, openDraft = true)
        val (def, original) = fixture.tables.single()
        assertEquals(0x106, def.zAxis.address)
        val edit = Map3d(original).apply { zAxis[0][0] = 17.0 }
        val chooser = FakeFileChooser()
        app(chooser) {
            openSection("Setup")
            click("strategy-OEM")
            click("strategy-apply")
            assertText("strategy-active", "Active · OEM Bosch (experimental)")
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(def, edit))
            assertEquals(17.toByte(), opened.draft!!.binFile.readBytes()[0x106])
            chooser.queueOpen(switched)
            click(setupOpenTag("xdf"))
            waitUntil(timeoutMillis = WAIT_MS) {
                text("strategy-hint").contains("read-only") && !fixture.calibration.state.value.isReading
            }
            assertTrue(fixture.tables.isEmpty(), "the sole switched table must be excluded even after address correction")
            assertContentEquals(bin.readBytes(), opened.r0Bin!!.readBytes())
        }
    }

    /** One native ignition table. The first Z byte is at offset 0x120. */
    @Test
    fun `unconfirmed native maps require Apply and only a fresh OEM writer can edit the draft`() {
        firstStart()
        val fixture = projectFixture!!
        val dir = tempDir()
        val bin = File(dir, "stock.bin").apply {
            val bytes = ByteArray(0x1000)
            byteArrayOf(10, 20).copyInto(bytes, 0x100)
            byteArrayOf(50, 60).copyInto(bytes, 0x110)
            byteArrayOf(12, 13, 14, 15).copyInto(bytes, 0x120)
            writeBytes(bytes)
        }
        val xdf = File(dir, "native.xdf").apply {
            writeText(nativeXdf())
        }
        val opened = fixture.openCar(EcuPlatform.MED17, bin, xdf, profileName = Car.NO_PROFILE, openDraft = true)
        val draft = opened.draft!!.binFile
        val (def, original) = fixture.tables.single()
        val edit = Map3d(original).apply { zAxis[0][0] = 17.0 }
        PinnedBinWriteGateway(fixture.binWriter, fixture.controller, opened.car.id).use { previous ->
            app(FakeFileChooser()) {
                openSection("Setup")
                assertTrue(text("strategy-active").contains("Unconfirmed"))
                assertTrue(text("strategy-hint").contains("OEM Bosch"))
                assertTrue(CarContext.forCar(fixture.openCar!!).module.writeTargetPolicy.supportsMapSwitching)
                click("strategy-apply")
                assertText("strategy-active", "Active · OEM Bosch (experimental)")
                assertFalse(CarContext.forCar(fixture.openCar!!).module.workflow.capabilities.hasMultiSwitchKfzw)
                assertTrue(previous.writeToDraft(def, edit) is BinWriteOutcome.Error)
                val stale = def.copy(zAxis = def.zAxis.copy(address = 0x220))
                val refusal = fixture.binWriter.writeToDraft(stale, edit)
                assertTrue(refusal is BinWriteOutcome.Error && refusal.message.contains("active definitions"))
                assertContentEquals(bin.readBytes(), draft.readBytes())
                assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(def, edit))
                assertEquals(17.toByte(), draft.readBytes()[0x120])
                assertContentEquals(bin.readBytes(), opened.r0Bin!!.readBytes())
            }
        }
        val second = fixture.openCar(EcuPlatform.MED17, carName = "Another car")
        assertTrue(CarContext.forCar(second.car).module.writeTargetPolicy.supportsMapSwitching)
        fixture.controller.openCar(opened.car.id)
        assertFalse(CarContext.forCar(fixture.openCar!!).module.writeTargetPolicy.supportsMapSwitching)
    }

    @Test
    fun `GDI-only OEM Bosch MED17 full-flash BIN generates MED17 XDF via Tools UI reads and scales KRKATE via UI and updates checksums and CVN on disk`() {
        firstStart()
        val fixture = projectFixture!!
        val dir = tempDir()
        val cvnRegions = listOf(0x020000 to 0x0FFF6F, 0x180000 to 0x1FBF6F)

        // 1. Build a valid 2 MB full-flash MED17 BIN with KRKATE at Dataset #0 offset 0x182500 (raw u16 LE = 315 -> 0.031500 ms/%)
        val rawFull = Med17ChecksumTest.buildSyntheticFullFlashMed17().also { b ->
            b[0x182500] = (315 and 0xFF).toByte()
            b[0x182501] = ((315 ushr 8) and 0xFF).toByte()
        }
        val stockBytes = Med17Checksum.fix(rawFull, preserveCvn = false).bytes
        val stockCvn = Med17ChecksumTest().zipCrc32CvnOracle(stockBytes, cvnRegions)
        val bin = File(dir, "4G0906014C_0009.bin").apply { writeBytes(stockBytes) }

        // 2. Write a TriCore GDI-only Bosch A2L on disk (KRKATE has German description, no DS1 switch maps)
        val a2lFile = File(dir, "4G0906014C_0009.a2l").apply {
            writeText(
                """
                ASAP2_VERSION 1 60
                /begin PROJECT D1711A05C000 ""
                  /begin MODULE DIM ""
                    /begin MOD_PAR "MED17.1.1"
                      CPU_TYPE "TriCore"
                    /end MOD_PAR
                    /begin MOD_COMMON ""
                      BYTE_ORDER MSB_LAST
                      ALIGNMENT_WORD 2
                    /end MOD_COMMON
                    /begin COMPU_METHOD CM_KRKATE "" RAT_FUNC "%6.4" "ms/%" COEFFS 0 10000 0 0 0 1 /end COMPU_METHOD
                    /begin RECORD_LAYOUT KwU16 FNC_VALUES 1 UWORD ROW_DIR /end RECORD_LAYOUT
                    /begin CHARACTERISTIC KRKATE "Umrechnung rel. Kraftstoffmasse rk in Einspritzzeit te" VALUE 0x80182500 KwU16 0 CM_KRKATE 0 1 /end CHARACTERISTIC
                  /end MODULE
                /end PROJECT
                """.trimIndent()
            )
        }
        val xdfOut = File(dir, "4G0906014C_0009.xdf")
        val chooser = FakeFileChooser(saveAnswers = listOf(xdfOut), openAnswers = listOf(xdfOut))

        val opened = fixture.openCar(EcuPlatform.MED17, bin = bin, a2l = a2lFile, profileName = Car.NO_PROFILE, openDraft = true)
        val draftBin = opened.draft!!.binFile

        app(chooser) {
            // 3. Drive Tools -> A2L -> XDF Generator on MED17 and verify platform-aware <deftitle>MED17 — ...
            openSection("Tools")
            onNodeWithText("A2L \u2192 XDF Generator", substring = true).performClick()
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodes(androidx.compose.ui.test.hasText("1 CHARACTERISTICs \u2192 1 calibration maps", substring = true))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Generate & Save XDF", substring = true).performClick()
            waitUntil(timeoutMillis = WAIT_MS) {
                xdfOut.isFile && xdfOut.length() > 0L
            }
            val generatedXdfXml = xdfOut.readText()
            assertTrue(
                generatedXdfXml.contains("<deftitle>MED17 \u2014 4G0906014C_0009</deftitle>"),
                "MED17 A2lToXdfScreen must write MED17 deftitle prefix, got:\n${generatedXdfXml.lineSequence().take(12).joinToString("\n")}",
            )

            // Attach the UI-generated XDF via the draft bar definition picker
            click("draft-context-def")
            waitForTag("draft-def-add")
            click("draft-def-add")
            waitForIdle()

            // Confirm OEM Bosch strategy in Setup
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) { text("strategy-hint").contains("OEM Bosch") }
            click("strategy-apply")
            assertText("strategy-active", "Active · OEM Bosch (experimental)")

            // Full-flash MED17 draft banner displays Checksums OK (TooltipBox merges descendants, so query unmerged tree)
            waitUntil(timeoutMillis = WAIT_MS) {
                onAllNodesWithTag("draft-checksum-status", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("Checksums OK", text("draft-checksum-status"))

            // Open Fueling -> Injectors; GDI-only 4.0T hides Port Injector and Dead Time pills
            openStep(CalibrationStepId.INJECTORS)
            waitForTag("med17-injectors-page")
            assertTrue(exists("med17-injectors-view-direct"))
            assertFalse(exists("med17-injectors-view-port"), "GDI-only OEM MED17 must hide Port Injector pill")
            assertFalse(exists("med17-injectors-view-dead-time"), "GDI-only OEM MED17 must hide Dead Time pill")

            // Pick EA824 4.0T engine preset via the real UI picker and enter upgraded 1800 cc/min GDI injectors
            click("med17-engine-preset")
            onNodeWithText("EA824 4.0T (C7/C7.5 S6/S7)", substring = true).performClick()
            waitForIdle()
            assertEquals("3.993", text("med17-displacement"))
            assertEquals("8", text("med17-cylinders"))

            typeInto("med17-injector-flow", "1800")
            waitUntil(timeoutMillis = WAIT_MS) {
                text("med17-direct-write-band").contains("0.031500")
            }
            // Read stock ("0.031500") AND calculated output KRKATE directly from the screen before clicking Write!
            val bandBeforeWrite = text("med17-direct-write-band")
            val sixDecValues = Regex("""\b0\.\d{6}\b""").findAll(bandBeforeWrite).map { it.value }.toList()
            assertTrue(sixDecValues.size >= 2, "Expected stock and calculated KRKATE values on screen, got: '$bandBeforeWrite'")
            assertEquals("0.031500", sixDecValues[0], "Stock KRKATE read on screen must be 0.031500")
            val displayedTargetStr = sixDecValues[1]
            val displayedTarget = displayedTargetStr.toDouble()
            // Hand-derived expected raw u16 LE count for COEFFS 0 10000 0 0 0 1 (phys = raw / 10000.0):
            // EA824 4.0T (3993 cc / 8 = 499.125 cc/cyl), airMass100Pct = 499.125e-3 * 1.293 = 0.645368625 g,
            // stoichFuel = 0.645368625 / 14.7 = 0.04390262755 g, flowAt100Bar (1800 cc/min @ 3 bar -> *sqrt(100/3) * 0.75 / 60)
            val expectedRawU16 = kotlin.math.round(displayedTarget * 10_000.0).toInt()
            assertTrue(expectedRawU16 in 50..290, "Expected scaled raw u16 below stock 315 for 1800 cc/min injectors, got $expectedRawU16 ($displayedTargetStr)")

            onNodeWithText("Write KRKATE_GDI to Rev. 1").performClick()

            // Wait for write to commit on disk and StoreCalibrationRepository to re-parse the updated BIN onto screen
            val expectedQuantizedStr = String.format(java.util.Locale.ROOT, "%.6f", expectedRawU16 / 10_000.0)
            waitUntil(timeoutMillis = WAIT_MS) {
                !draftBin.readBytes().contentEquals(stockBytes) &&
                    text("med17-direct-write-band").contains(expectedQuantizedStr)
            }

            // Verify literal raw 16-bit LE bytes at offset 0x182500 on disk (zero MxT BinParser self-reference!)
            val writtenBytes = draftBin.readBytes()
            val diskRawU16 = (writtenBytes[0x182500].toInt() and 0xFF) or ((writtenBytes[0x182501].toInt() and 0xFF) shl 8)
            assertEquals(expectedRawU16, diskRawU16, "Raw u16 LE at 0x182500 on disk must match quantized UI target")

            // Verify all 4 MED17 checksum layers + independent java.util.zip.CRC32 Mode 09 CVN preservation
            val report = Med17Checksum.verify(writtenBytes)
            assertTrue(report.allValid)
            assertEquals(stockCvn, Med17ChecksumTest().zipCrc32CvnOracle(writtenBytes, cvnRegions))
        }
    }
}
