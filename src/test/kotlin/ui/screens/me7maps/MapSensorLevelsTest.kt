package ui.screens.me7maps

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import data.project.CarContext
import data.project.MapSensorPoints
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.port.CalibrationState
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Range, points and constants: each can be typed over, and a change higher up resets what is below. */
class MapSensorLevelsTest {

    private fun page(
        tmp: File,
        without: String? = null,
        test: (Me7ProtectionViewModel, FakeCarSettingsRepository, FakeBinWriteGateway) -> Unit,
    ) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(tmp, "R1.bin"))
        val defs = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it) }.second
        val tables = bin.inputStream().use { BinParser.parseToList(it, defs) }.filterNot { it.first.tableName == without }
        val repository = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = defs, binFile = bin, mapSource = bin)
        )
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        // The real ranges: DSLOFS is signed.
        writer.encodableRangeResolver = { BinWriter.encodableRange(it) }
        val settings = FakeCarSettingsRepository()
        val app = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher()), repository, writer, settings))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "map-sensor-levels")
            val vm = scope.get<Me7ProtectionViewModel> { parametersOf(context) }
            test(vm, settings, writer)
            vm.close()
            scope.close()
        } finally {
            app.close()
        }
    }

    private fun Me7ProtectionViewModel.points() =
        uiState.value.let { listOf(it.v1Text, it.p1Text, it.v2Text, it.p2Text) }

    private fun Me7ProtectionViewModel.constants() = uiState.value.let { it.dslgradText to it.dslofsText }

    @Test
    fun `a stock file opens on its own sensor with nothing to write`(@TempDir tmp: File) = page(tmp) { vm, settings, _ ->
        assertEquals("2500", vm.uiState.value.rangeText)
        assertEquals("541.00" to "-16.41", vm.constants())
        assertTrue(vm.uiState.value.changedConstants.isEmpty())
        assertTrue(vm.uiState.value.typedFields.isEmpty())
        assertNull(vm.uiState.value.mapSensorRefusalReason)
        assertNull(settings.hardware.value.mapSensor)
    }

    @Test
    fun `a range of 4000 fills its points and their constants`(@TempDir tmp: File) = page(tmp) { vm, _, _ ->
        vm.updateRange("4000")
        assertEquals(listOf("0.40", "200", "4.65", "4000"), vm.points())
        // 3800 hPa over 4.25 V, through 200 hPa at 0.40 V.
        assertEquals("894.12" to "-157.65", vm.constants())
        assertEquals(setOf(MapSensorField.RANGE), vm.uiState.value.typedFields)
    }

    @Test
    fun `5000 is a range MxT knows`(@TempDir tmp: File) = page(tmp) { vm, settings, _ ->
        vm.updateRange("5000")
        assertEquals(MapSensorPoints(0.50, 500.0, 4.50, 5000.0), settings.hardware.value.mapSensor)
        // 4500 hPa over 4.0 V, through 500 hPa at 0.50 V.
        assertEquals("1125.00" to "-62.50", vm.constants())
    }

    @Test
    fun `a typed P2 drops a typed DSLGRAD, and Reset takes a typed one back`(@TempDir tmp: File) =
        page(tmp) { vm, settings, _ ->
            vm.updateRange("4000")
            vm.updateDslgrad("700")
            assertEquals(700.0, settings.hardware.value.mapSensorConstants?.dslgradHpaPerV)
            assertEquals("700" to "-157.65", vm.constants())
            assertTrue(MapSensorField.DSLGRAD in vm.uiState.value.typedFields)

            vm.updateP2("3000")
            assertNull(settings.hardware.value.mapSensorConstants)
            // 2800 hPa over 4.25 V.
            assertEquals("658.82" to "-63.53", vm.constants())

            vm.updateDslofs("-100")
            vm.resetConstants()
            assertNull(settings.hardware.value.mapSensorConstants)
            assertEquals("658.82" to "-63.53", vm.constants())
        }

    @Test
    fun `a range drops typed points and constants`(@TempDir tmp: File) = page(tmp) { vm, settings, _ ->
        vm.updateP2("3100")
        vm.updateDslgrad("700")
        vm.updateRange("3000")
        assertEquals(MapSensorPoints(0.40, 200.0, 4.65, 3000.0), settings.hardware.value.mapSensor)
        assertNull(settings.hardware.value.mapSensorConstants)
        assertEquals("658.82" to "-63.53", vm.constants())
    }

    @Test
    fun `what cannot be written greys the button with its reason`(@TempDir tmp: File) = page(tmp) { vm, _, writer ->
        fun refused(reason: String) {
            assertEquals(reason, vm.uiState.value.mapSensorRefusalReason)
            vm.requestMapSensorWrite(writer.writeTarget)
            assertNull(vm.uiState.value.pendingWrite)
        }
        vm.updateV2("0.20")
        refused("V2 above V1 · P2 above P1")
        vm.updateV2("4.65")
        vm.updateDslgrad("0")
        refused("DSLGRAD above 0")
        vm.updateDslgrad("70000")
        refused("DSLGRAD cannot be stored")
        vm.updateDslgrad("700")
        assertNull(vm.uiState.value.mapSensorRefusalReason)
    }

    @Test
    fun `a definition without DSLOFS still writes DSLGRAD`(@TempDir tmp: File) =
        page(tmp, without = "DSLOFS") { vm, _, writer ->
            assertEquals(listOf("DSLOFS is not in this definition"), vm.uiState.value.missingConstants)
            vm.updateRange("3000")
            assertEquals(listOf("DSLGRAD"), vm.uiState.value.changedConstants)
            vm.requestMapSensorWrite(writer.writeTarget)
            vm.confirmWrite()
            assertEquals(listOf("DSLGRAD"), writer.writtenBatches.single().second.map { it.first.tableName })
        }

    @Test
    fun `typed constants are the sensor's, so a 5120 BIN shows half of them`(@TempDir tmp: File) =
        page(tmp) { vm, settings, _ ->
            vm.updateRange("4000")
            vm.updateDslgrad("900")
            settings.setHack5120(true)
            assertEquals("450.00" to "-78.82", vm.constants())
            vm.updateDslofs("-70")
            settings.setHack5120(false)
            assertEquals("900.00" to "-140.00", vm.constants())
        }

    @Test
    fun `with one constant defined, what is typed into it is written`(@TempDir tmp: File) =
        page(tmp, without = "DSLOFS") { vm, _, writer ->
            vm.updateDslgrad("700")
            assertEquals(listOf("DSLGRAD"), vm.uiState.value.changedConstants)
            vm.requestMapSensorWrite(writer.writeTarget)
            vm.confirmWrite()
            assertEquals(700.0, writer.writtenBatches.single().second.single().second.zAxis[0][0])
        }

    @Test
    fun `a field cleared to type it again leaves nothing typed on the car`(@TempDir tmp: File) =
        page(tmp) { vm, settings, _ ->
            vm.updateDslgrad("6")
            vm.updateDslgrad("")
            assertNull(settings.hardware.value.mapSensorConstants)
            assertEquals("DSLGRAD above 0", vm.uiState.value.mapSensorRefusalReason)
        }

    @Test
    fun `a range half typed leaves typed points alone`(@TempDir tmp: File) = page(tmp) { vm, settings, _ ->
        vm.updateRange("4000")
        vm.updateP2("4100")
        vm.updateRange("400")
        assertEquals(4100.0, settings.hardware.value.mapSensor?.p2Hpa)
        assertEquals(4000.0, settings.hardware.value.mapSensorRangeMbar)
    }

    @Test
    fun `a range typed in bar greys the write until it is in mbar`(@TempDir tmp: File) = page(tmp) { vm, _, _ ->
        vm.updateRange("4000")
        vm.updateRange("3")
        assertEquals("Range in mbar, from 1000", vm.uiState.value.mapSensorRefusalReason)
        vm.updateRange("3000")
        assertNull(vm.uiState.value.mapSensorRefusalReason)
    }
}
