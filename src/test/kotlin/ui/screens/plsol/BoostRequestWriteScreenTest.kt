package ui.screens.plsol

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.SemanticsMatcher
import ui.components.ChartSeries
import ui.components.ChartSeriesKey
import org.junit.jupiter.api.io.TempDir
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import replay.ComposeInteractions.bandWriteButton
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import support.runSkikoComposeUiTest
import ui.components.BinWriteStatus
import ui.theme.MxTTheme
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Boost Request as the tuner uses it, on the real definitions: what is typed is what the draft holds. */
@OptIn(ExperimentalTestApi::class)
class BoostRequestWriteScreenTest {

    private val bin551m = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf551m = File("example/me7/xdf/8D0907551M-20190711.xdf")

    private fun onBoostRequest(
        family: EcuPlatform,
        bin: File,
        xdf: File,
        test: SkikoComposeUiTest.(draft: File) -> Unit,
    ) {
        TestCarFixture.unconfined().use { car ->
            val opened = car.openCar(family = family, bin = bin, xdf = xdf, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen() } } }
                waitForIdle()
                test(opened.draft!!.binFile)
            }
        }
    }

    @Test
    fun `boost typed on ME7 writes LDRXN and its knock limit into the draft`() =
        onBoostRequest(EcuPlatform.ME7, bin551m, xdf551m) { draft ->
            writeButton().assertIsNotEnabled()
            click("plsol-unit-mbar")
            editCell("plsol-boost-cell-0-7", "987")

            assertEquals("166.7", text("plsol-ldrxn-cell-0-7"))
            assertEquals("141.7", text("plsol-ldrxnzk-cell-0-7"))
            assertEquals("139.0", text("plsol-ldrxn-inrev-7"), "the file's LDRXN stays under it")

            clickBandWrite("plsol-write-band")
            confirm()

            val bytes = draft.readBytes()
            assertContentEquals(byteArrayOf(0xCA.toByte(), 0x1B), bytes.copyOfRange(0x1DD02, 0x1DD04))
            assertContentEquals(byteArrayOf(0x9F.toByte(), 0x17), bytes.copyOfRange(0x1DD44, 0x1DD46))
            // The page reads the draft again and has nothing left to write.
            assertEquals("166.7", text("plsol-ldrxn-inrev-7"))
            writeButton().assertIsNotEnabled()
        }

    @Test
    fun `MED9 writes LDXRN and its KFLDHBN, and has no knock limit to move`() =
        onBoostRequest(
            EcuPlatform.MED9,
            File("binaries/med9/1K0907115S_STOCK.bin"),
            File("binaries/med9/1K0907115S.xdf"),
        ) { draft ->
            val before = draft.readBytes()
            onNodeWithText("LDRXNZK is not in this definition").assertExists()
            editCell("plsol-ldrxn-cell-0-7", "150")
            onNodeWithTag("plsol-ceiling-root").performScrollTo()
            editCell("plsol-ceiling-cell-0-1", "2")

            clickBandWrite("plsol-write-band")
            confirm()

            val bytes = draft.readBytes()
            // 150 % is raw 6400, most significant byte first, in the eighth cell of LDXRN.
            assertContentEquals(byteArrayOf(0x19, 0x00), bytes.copyOfRange(0x1CF338, 0x1CF33A))
            // 2.0 is raw 128: coldest intake temperature, second engine speed.
            assertEquals(128.toByte(), bytes[0x1CF2C9])
            assertContentEquals(before.copyOfRange(0x1CF32A, 0x1CF338), bytes.copyOfRange(0x1CF32A, 0x1CF338))
        }

    @Test
    fun `typing back what the file gives writes nothing`() =
        onBoostRequest(EcuPlatform.ME7, bin551m, xdf551m) { _ ->
            click("plsol-unit-mbar")
            val fileBoost = text("plsol-boost-inrev-7")
            editCell("plsol-boost-cell-0-7", "987")
            writeButton().assertIsEnabled()

            editCell("plsol-boost-cell-0-7", fileBoost)

            assertEquals("139", text("plsol-ldrxn-cell-0-7"))
            writeButton().assertIsNotEnabled()
            onNodeWithTag("plsol-ldrxnzk-scroll").performScrollTo()
            retype("plsol-ldrxnzk-cell-0-7", "99")
            assertEquals("99", text("plsol-ldrxnzk-cell-0-7"))
            writeButton().assertIsNotEnabled()
        }

    @Test
    fun `a knock limit typed at its 15 percent default stays when LDRXN changes again`() =
        onBoostRequest(EcuPlatform.ME7, bin551m, xdf551m) { _ ->
            click("plsol-unit-mbar")
            editCell("plsol-boost-cell-0-7", "987")
            onNodeWithTag("plsol-ldrxnzk-scroll").performScrollTo()
            assertEquals("141.7", text("plsol-ldrxnzk-cell-0-7"))
            retype("plsol-ldrxnzk-cell-0-7", "141.7")

            onNodeWithTag("plsol-ldrxn-scroll").performScrollTo()
            editCell("plsol-boost-cell-0-7", "1100")

            // (2113 * 1.016 - 35) * 0.083498 = 176.3 % load for 1100 mbar.
            assertEquals("176.3", text("plsol-ldrxn-cell-0-7"))
            assertEquals("141.7", text("plsol-ldrxnzk-cell-0-7"))
        }

    @Test
    fun `a load past KFMIOP's axis is refused with that number and Reset takes it back`() =
        onBoostRequest(EcuPlatform.ME7, bin551m, xdf551m) { draft ->
            val before = draft.readBytes()
            editCell("plsol-ldrxn-cell-0-7", "200")

            writeButton().assertIsNotEnabled()
            assertEquals("200", text("plsol-ldrxn-cell-0-7"), "never clamped")
            assertTrue("191.3" in bandText(), bandText())

            click("plsol-ldrxn-reset")
            assertEquals("139", text("plsol-ldrxn-cell-0-7"))
            assertContentEquals(before, draft.readBytes())
        }

    @Test
    fun `each table counts what was typed in it, and its Reset leaves the others`() =
        onBoostRequest(EcuPlatform.ME7, bin551m, xdf551m) { _ ->
            click("plsol-unit-mbar")
            val ratioInFile = text("plsol-ceiling-cell-0-0")
            editCell("plsol-boost-cell-0-7", "987")
            onNodeWithTag("plsol-ldrxnzk-scroll").performScrollTo()
            editCell("plsol-ldrxnzk-cell-0-7", "150")
            onNodeWithTag("plsol-ceiling-cell-0-0").performScrollTo()
            editCell("plsol-ceiling-cell-0-0", "1.5")

            for (table in listOf("plsol-ldrxn", "plsol-ldrxnzk", "plsol-ceiling")) {
                onNodeWithTag("$table-by-hand").performScrollTo()
                assertEquals("1 by hand", text("$table-by-hand"), table)
            }
            onNodeWithTag("plsol-reset").assertDoesNotExist()

            click("plsol-ldrxnzk-reset")
            assertEquals("141.7", text("plsol-ldrxnzk-cell-0-7"), "15 % below the boost typed again")
            assertEquals("166.7", text("plsol-ldrxn-cell-0-7"))
            assertEquals("1.5", text("plsol-ceiling-cell-0-0"))
            onNodeWithTag("plsol-ldrxnzk-reset").assertDoesNotExist()

            onNodeWithTag("plsol-ldrxnzk-scroll").performScrollTo()
            editCell("plsol-ldrxnzk-cell-0-7", "150")
            click("plsol-ldrxn-reset")
            assertEquals("139", text("plsol-ldrxn-cell-0-7"))
            assertEquals("150", text("plsol-ldrxnzk-cell-0-7"))

            click("plsol-ceiling-reset")
            assertEquals(ratioInFile, text("plsol-ceiling-cell-0-0"))
            assertEquals("150", text("plsol-ldrxnzk-cell-0-7"))
        }

    @Test
    @RequiresPrivateTestData
    fun `a DS1 ceiling and boost limit are each reset on their own`() =
        onDs1({ it.flat("KFVNTUXS", 0, 2.0) }) { _, _, _ ->
            val ceilingInFile = onNodeWithTag("plsol-ds1-ceiling").fieldText()
            typeBoost("2300")
            onNodeWithTag("plsol-ds1-ceiling").performScrollTo()
            onNodeWithTag("plsol-ds1-ceiling").performTextReplacement("2500")
            waitForIdle()

            click("plsol-ds1-ceiling-reset")
            assertEquals(ceilingInFile, onNodeWithTag("plsol-ds1-ceiling").fieldText())
            assertEquals("2300", boostField())

            onNodeWithTag("plsol-ds1-ceiling").performScrollTo()
            onNodeWithTag("plsol-ds1-ceiling").performTextReplacement("2500")
            waitForIdle()
            click("plsol-ds1-ratio-reset")
            assertEquals("2026", boostField())
            assertEquals("2500", onNodeWithTag("plsol-ds1-ceiling").fieldText())
        }

    @Test
    @RequiresPrivateTestData
    fun `fuels whose load limits differ are each named with their own lift`() =
        onDs1({ it.flat("KFVNTUXS", 0, 2.0) + it.flat("KFRLXTSRN", 0, gasoline = 200.0, ethanol = 210.0) }) { _, vm, _ ->
            vm.updateKfurl("0.1")
            vm.updatePbrints("100")
            waitForIdle()
            typeBoost("2400")

            // (2400 - 100) * 0.1 is 230 % of load: both go to 5 % over it.
            val band = bandText()
            assertTrue("Load limit · Gasoline" in band, band)
            assertTrue("Load limit · Ethanol" in band, band)
            assertTrue("200" in band && "210" in band, band)
        }

    @Test
    fun `a file whose KFVPLGU is not 1,0 everywhere takes no boost request`() {
        // The bytes of KFVPLGU's first cell, from the definition: 1.0 is what Bosch ships.
        val cell = FileInputStream(xdf551m).use { XdfParser.parseToList(it).second }
            .single { it.tableName == "KFVPLGU" }.zAxis
        val bytes = bin551m.readBytes()
        bytes[cell.address] = (bytes[cell.address] - 1).toByte()
        val tuned = File.createTempFile("mxt-kfvplgu-", ".bin").apply { deleteOnExit(); writeBytes(bytes) }

        onBoostRequest(EcuPlatform.ME7, tuned, xdf551m) { draft ->
            val before = draft.readBytes()
            editCell("plsol-ldrxn-cell-0-7", "150")

            writeButton().assertIsNotEnabled()
            assertTrue("KFVPLGU is not 1.0 in this file." in bandText(), bandText())
            assertContentEquals(before, draft.readBytes())
        }
    }

    @Test
    fun `entries survive a change of pill and unit`() =
        onBoostRequest(EcuPlatform.ME7, bin551m, xdf551m) { _ ->
            editCell("plsol-ldrxn-cell-0-7", "150")
            click("plsol-pill-AIRFLOW")
            click("plsol-unit-mbar")
            click("plsol-pill-REQUEST")

            assertEquals("150", text("plsol-ldrxn-cell-0-7"))
        }

    @Test
    fun `a confirmation does not write once the request behind it has changed`() {
        TestCarFixture.unconfined().use { car ->
            val draft = car.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdf551m, openDraft = true).draft!!
            val before = draft.binFile.readBytes()
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                lateinit var vm: PlsolViewModel
                setContent {
                    MxTTheme(darkTheme = false) {
                        car.ProvideKoin {
                            vm = di.rememberPlsolViewModel()
                            PlsolScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                editCell("plsol-boost-cell-0-7", "14.3")
                clickBandWrite("plsol-write-band")
                onNodeWithTag("write-confirm-yes").assertExists()

                vm.updateBarometricPressure("900")
                waitForIdle()
                confirm()

                assertContentEquals(before, draft.binFile.readBytes())
                assertTrue(vm.uiState.value.writeStatus is BinWriteStatus.Blocked, "${vm.uiState.value.writeStatus}")
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `one DS1 boost number fills the picked map switch, then all ten, each keeping its shape`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
        fun limit(bin: File, fuel: String, switch: Int) = FileInputStream(bin).use { BinParser.parseToList(it, definitions) }
            .single { it.first.tableDescription.startsWith("KFVNTUXS $fuel $switch ") }.second

        onBoostRequest(EcuPlatform.MED17, stock, xdf) { draft ->
            click("plsol-switch-3")
            typeBoost("2400")
            clickBandWrite("plsol-write-band")
            confirm()

            for (fuel in listOf("Gasoline", "Ethanol")) {
                val before = limit(stock, fuel, 3)
                val written = limit(draft, fuel, 3).zAxis
                // One factor over every engine speed and ambient pressure: the peak at 1013 mbar becomes 2400.
                val factor = 2400.0 / 1013.0 / before.zAxis.maxOf { row -> seaLevel(before.xAxis, row) }
                for (r in written.indices) for (c in written[r].indices) {
                    assertEquals(before.zAxis[r][c] * factor, written[r][c], 0.001, "$fuel 3 cell $r $c")
                }
                assertTrue(limit(stock, fuel, 2).zAxis.contentDeepEquals(limit(draft, fuel, 2).zAxis), "$fuel 2 is left alone")
            }

            click("plsol-all-switches")
            typeBoost("2350")
            clickBandWrite("plsol-write-band")
            confirm()

            for (fuel in listOf("Gasoline", "Ethanol")) for (switch in 0..9) {
                val written = limit(draft, fuel, switch)
                assertEquals(
                    2350.0 / 1013.0, written.zAxis.maxOf { seaLevel(written.xAxis, it) }, 0.001, "$fuel $switch"
                )
            }
        }
    }

    /** The 404E definition without its switched tables: a stock file as MxT sees one. */
    private fun stockOnly(xdf: File): File {
        val switched = Regex("""<description>(KF\w+) (Gasoline|Ethanol) [0-9]""")
        val text = Regex("""<XDFTABLE.*?</XDFTABLE>""", RegexOption.DOT_MATCHES_ALL)
            .replace(xdf.readText(Charsets.ISO_8859_1)) { if (switched.containsMatchIn(it.value)) "" else it.value }
        return File.createTempFile("mxt-stock-", ".xdf").apply { deleteOnExit(); writeText(text, Charsets.ISO_8859_1) }
    }

    @Test
    @RequiresPrivateTestData
    fun `on a stock file the sensor warning names what full pedal asks, and goes when that fits the sensors`() {
        val xdf = stockOnly(PrivateTestData.file("example/med17/404E/404E_normal.xdf"))
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                lateinit var vm: PlsolViewModel
                setContent {
                    MxTTheme(darkTheme = true) {
                        car.ProvideKoin {
                            vm = di.rememberPlsolViewModel()
                            PlsolScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                vm.updatePbrints("50")
                // Far above any sensor: what reaches them is what full pedal asks, not the limit.
                typeBoost("5000")

                // A load takes little pressure at 0.2 % per hPa, so full pedal stays inside the sensors.
                vm.updateKfurl("0.2")
                waitForIdle()
                assertTrue("sensor limit" !in bandText(), bandText())

                // At 0.05 the same load takes four times the pressure.
                vm.updateKfurl("0.05")
                waitForIdle()
                val asked = Regex("""Full pedal asks for (\d+) mbar, above the (\d+) mbar sensor limit""")
                    .find(bandText())
                assertNotNull(asked, bandText())
                val (mbar, limit) = asked.destructured
                assertTrue(mbar.toInt() in (limit.toInt() + 1)..4999, bandText())
            }
        }
    }

    /** A boost limit row read at 1013 mbar, between the two ambient pressures around it. */
    private fun seaLevel(ambient: Array<Double>, row: Array<Double>): Double {
        val above = ambient.indexOfFirst { it >= 1013.0 }
        if (above < 0) return row.last()
        if (above == 0) return row.first()
        val share = (1013.0 - ambient[above - 1]) / (ambient[above] - ambient[above - 1])
        return row[above - 1] + share * (row[above] - row[above - 1])
    }

    private fun SkikoComposeUiTest.typeBoost(text: String) {
        onNodeWithTag("plsol-ds1-boost").performScrollTo()
        onNodeWithTag("plsol-ds1-boost").performTextReplacement(text)
        waitForIdle()
    }

    private fun SkikoComposeUiTest.boostField(): String {
        onNodeWithTag("plsol-ds1-boost").performScrollTo()
        return onNodeWithTag("plsol-ds1-boost").fieldText()
    }

    @Test
    @RequiresPrivateTestData
    fun `a DS1 request above the ceiling raises it, says so, and keeps a ceiling typed back`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        onBoostRequest(EcuPlatform.MED17, stock, xdf) { _ ->
            onNodeWithTag("plsol-ds1-ceiling").performScrollTo()
            val held = onNodeWithTag("plsol-ds1-ceiling").fieldText()
            // More than the file's own limit asks, so the ceiling has to move for it.
            val asked = maxOf(held.toInt(), boostField().toInt()) + 200
            typeBoost(asked.toString())

            assertTrue("Ceiling" in bandText(), bandText())
            assertTrue(onNodeWithTag("plsol-ds1-ceiling").fieldText().toInt() >= asked)

            onNodeWithTag("plsol-ds1-ceiling").performScrollTo()
            onNodeWithTag("plsol-ds1-ceiling").performTextReplacement("")
            assertEquals("", onNodeWithTag("plsol-ds1-ceiling").fieldText(), "it can be retyped")
            onNodeWithTag("plsol-ds1-ceiling").performTextReplacement(held)
            waitForIdle()

            assertTrue("caps the" in bandText(), bandText())
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `the DS1 number gasoline already reads fills ethanol and leaves gasoline's bytes`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
        fun tables(bin: File) = FileInputStream(bin).use { BinParser.parseToList(it, definitions) }
        fun table(bin: File, description: String) =
            tables(bin).single { it.first.tableDescription.startsWith(description) }

        // The two fuels of this file ask for the same, so ethanol is first set 10 % lower.
        val differing = File.createTempFile("mxt-fuels-", ".bin").apply { deleteOnExit() }
        stock.copyTo(differing, overwrite = true)
        BinWriter.writeBatch(differing, listOf("KFVNTUXS Ethanol 0 ").map { name ->
            val (definition, map) = table(differing, name)
            definition to Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { r ->
                Array(map.zAxis[r].size) { c -> map.zAxis[r][c] * 0.9 }
            })
        })
        fun bytes(bin: File, description: String): ByteArray {
            val axis = table(bin, description).first.zAxis
            val length = table(bin, description).second.zAxis.sumOf { it.size } * axis.sizeBits / 8
            return bin.readBytes().copyOfRange(axis.address, axis.address + length)
        }

        onBoostRequest(EcuPlatform.MED17, differing, xdf) { draft ->
            val gasoline = boostField()
            typeBoost("")
            typeBoost(gasoline)
            clickBandWrite("plsol-write-band")
            confirm()

            assertTrue(
                bytes(draft, "KFVNTUXS Gasoline 0 ").contentEquals(bytes(differing, "KFVNTUXS Gasoline 0 ")),
                "Gasoline keeps its bytes"
            )
            assertTrue(
                !bytes(draft, "KFVNTUXS Ethanol 0 ").contentEquals(bytes(differing, "KFVNTUXS Ethanol 0 ")),
                "Ethanol takes the number"
            )
        }
    }

    @Test
    fun `a ceiling the definition lacks says so`() {
        val without = File.createTempFile("mxt-no-kfldhbn-", ".xdf").apply { deleteOnExit() }
        without.writeText(
            xdf551m.readText(Charsets.ISO_8859_1).replace("<title>KFLDHBN", "<title>GONE"), Charsets.ISO_8859_1
        )
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = without, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen() } } }
                waitForIdle()

                onNodeWithText("KFLDHBN is not in this definition").assertExists()
            }
        }
    }

    @Test
    fun `a knock limit the definition lacks says so`() {
        val without = File.createTempFile("mxt-no-ldrxnzk-", ".xdf").apply { deleteOnExit() }
        without.writeText(
            xdf551m.readText(Charsets.ISO_8859_1).replace("<title>LDRXNZK", "<title>GONE"), Charsets.ISO_8859_1
        )
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = without, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen() } } }
                waitForIdle()

                onNodeWithText("LDRXNZK is not in this definition").assertExists()
            }
        }
    }

    @Test
    fun `boost typed in psi is converted to load`() =
        onBoostRequest(EcuPlatform.ME7, bin551m, xdf551m) { _ ->
            // 14.3 psi is 986 mbar: (1999 * 1.016 - 35) * 0.083498 = 166.66 % load, which the file holds as 166.64.
            editCell("plsol-boost-cell-0-7", "14.3")

            assertEquals("166.6", text("plsol-ldrxn-cell-0-7"))
        }

    @Test
    fun `asking for less leaves the knock limit out of the write, and the band names what it writes`() =
        onBoostRequest(EcuPlatform.ME7, bin551m, xdf551m) { _ ->
            editCell("plsol-ldrxn-cell-0-7", "130")

            assertEquals("99", text("plsol-ldrxnzk-cell-0-7"))
            assertTrue("LDRXN_1_A" in bandText() && "LDRXNZK" !in bandText(), bandText())

            editCell("plsol-ldrxn-cell-0-7", "150")
            assertTrue("LDRXN · LDRXNZK" in bandText(), bandText())
        }

    @Test
    fun `the most boost the logs reached stands under its engine speed`() {
        val log = File.createTempFile("mxt-wot-", ".csv").apply { deleteOnExit() }
        log.writeText(
            listOf(
                "TIME,nmot,wdkba,pvdks_w,pus_w,rl_w,mshfm_w",
                "sec.ms,1/min,% DK,hPa,hPa,%,kg/h",
                "0.0,2980,95.0,1950.0,1000.0,165.0,520.0",
                "0.1,3020,95.0,1900.0,1000.0,160.0,500.0",
                "0.2,3500,95.0,2100.0,1000.0,180.0,600.0",
            ).joinToString("\n") + "\n"
        )
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdf551m, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                lateinit var vm: PlsolViewModel
                setContent {
                    MxTTheme(darkTheme = true) {
                        car.ProvideKoin {
                            vm = di.rememberPlsolViewModel()
                            PlsolScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                click("plsol-unit-mbar")

                vm.loadLogFiles(listOf(log), "Rev. 0")
                waitUntil(timeoutMillis = 10_000) { vm.uiState.value.loggedWotRpmPoints.isNotEmpty() }
                waitForIdle()

                assertEquals("950", text("plsol-most-logged-7"))
                assertEquals("1100", text("plsol-most-logged-8"))
                assertEquals("", text("plsol-most-logged-6"))

                // What the page does when the logs are deselected: their boost leaves with them.
                vm.clearLogs()
                waitForIdle()

                onNodeWithTag("plsol-most-logged-7").assertDoesNotExist()
                onNodeWithTag("plsol-most-logged-8").assertDoesNotExist()
            }
        }
    }

    @Test
    fun `entries typed over one file are dropped when the file under them changes`() {
        TestCarFixture.unconfined().use { car ->
            val draft = car.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdf551m, openDraft = true).draft!!
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen() } } }
                waitForIdle()
                editCell("plsol-ldrxn-cell-0-7", "150")
                writeButton().assertIsEnabled()

                // Another page writes LDRXN: the first engine speed, not the one typed here.
                // The definition lists these bytes a second time as "(PSI)".
                fun ldrxn() = car.tables.first { it.first.tableName == "LDRXN_1_A" && "PSI" !in it.first.tableDescription }
                val (definition, map) = ldrxn()
                val values = Array(map.zAxis.size) { r -> map.zAxis[r].copyOf() }
                values[0][0] = 105.0
                car.binWriter.writeBatchToDraft(listOf(definition to Map3d(map.xAxis, map.yAxis, values)))
                waitUntil(timeoutMillis = 10_000) { ldrxn().second.zAxis[0][0] in 104.9..105.01 }
                waitForIdle()

                assertEquals("139", text("plsol-ldrxn-cell-0-7"))
                writeButton().assertIsNotEnabled()
                assertTrue(draft.binFile.isFile)
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `a changed boost above what the sensors read is warned about, and nothing else is`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen() } } }
                // 2100 is the most these sensors read, so 2000 is the most a requested boost may be.
                car.binWriter.writeBatchToDraft(car.tables.sensorsReadingTo2100())
                waitUntil(timeoutMillis = 10_000) { car.tables.sensorsReadTo2100() }
                waitForIdle()

                // The stock file asks for more than that, and that alone says nothing.
                assertTrue(boostField().toDouble() > 2000.0)
                assertNoSensorWarning()

                typeBoost("2000")
                writeButton().assertIsEnabled()
                assertNoSensorWarning()

                typeBoost("2001")
                onNodeWithText("2001 mbar is above the 2000 mbar sensor limit", substring = true).assertExists()
                writeButton().assertIsEnabled()

                // A reading with a fraction: the warning's two numbers must not round into each other.
                car.binWriter.writeBatchToDraft(listOf("PVDMX", "PSRMX").map { symbol ->
                    car.tables.sensorScalar(symbol).first to
                        Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(2099.8)))
                })
                waitUntil(timeoutMillis = 10_000) {
                    listOf("PVDMX", "PSRMX").all { car.tables.sensorScalar(it).second.zAxis[0][0] in 2099.5..2099.81 }
                }
                waitForIdle()
                typeBoost("2000")
                onNodeWithText("2000 mbar is above the 1999 mbar sensor limit", substring = true).assertExists()
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `a file that does not say what its sensors read gives no sensor warning`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        // Without its factor the sensor before the throttle says no top; the limit alone is not one.
        val without = File.createTempFile("mxt-no-factor-", ".xdf").apply { deleteOnExit() }
        without.writeText(
            xdf.readText(Charsets.ISO_8859_1).replace("PThrVlvUs_facCnvnSlopSentB1_C", "GONE1"), Charsets.ISO_8859_1,
        )
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.MED17, bin = stock, xdf = without, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen() } } }
                waitForIdle()

                typeBoost("2900")

                writeButton().assertIsEnabled()
                assertNoSensorWarning()
            }
        }
    }

    private fun SkikoComposeUiTest.assertNoSensorWarning() {
        onNodeWithText("sensor limit", substring = true).assertDoesNotExist()
    }

    @Test
    @RequiresPrivateTestData
    fun `a DS1 entry is dropped when its map switch's table changes`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen() } } }
                waitForIdle()
                val fileShown = boostField()
                typeBoost("2400")
                writeButton().assertIsEnabled()

                // The same switch's boost table changes at another engine speed.
                fun boost() = car.tables.single { it.first.tableDescription.startsWith("KFVNTUXS Gasoline 0 ") }
                val (definition, map) = boost()
                val values = Array(map.zAxis.size) { r -> map.zAxis[r].copyOf() }
                values[0] = DoubleArray(values[0].size) { values[0][it] * 0.95 }.toTypedArray()
                val before = map.zAxis[0][0]
                car.binWriter.writeBatchToDraft(listOf(definition to Map3d(map.xAxis, map.yAxis, values)))
                waitUntil(timeoutMillis = 10_000) { boost().second.zAxis[0][0] < before * 0.97 }
                waitForIdle()

                assertEquals(fileShown, boostField())
                writeButton().assertIsNotEnabled()
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `a DS1 cell left open does not move to another map switch`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen() } } }
                // Two switches holding the same limits: nothing in the tables shows that the switch changed.
                fun boost(title: String) = car.tables.single { it.first.tableDescription.startsWith("KFVNTUXS $title ") }
                car.binWriter.writeBatchToDraft(listOf("Gasoline", "Ethanol").map { fuel ->
                    val (_, from) = boost("$fuel 0")
                    val (definition, to) = boost("$fuel 1")
                    definition to Map3d(to.xAxis, to.yAxis, Array(from.zAxis.size) { from.zAxis[it].copyOf() })
                })
                waitUntil(timeoutMillis = 10_000) {
                    listOf("Gasoline", "Ethanol").all { boost("$it 1").second == boost("$it 0").second }
                }
                waitForIdle()
                val cell = "plsol-ds1-ratio-cell-2-4"
                onNodeWithTag(cell).performScrollTo()
                onNodeWithTag(cell).performClick()
                waitForIdle()
                onNodeWithTag(cell).performClick()
                waitForIdle()
                onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cell))).performTextReplacement("2.4")

                click("plsol-switch-1")

                onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cell))).assertDoesNotExist()
                // And what was typed belongs to the switch it was typed on.
                assertTrue(text(cell) != "2.4", "Map switch 1 shows ${text(cell)}")
                click("plsol-switch-0")
                assertEquals("2.4", text(cell))
            }
        }
    }

    /**
     * A logger file of full-pedal and part-pedal rows: (rpm, pedal %, pvdg1_w mbar, map switch or none). The manifold
     * pressure psrg_w reads 40 mbar under it, behind the throttle, where the limit does not act.
     */
    private fun wotLog(
        dir: File,
        name: String,
        switched: Boolean,
        vararg rows: List<Int>,
        manifold: Boolean = true,
    ) = File(dir, name).apply {
        val channels = "TIME,nmot_w,wped_w,wdkba,rl_w,pu_w," + (if (manifold) "psrg_w," else "") + "pvdg1_w"
        writeText(
            (listOf("; MxT Logger Export", channels + if (switched) ",mapswitch" else "") +
                rows.mapIndexed { i, row ->
                    "${i * 0.1},${row[0]},${row[1]},${row[1]},120,990," + (if (manifold) "${row[2] - 40}," else "") +
                        "${row[2]}" + if (switched) ",${row[3]}" else ""
                }).joinToString("\n") + "\n"
        )
    }

    private fun SkikoComposeUiTest.limitSeries(): List<ChartSeries> {
        waitForIdle()
        return onNode(
            SemanticsMatcher.keyIsDefined(ChartSeriesKey) and hasAnyAncestor(hasTestTag("plsol-limit-chart")),
            useUnmergedTree = true,
        ).fetchSemanticsNode().config[ChartSeriesKey]
    }

    private fun SkikoComposeUiTest.loggedPoints() =
        limitSeries().singleOrNull { it.name == "Logged (WOT)" }?.points?.sortedBy { it.first }

    private fun SkikoComposeUiTest.awaitLogged(expected: List<Pair<Double, Double>>?) {
        runCatching { waitUntil(timeoutMillis = 10_000) { loggedPoints() == expected } }
        assertEquals(expected, loggedPoints())
    }

    @Test
    @RequiresPrivateTestData
    fun `the limit chart shows the logged full-pedal points of the shown map switch, and new logs replace them`(
        @TempDir dir: File
    ) = onDs1({ emptyList() }) { _, vm, _ ->
        val first = wotLog(
            dir, "switched.csv", switched = true,
            listOf(3000, 100, 2100, 0), listOf(4000, 100, 2250, 0), listOf(5000, 100, 2400, 3),
            listOf(3500, 40, 1500, 0),
        )
        vm.loadLogFiles(listOf(first), "switched")
        awaitLogged(listOf(3000.0 to 2100.0, 4000.0 to 2250.0))
        onNodeWithTag("plsol-load-chart").assertDoesNotExist()

        click("plsol-switch-3")
        awaitLogged(listOf(5000.0 to 2400.0))

        // A log without the map switch counts for every switch.
        vm.loadLogFiles(listOf(wotLog(dir, "plain.csv", switched = false, listOf(2500, 100, 1900))), "plain")
        awaitLogged(listOf(2500.0 to 1900.0))

        vm.loadLogFiles(listOf(wotLog(dir, "cruise.csv", switched = false, listOf(2500, 30, 1100))), "cruise")
        awaitLogged(null)
    }

    @Test
    @RequiresPrivateTestData
    fun `a log the load curve cannot use still shows its full-pedal points on the limit chart`(
        @TempDir dir: File
    ) = onDs1({ emptyList() }) { _, vm, _ ->
        fun message(tag: String) = onNodeWithTag(tag, useUnmergedTree = true)
        // No pressure behind the throttle, which the load curve needs and the limit chart does not.
        val partial = wotLog(dir, "no-manifold.csv", switched = false, listOf(3000, 100, 2100), manifold = false)

        vm.loadLogFiles(listOf(partial), "partial")
        awaitLogged(listOf(3000.0 to 2100.0))
        message("plsol-log-problem").assertTextContains("no-manifold.csv", substring = true)

        val complete = wotLog(dir, "complete.csv", switched = false, listOf(4000, 100, 2250))
        vm.loadLogFiles(listOf(partial, complete), "both")
        awaitLogged(listOf(3000.0 to 2100.0, 4000.0 to 2250.0))
        onNodeWithText("Skipped 1 incomplete log(s): no-manifold.csv", substring = true).assertExists()
    }

    /** A log that is listed and has a size, and throws when it is opened: nothing is at its path. */
    private class UnreadableLog(dir: File) : File(dir, "unreadable.csv") {
        override fun isFile() = true
        override fun length() = 1L
    }

    /** [wotLog] without the manifold pressure beside an [UnreadableLog]: the load curve can use neither. */
    private fun PlsolViewModel.loadPartialAndUnreadable(dir: File) = loadLogFiles(
        listOf(wotLog(dir, "no-manifold.csv", switched = false, listOf(3000, 100, 2100), manifold = false), UnreadableLog(dir)),
        "both"
    )

    @Test
    @RequiresPrivateTestData
    fun `a log that cannot be opened does not take another log's full-pedal points off the limit chart`(
        @TempDir dir: File
    ) = onDs1({ emptyList() }) { _, vm, _ ->
        vm.loadPartialAndUnreadable(dir)
        awaitLogged(listOf(3000.0 to 2100.0))
    }

    @Test
    @RequiresPrivateTestData
    fun `beside a log that cannot be opened the page still names what is wrong with each log`(
        @TempDir dir: File
    ) = onDs1({ emptyList() }) { _, vm, _ ->
        vm.loadPartialAndUnreadable(dir)
        waitUntil(timeoutMillis = 10_000) { vm.uiState.value.logProblem != null }
        waitForIdle()
        val problem = onNodeWithTag("plsol-log-problem", useUnmergedTree = true)
        problem.assertTextContains("no-manifold.csv", substring = true)
        problem.assertTextContains("unreadable.csv", substring = true)
    }

    @Test
    @RequiresPrivateTestData
    fun `a log that cannot be opened before a readable log still leaves the later log's full-pedal points and skipped note`(
        @TempDir dir: File
    ) = onDs1({ emptyList() }) { _, vm, _ ->
        val complete = wotLog(dir, "later-complete.csv", switched = false, listOf(4200, 100, 2350))
        vm.loadLogFiles(listOf(UnreadableLog(dir), complete), "ordered")
        awaitLogged(listOf(4200.0 to 2350.0))
        onNodeWithText("Skipped 1 incomplete log(s): unreadable.csv", substring = true).assertExists()
    }

    @Test
    @RequiresPrivateTestData
    fun `a logged row on the requested boost lies on the request line in airflow and power too`(@TempDir dir: File) =
        onDs1({ emptyList() }) { _, vm, _ ->
            // The limit's highest engine speed row is 5000 rpm, so a boost of 2600 is what it asks for there.
            typeBoost("2600")
            vm.loadLogFiles(listOf(wotLog(dir, "on-target.csv", switched = false, listOf(5000, 100, 2600))), "on-target")
            awaitLogged(listOf(5000.0 to 2600.0))
            vm.updateKfurl("0.1")
            vm.updatePbrints("100")
            for (pill in listOf("Airflow", "Horsepower")) {
                onNodeWithText(pill).performScrollTo().performClick()
                waitForIdle()
                val requested = limitSeries().single { it.name == "Request" }.points.toMap().getValue(5000.0)
                val (rpm, value) = assertNotNull(loggedPoints(), pill).single()
                assertEquals(5000.0, rpm)
                // Within the step the limit is stored in.
                assertEquals(requested, value, requested * 0.001, pill)
            }
        }

    /** The stock 404E on the page, with [prepare] written into its draft first. */
    private fun onDs1(
        prepare: (TestCarFixture) -> List<Pair<TableDefinition, Map3d>>,
        test: SkikoComposeUiTest.(car: TestCarFixture, vm: PlsolViewModel, draft: File) -> Unit,
    ) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        TestCarFixture.unconfined().use { car ->
            val draft = car.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true).draft!!
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                lateinit var vm: PlsolViewModel
                setContent {
                    MxTTheme(darkTheme = true) {
                        car.ProvideKoin {
                            vm = di.rememberPlsolViewModel()
                            PlsolScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                val writes = prepare(car)
                val commits = car.binWriter.commitCount.value
                if (writes.isNotEmpty()) {
                    car.binWriter.writeBatchToDraft(writes)
                    assertEquals(commits + 1, car.binWriter.commitCount.value)
                }
                car.awaitCalibrationState { state ->
                    !state.isReading && !state.isRereadPending && writes.all { (definition, map) ->
                        val read = state.tables.single { it.first.tableDescription == definition.tableDescription }
                        abs(read.second.zAxis[0][0] - map.zAxis[0][0]) < 0.05
                    }
                }
                waitForIdle()
                test(car, vm, draft.binFile)
            }
        }
    }

    /** Every cell of the Gasoline and Ethanol [symbol] maps of [mapSwitch] set to its fuel's value. */
    private fun TestCarFixture.flat(symbol: String, mapSwitch: Int, gasoline: Double, ethanol: Double = gasoline) =
        listOf("Gasoline" to gasoline, "Ethanol" to ethanol).map { (fuel, value) ->
            val (definition, map) = tables.single { it.first.tableDescription.startsWith("$symbol $fuel $mapSwitch ") }
            definition to Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { value } })
        }

    @Test
    @RequiresPrivateTestData
    fun `a boost number typed back to the file's own is written to no map switch`() =
        onDs1({ it.flat("KFVNTUXS", 0, 2.0) + it.flat("KFVNTUXS", 5, 2.4) }) { car, _, draft ->
            // 2.0 at sea level is 2026 mbar.
            assertEquals("2026", boostField())
            typeBoost("2300")
            writeButton().assertIsEnabled()
            typeBoost("2026")
            writeButton().assertIsNotEnabled()

            click("plsol-all-switches")
            writeButton().assertIsNotEnabled()

            typeBoost("2300")
            clickBandWrite("plsol-write-band")
            confirm()

            val definitions = car.tables.map { it.first }
            val written = FileInputStream(draft).use { BinParser.parseToList(it, definitions) }
            fun limit(fuel: String) =
                written.single { it.first.tableDescription.startsWith("KFVNTUXS $fuel 5 ") }.second.zAxis
            for (fuel in listOf("Gasoline", "Ethanol")) {
                assertTrue(limit(fuel).all { row -> row.all { abs(it - 2300.0 / 1013.0) < 0.001 } }, "$fuel 5")
            }
        }

    @Test
    @RequiresPrivateTestData
    fun `logs that change what a limit is lifted to while the question is open stop the write`() =
        onDs1({ it.flat("KFVNTUXS", 0, 2.0) + it.flat("KFRLXTSRN", 0, 210.0) }) { _, vm, draft ->
            val log = File.createTempFile("mxt-ds1-", ".csv").apply { deleteOnExit() }
            log.writeText(
                listOf(
                    "DS1 firmware:test,MED17",
                    "Time(s),Load(rl_w) (%),Pressure(psrg_w) (hPa),Baro(pu_w) (hPa),Throttle(wdkba) (%)," +
                        "Ve(fupsrls_w) (-),Charge temp(tans) (C),Pbrints(pbrints_w) (hPa)",
                    "0.1,150.0,1500.0,1000.0,95.0,0.2000,30.0,100.0",
                    "0.2,160.0,1580.0,1000.0,95.0,0.2000,30.0,100.0",
                ).joinToString("\n")
            )
            vm.updateKfurl("0.1")
            vm.updatePbrints("100")
            waitForIdle()
            typeBoost("2400")
            clickBandWrite("plsol-write-band")
            // (2400 - 100) * 0.1 is 230 % of load, over the 210 % the file allows.
            assertTrue("Load limit" in bandText(), bandText())
            val before = draft.readBytes()

            vm.loadLogFiles(listOf(log), "Rev. 1")
            waitUntil(timeoutMillis = 10_000) { vm.uiState.value.hasLogs }
            waitForIdle()
            confirm()

            assertContentEquals(before, draft.readBytes())
            assertTrue(vm.uiState.value.writeStatus is BinWriteStatus.Blocked, "${vm.uiState.value.writeStatus}")
        }

    @Test
    fun `a ceiling warning that appears while the question is open stops the write`() {
        TestCarFixture.unconfined().use { car ->
            val draft = car.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdf551m, openDraft = true).draft!!
            val before = draft.binFile.readBytes()
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                lateinit var vm: PlsolViewModel
                setContent {
                    MxTTheme(darkTheme = true) {
                        car.ProvideKoin {
                            vm = di.rememberPlsolViewModel()
                            PlsolScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                editCell("plsol-ldrxn-cell-0-7", "180")
                clickBandWrite("plsol-write-band")
                val asked = vm.uiState.value.request!!

                // The load typed is the same bytes at any ambient pressure; what KFLDHBN holds back is not.
                vm.updateBarometricPressure("700")
                waitForIdle()
                val now = vm.uiState.value.request!!
                assertEquals(asked.writes, now.writes)
                assertNotEquals(asked.warnings, now.warnings)
                confirm()

                assertContentEquals(before, draft.binFile.readBytes())
                assertTrue(vm.uiState.value.writeStatus is BinWriteStatus.Blocked, "${vm.uiState.value.writeStatus}")
            }
        }
    }
}
