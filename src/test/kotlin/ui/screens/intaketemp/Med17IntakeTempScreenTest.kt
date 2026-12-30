package ui.screens.intaketemp

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.runSkikoComposeUiTest
import ui.components.MapCellCommit
import ui.theme.MxTTheme
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The MED17 Intake Temp page on a real DS1 definition, from the logs and the typed cells to the draft's bytes. */
@OptIn(ExperimentalTestApi::class)
class Med17IntakeTempScreenTest {

    /** Full pedal on the requested boost at 20 °C with 60 % duty. */
    private fun onTargetLog() = File.createTempFile("mxt-iat-med17-", ".csv").apply {
        deleteOnExit()
        writeText(
            (listOf("; MxT Logger Export", "TIME,nmot_w,wdkba,pu_w,tans,pvds_w,pvdg1_w,ldtvm") +
                (0 until 20).map { "${it * 0.1},${4000 + it * 10},99,990,20,2300,2300,60" })
                .joinToString("\n") + "\n"
        )
    }

    @Test
    @RequiresPrivateTestData
    fun `a calculated LDIATA cell typed back to the file's value stays as typed, on screen and in the draft`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
        fun ldiata(bin: File) = FileInputStream(bin).use { BinParser.parseToList(it, definitions) }
            .single { it.first.tableDescription.startsWith("LDIATA ") }.second.zAxis.flatMap { it.toList() }
        val inFile = ldiata(stock)
        TestCarFixture.unconfined().use { car ->
            val draft = car.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true).draft!!
            runSkikoComposeUiTest(size = Size(1100f, 900f)) {
                lateinit var vm: Med17IntakeTempViewModel
                setContent {
                    MxTTheme(darkTheme = true) {
                        car.ProvideKoin {
                            vm = di.rememberMed17IntakeTempViewModel()
                            Med17IntakeTempScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                vm.onToolLogsChanged(listOf(onTargetLog()))
                waitUntil(timeoutMillis = 10_000) { !vm.uiState.value.isAnalyzing && vm.uiState.value.proposal?.writes?.size == 1 }

                // The coldest cell is calculated from the log, below what the file holds.
                onNodeWithTag("iat-LDIATA-cell-0-0").performScrollTo()
                editCell("iat-LDIATA-cell-0-0", String.format(Locale.ROOT, "%.2f", inFile[0]))
                waitUntil(timeoutMillis = 10_000) { !vm.uiState.value.isAnalyzing }
                waitForIdle()

                val shown = vm.uiState.value.proposal!!.ldiata!!.proposed.zAxis.flatMap { it.toList() }
                assertEquals(inFile[0], shown[0], 0.32)
                onNodeWithTag("iat-LDIATA-by-hand").assertTextEquals("1 by hand")
                clickBandWrite("iat-band")
                waitForIdle()
            }
            assertEquals(inFile[0], ldiata(draft.binFile)[0], 0.32)
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `one write takes LDIATA, then the typed load of the map switch and the typed offset, and nothing else`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
        fun read(bin: File) = FileInputStream(bin).use { BinParser.parseToList(it, definitions) }
        val before = read(stock)
        fun named(start: String) = before.single { it.first.tableDescription.startsWith(start) }
        TestCarFixture.unconfined().use { car ->
            val draft = car.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true).draft!!
            val original = draft.binFile.readBytes()
            runSkikoComposeUiTest(size = Size(1100f, 900f)) {
                lateinit var vm: Med17IntakeTempViewModel
                setContent {
                    MxTTheme(darkTheme = true) {
                        car.ProvideKoin {
                            vm = di.rememberMed17IntakeTempViewModel()
                            Med17IntakeTempScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                vm.onToolLogsChanged(listOf(onTargetLog()))
                waitUntil(timeoutMillis = 10_000) { !vm.uiState.value.isAnalyzing && vm.uiState.value.proposal?.writes?.size == 1 }

                onNodeWithTag("iat-switch-3").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) { !vm.uiState.value.isAnalyzing && vm.uiState.value.mapSwitch == 3 }
                vm.commitCells(Med17IntakeMap.LOAD, listOf(MapCellCommit(1, 2, 150.0)))
                waitUntil(timeoutMillis = 10_000) { !vm.uiState.value.isAnalyzing && vm.uiState.value.proposal?.writes?.size == 3 }
                vm.commitCells(Med17IntakeMap.OUTSIDE_AIR, listOf(MapCellCommit(0, 0, -5.0)))
                waitUntil(timeoutMillis = 10_000) { !vm.uiState.value.isAnalyzing && vm.uiState.value.proposal?.writes?.size == 4 }
                onNodeWithTag("iat-all-switches").assertExists()
                waitForIdle()
                clickBandWrite("iat-band")
                waitForIdle()
            }

            val written = read(draft.binFile)
            fun after(start: String) = written.single { it.first.tableDescription.startsWith(start) }.second.zAxis

            val (ldiata, ldiataBefore) = named("LDIATA ")
            val axis = if (ldiataBefore.xAxis.size > 1) ldiataBefore.xAxis else ldiataBefore.yAxis
            fun values(z: Array<Array<Double>>) = z.flatMap { it.toList() }
            val anchor = axis.indices.filter { axis[it] >= 20.0 }.minBy { axis[it] }
            values(after("LDIATA ")).forEachIndexed { i, value ->
                val expected = if (axis[i] >= 20.0) values(ldiataBefore.zAxis)[i]
                else values(ldiataBefore.zAxis)[anchor] - min(15.0, 60.0 * (sqrt(293.15 / (273.15 + axis[i])) - 1.0))
                // The definition stores LDIATA in steps of 0.64 % duty.
                assertEquals(expected, value, 0.32, "LDIATA at ${axis[i]} °C")
            }
            for (fuel in listOf("Gasoline", "Ethanol")) {
                assertEquals(150.0, after("KFRLXTSRN $fuel 3 ")[1][2], 0.02, fuel)
            }
            assertEquals(-5.0, after("BstCtl_rIntglLimAmbT_M ")[0][0], 0.05)

            // Nothing outside the four tables moved.
            val allowed = listOf(
                ldiata, named("KFRLXTSRN Gasoline 3 ").first, named("KFRLXTSRN Ethanol 3 ").first,
                named("BstCtl_rIntglLimAmbT_M ").first,
            ).flatMap { definition ->
                val z = definition.zAxis
                val cells = before.single { it.first.tableDescription == definition.tableDescription }.second.zAxis
                    .sumOf { it.size }
                (z.address until z.address + cells * z.sizeBits / 8).toList()
            }.toSet()
            val bytes = draft.binFile.readBytes()
            assertEquals(original.size, bytes.size)
            val moved = bytes.indices.filter { bytes[it] != original[it] && it !in allowed }
            assertTrue(moved.isEmpty(), "${moved.size} bytes moved outside the four tables")
            assertContentEquals(original, stock.readBytes())
        }
    }
}
