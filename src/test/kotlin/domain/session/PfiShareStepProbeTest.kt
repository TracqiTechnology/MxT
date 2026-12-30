package domain.session

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot.KRKTE_GDI
import domain.port.CalibrationMapSlot.KRKTE_PFI
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PFI_SHARE
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.dualinjection.DualInjectionViewModel
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The page, the dot and the agent solve PFI Share with the same injector constants. */
class PfiShareStepProbeTest {

    /**
     * A stock file with two direct constants. The first title that reads KRKATE holds 0.032 ms/%, the map the
     * car's setup names, which is the one Injectors writes, holds 0.040 ms/%.
     */
    @Test
    fun `page, dot and agent take the constants from the maps the setup names`(@TempDir tmp: File) {
        val (xdf, bin) = stockFileWithTwoDirectConstants(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.MED17, bin = bin, xdf = xdf, openDraft = true)
            fixture.awaitCalibrationState { it.binLoaded && it.tables.isNotEmpty() }
            val definitions = fixture.calibration.state.value.tables.map { it.first }
            fixture.selectMap(KRKTE_GDI, definitions.single { it.tableName == "Setup direct KRKATE" })
            fixture.selectMap(KRKTE_PFI, definitions.single { it.tableName == "KRKATEPFI" })
            val draft = checkNotNull(opened.draft).binFile

            val context = CarContext.forCar(checkNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
            try {
                val vm = scope.get<DualInjectionViewModel> { parametersOf(context) }
                val flow = scope.get<CarFlowService>()
                flow.start()
                vm.setPressureAlreadyCompensated(true)

                val split = vm.uiState.value.split
                assertEquals("0.040000", split.diKrkte)
                assertEquals("6.0", split.targetDiOnTimeMs)
                // 200 % load x 0.040 ms/% = 8.0 ms, so 1 - 6.0 / 8.0 = 25 % goes to the port injectors.
                // The other constant gives 6.4 ms and 6.25 %.
                assertEquals(25.0, split.suggestedTableMap!!.zAxis[0][1], 0.05)
                assertEquals(StepStatus.READY, flow.status { it == StepStatus.READY })

                val readBefore = fixture.calibration.state.value.readCommit
                assertEquals(BinWriteOutcome.Success, vm.writePfiShare())
                fixture.awaitCalibrationState { it.readCommit > readBefore && !it.isRereadPending && !it.isReading }
                assertNotEquals(StepStatus.READY, flow.status { it != StepStatus.READY })
            } finally {
                scope.close()
            }

            val written = draft.readBytes()
            MxTAgentEngine(fixture.root).use { engine ->
                assertTrue(engine.callTool("mxt_project", buildJsonObject {
                    put("action", "open_car")
                    put("car_id", checkNotNull(fixture.openCar).id)
                })["ok"]!!.jsonPrimitive.boolean)
                val result = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "dual_injection")
                    put("sub_action", "reverse_pfi_split")
                    put("apply_to_draft", true)
                })
                assertTrue(result["ok"]!!.jsonPrimitive.boolean, "$result")
                assertEquals(0.040, result["krkte_gdi"]!!.jsonPrimitive.double, 1e-6)
            }
            assertContentEquals(written, draft.readBytes(), "the agent writes what the page wrote")
        }
    }

    @Test
    fun `a setup that names a table for a constant leaves the file's constant in use`(@TempDir tmp: File) {
        val (xdf, bin) = stockFileWithTwoDirectConstants(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            fixture.openCar(family = EcuPlatform.MED17, bin = bin, xdf = xdf, openDraft = true)
            fixture.awaitCalibrationState { it.binLoaded && it.tables.isNotEmpty() }
            // 2 x 2 cells, and the first is not zero: 64 / 256 = 0.25.
            val share = fixture.calibration.state.value.tables.single { it.first.tableName == "PFI share normal op HOM warm" }
            assertEquals(0.25, share.second.zAxis[0][0], 1e-9)
            fixture.selectMap(KRKTE_PFI, share.first)

            val context = CarContext.forCar(checkNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
            try {
                val vm = scope.get<DualInjectionViewModel> { parametersOf(context) }
                assertEquals("0.230000", vm.uiState.value.split.portKrkte)
            } finally {
                scope.close()
            }
        }
    }

    private fun CarFlowService.status(wanted: (StepStatus) -> Boolean): StepStatus = runBlocking {
        withTimeout(30_000) { state.first { it.settled && wanted(it.status(PFI_SHARE)) }.status(PFI_SHARE) }
    }

    private fun stockFileWithTwoDirectConstants(dir: File): Pair<File, File> {
        val bytes = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN).apply {
            // Load 100 and 200 % at 0x20, engine speed 4000 and 6000 rpm at 0x30, the share itself at 0x100.
            putShort(0x20, 1000.toShort()); putShort(0x22, 2000.toShort())
            putShort(0x30, 4000.toShort()); putShort(0x32, 6000.toShort())
            putShort(0x60, 320.toShort()); putShort(0x62, 400.toShort()); putShort(0x64, 2300.toShort())
            put(0x100, 64.toByte())
        }
        fun scalar(id: Int, title: String, address: Int) = """
            <XDFTABLE uniqueid="0x$id" flags="0x0">
              <title>$title</title><description>$title</description>
              <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS><XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
              <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><units>ms/%</units><MATH equation="0.0001 * X"><VAR id="X"/></MATH></XDFAXIS>
            </XDFTABLE>
        """.trimIndent()
        val xdf = File(dir, "stock.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER><deftitle>Two direct constants</deftitle><DEFAULTS datasizeinbits="8" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" /></XDFHEADER>
                  ${scalar(1, "Other direct KRKATE", 0x60)}
                  ${scalar(2, "Setup direct KRKATE", 0x62)}
                  ${scalar(3, "KRKATEPFI", 0x64)}
                  <XDFTABLE uniqueid="0x4" flags="0x0">
                    <title>PFI share normal op HOM warm</title><description>InjSys_facPrtnPfiGdiHomNrmWrm_GM</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x20" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>%</units><MATH equation="0.1 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x30" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="1.0 * X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/><units>-</units><MATH equation="0.00390625 * X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent(),
            )
        }
        return xdf to File(dir, "stock.bin").apply { writeBytes(bytes.array()) }
    }
}
