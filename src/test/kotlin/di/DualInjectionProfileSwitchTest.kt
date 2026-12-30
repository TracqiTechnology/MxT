package di

import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.PFI_SHARE
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.dualinjection.DualInjectionViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * #624: picking bundled MED17 profiles updates an open Injectors page and the PFI Share probe
 * through real [data.repository.AppProjectController] and [data.repository.StoreCarSettingsRepository].
 */
class DualInjectionProfileSwitchTest {

    private fun writeNeutralMed17Fixture(dir: File): Pair<File, File> {
        val xdf = File(dir, "med17_neutral.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFTABLE uniqueid="0x1">
                    <title>KRKATE</title>
                    <description>KRKATE</description>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x04" mmedelementsizebits="16" mmedtypeflags="0x02" mmedrowcount="1" mmedcolcount="1"/>
                      <units>ms/%</units>
                      <MATH equation="0.0001 * X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2">
                    <title>KRKATEPFI</title>
                    <description>KRKATEPFI</description>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x02" mmedelementsizebits="16" mmedtypeflags="0x02" mmedrowcount="1" mmedcolcount="1"/>
                      <units>ms/%</units>
                      <MATH equation="0.0001 * X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3">
                    <title>PFI share normal op HOM warm</title>
                    <description>PFI share normal op HOM warm</description>
                    <XDFAXIS id="x" uniqueid="0x0">
                      <EMBEDDEDDATA mmedaddress="0x10" mmedelementsizebits="16" mmedtypeflags="0x02" mmedcolcount="2"/>
                      <indexcount>2</indexcount>
                      <units>%</units>
                      <MATH equation="X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y" uniqueid="0x0">
                      <EMBEDDEDDATA mmedaddress="0x14" mmedelementsizebits="16" mmedtypeflags="0x02" mmedrowcount="2"/>
                      <indexcount>2</indexcount>
                      <units>rpm</units>
                      <MATH equation="X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x18" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/>
                      <units>-</units>
                      <MATH equation="X / 256.0"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent(),
            )
        }
        // KRKATE = 0.0420 ms/% (420 = 0x01A4), KRKATEPFI = 0.0680 ms/% (680 = 0x02A8).
        // At 200% load and 240 bar rail vs 100 bar ref: 0.0420 * 200 * sqrt(100/240) = 5.422 ms:
        // below DAZA's 6.0 ms target (0% PFI needed) and above DNWA's 5.0 ms target (>0% PFI needed).
        val bytes = ByteArray(64)
        bytes[0x04] = 0xA4.toByte(); bytes[0x05] = 0x01.toByte()
        bytes[0x02] = 0xA8.toByte(); bytes[0x03] = 0x02.toByte()
        // X axis (load %): 100, 200
        bytes[0x10] = 0x64.toByte(); bytes[0x11] = 0x00.toByte()
        bytes[0x12] = 0xC8.toByte(); bytes[0x13] = 0x00.toByte()
        // Y axis (rpm): 4000, 6000
        bytes[0x14] = 0xA0.toByte(); bytes[0x15] = 0x0F.toByte()
        bytes[0x16] = 0x70.toByte(); bytes[0x17] = 0x17.toByte()
        // Z data at 0x18..0x1B stays 0 (0% PFI share).
        val bin = File(dir, "med17_stock.bin").apply { writeBytes(bytes) }
        return xdf to bin
    }

    private fun TestCarFixture.bundledMed17(marker: String) =
        controller.defaultProfiles.value.single {
            it.ecuPlatform == EcuPlatform.MED17.name && it.name.contains(marker)
        }

    @Test
    fun `open Injectors page updates flow and target DI on-time across DNWA to DAZA and DAZA to DNWA, and keeps a typed size`(
        @TempDir tempDir: File,
    ) {
        val (xdf, bin) = writeNeutralMed17Fixture(tempDir)
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            val dnwa = fixture.bundledMed17("DNWA")
            val daza = fixture.bundledMed17("DAZA")
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
                carName = "RS3 Open Page",
                profileName = dnwa.name,
            )
            val tableDefs = fixture.calibration.state.value.tableDefinitions
            val ctx = CarContext.forCar(opened.car)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "open-injectors-page")
            val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }
            try {
                assertNull(fixture.settings.hardware.value.directCcMinAt100Bar)
                assertEquals("1333.0", vm.uiState.value.direct.flowRate)
                assertEquals("5.0", vm.uiState.value.split.targetDiOnTimeMs)

                // Pick DAZA by hand while the Injectors page stays open.
                assertNull(fixture.controller.applyProfileForCar(opened.car.id, daza, tableDefs))
                assertEquals("1077.0", vm.uiState.value.direct.flowRate)
                assertEquals("6.0", vm.uiState.value.split.targetDiOnTimeMs)

                // Pick DNWA by hand while the Injectors page stays open.
                assertNull(fixture.controller.applyProfileForCar(opened.car.id, dnwa, tableDefs))
                assertEquals("1333.0", vm.uiState.value.direct.flowRate)
                assertEquals("5.0", vm.uiState.value.split.targetDiOnTimeMs)

                // A size typed on the Injectors page stays through both picks.
                vm.updateDirectFlowRate("1250")
                assertEquals(1250.0, fixture.settings.hardware.value.directCcMinAt100Bar)
                assertNull(fixture.controller.applyProfileForCar(opened.car.id, daza, tableDefs))
                assertEquals(1250.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
                assertEquals("1250.0", vm.uiState.value.direct.flowRate)
                assertEquals("5.0", vm.uiState.value.split.targetDiOnTimeMs)

                assertNull(fixture.controller.applyProfileForCar(opened.car.id, dnwa, tableDefs))
                assertEquals(1250.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
                assertEquals("1250.0", vm.uiState.value.direct.flowRate)
                assertEquals("5.0", vm.uiState.value.split.targetDiOnTimeMs)
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `PFI Share probe follows profile injector size across new DNWA, DNWA to DAZA, and DAZA to DNWA`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val (xdf, bin) = writeNeutralMed17Fixture(tempDir)
        TestCarFixture.unconfined(root = File(tempDir, "store")).use { fixture ->
            val dnwa = fixture.bundledMed17("DNWA")
            val daza = fixture.bundledMed17("DAZA")
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
                carName = "RS3 Probe",
                profileName = dnwa.name,
            )
            val tableDefs = fixture.calibration.state.value.tableDefinitions
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(opened.car), "pfi-share-probe")
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                suspend fun settledPfiStatus(): StepStatus = withTimeout(5_000) {
                    flow.state.first { it.settled }.status(PFI_SHARE)
                }

                // New DNWA car: hardware empty, settings 1333 -> target 5.0 ms -> proposes PFI share (>0% vs 0% stored).
                assertNull(fixture.settings.hardware.value.directCcMinAt100Bar)
                assertEquals(StepStatus.READY, settledPfiStatus(), "stops=${flow.state.value.stops}, tables=${fixture.tables.map { it.first.tableName to it.second.zAxis.map { r -> r.toList() } }}")

                // Pick DAZA -> settings 1077 -> target 6.0 ms -> 0% PFI matches stored 0% -> no change proposed.
                assertNull(fixture.controller.applyProfileForCar(opened.car.id, daza, tableDefs))
                assertEquals(StepStatus.NONE, settledPfiStatus(), "after DAZA stops=${flow.state.value.stops}")

                // Pick DNWA -> settings 1333 -> target 5.0 ms -> proposes PFI share again.
                assertNull(fixture.controller.applyProfileForCar(opened.car.id, dnwa, tableDefs))
                assertEquals(StepStatus.READY, settledPfiStatus(), "after DNWA stops=${flow.state.value.stops}")
            } finally {
                scope.close()
            }
        }
    }
}
