package ui.screens.plsol

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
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
            assertContentEquals(byteArrayOf(0x9E.toByte(), 0x17), bytes.copyOfRange(0x1DD44, 0x1DD46))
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

            click("plsol-reset")
            assertEquals("139", text("plsol-ldrxn-cell-0-7"))
            assertContentEquals(before, draft.readBytes())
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
    fun `a DS1 boost limit is written to the picked map switch, then to all ten`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
        fun ratios(bin: File, fuel: String, switch: Int) = FileInputStream(bin).use { BinParser.parseToList(it, definitions) }
            .single { it.first.tableDescription.startsWith("KFVNTUXS $fuel $switch ") }.second.zAxis

        onBoostRequest(EcuPlatform.MED17, stock, xdf) { draft ->
            click("plsol-switch-3")
            // The third engine speed, at the page's 1013 mbar of ambient pressure.
            editCell("plsol-ds1-boost-cell-0-2", "2400")
            clickBandWrite("plsol-write-band")
            confirm()

            for (fuel in listOf("Gasoline", "Ethanol")) {
                val written = ratios(draft, fuel, 3)
                val before = ratios(stock, fuel, 3)
                assertTrue(written[2].all { kotlin.math.abs(it - 2400.0 / 1013.0) < 0.001 }, "$fuel 3")
                assertTrue(
                    written.indices.all { r -> r == 2 || written[r].contentEquals(before[r]) },
                    "$fuel 3 keeps its other engine speeds"
                )
                assertTrue(ratios(stock, fuel, 2).contentDeepEquals(ratios(draft, fuel, 2)), "$fuel 2 is left alone")
            }

            click("plsol-all-switches")
            editCell("plsol-ds1-boost-cell-0-2", "2350")
            clickBandWrite("plsol-write-band")
            confirm()

            for (fuel in listOf("Gasoline", "Ethanol")) for (switch in 0..9) {
                assertTrue(
                    ratios(draft, fuel, switch).any { row -> row.all { kotlin.math.abs(it - 2350.0 / 1013.0) < 0.001 } },
                    "$fuel $switch"
                )
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `a DS1 request above the ceiling raises it, says so, and keeps a ceiling typed back`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        onBoostRequest(EcuPlatform.MED17, stock, xdf) { _ ->
            onNodeWithTag("plsol-ds1-ceiling").performScrollTo()
            val held = onNodeWithTag("plsol-ds1-ceiling").fieldText()
            onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()
            editCell("plsol-ds1-boost-cell-0-3", (held.toInt() + 200).toString())

            assertTrue("rises from $held" in bandText())
            assertTrue(onNodeWithTag("plsol-ds1-ceiling").fieldText().toInt() >= held.toInt() + 200)

            onNodeWithTag("plsol-ds1-ceiling").performScrollTo()
            onNodeWithTag("plsol-ds1-ceiling").performTextReplacement("")
            assertEquals("", onNodeWithTag("plsol-ds1-ceiling").fieldText(), "it can be retyped")
            onNodeWithTag("plsol-ds1-ceiling").performTextReplacement(held)
            waitForIdle()

            assertTrue("rises from" !in bandText())
            assertTrue("caps the" in bandText())
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `a DS1 cell typed as gasoline shows it is written to ethanol and leaves gasoline's bytes`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }
        fun tables(bin: File) = FileInputStream(bin).use { BinParser.parseToList(it, definitions) }
        fun table(bin: File, description: String) =
            tables(bin).single { it.first.tableDescription.startsWith(description) }

        // The two fuels of this file ask for the same, so ethanol is first set 10 % lower.
        val differing = File.createTempFile("mxt-fuels-", ".bin").apply { deleteOnExit() }
        stock.copyTo(differing, overwrite = true)
        BinWriter.writeBatch(differing, listOf("KFVNTUXS Ethanol 0 ", "KFRLXTSRN Ethanol 0 ").map { name ->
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
            onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()
            retype("plsol-ds1-boost-cell-0-3", text("plsol-ds1-boost-cell-0-3"))
            onNodeWithTag("plsol-ds1-load-root").performScrollTo()
            retype("plsol-ds1-load-cell-3-5", text("plsol-ds1-load-cell-3-5"))
            clickBandWrite("plsol-write-band")
            confirm()

            for (name in listOf("KFVNTUXS", "KFRLXTSRN")) {
                assertTrue(
                    bytes(draft, "$name Gasoline 0 ").contentEquals(bytes(differing, "$name Gasoline 0 ")),
                    "$name Gasoline keeps its bytes"
                )
                assertTrue(
                    !bytes(draft, "$name Ethanol 0 ").contentEquals(bytes(differing, "$name Ethanol 0 ")),
                    "$name Ethanol takes the typed cell"
                )
            }

            // A new value goes to both fuels.
            onNodeWithTag("plsol-ds1-load-root").performScrollTo()
            editCell("plsol-ds1-load-cell-3-6", "250")
            clickBandWrite("plsol-write-band")
            confirm()

            for (fuel in listOf("Gasoline", "Ethanol")) {
                val load = table(draft, "KFRLXTSRN $fuel 0 ").second.zAxis[3][6]
                assertTrue(kotlin.math.abs(load - 250.0) < 0.05, "$fuel takes the typed load")
            }
        }
    }

    @Test
    fun `a ceiling the definition lacks says so and opens Setup`() {
        val without = File.createTempFile("mxt-no-kfldhbn-", ".xdf").apply { deleteOnExit() }
        without.writeText(
            xdf551m.readText(Charsets.ISO_8859_1).replace("<title>KFLDHBN", "<title>GONE"), Charsets.ISO_8859_1
        )
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = without, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                var opened = 0
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen(onOpenSetup = { opened++ }) } } }
                waitForIdle()

                click("plsol-plate-open-setup")

                assertEquals(1, opened)
            }
        }
    }

    @Test
    fun `a knock limit the definition lacks says so and opens Setup`() {
        val without = File.createTempFile("mxt-no-ldrxnzk-", ".xdf").apply { deleteOnExit() }
        without.writeText(
            xdf551m.readText(Charsets.ISO_8859_1).replace("<title>LDRXNZK", "<title>GONE"), Charsets.ISO_8859_1
        )
        TestCarFixture.unconfined().use { car ->
            car.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = without, openDraft = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                var opened = 0
                setContent { MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen(onOpenSetup = { opened++ }) } } }
                waitForIdle()

                onNodeWithText("LDRXNZK is not in this definition").assertExists()
                click("plsol-plate-open-setup")

                assertEquals(1, opened)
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
                lateinit var vm: PlsolViewModel
                var opened = 0
                setContent {
                    MxTTheme(darkTheme = true) {
                        car.ProvideKoin {
                            vm = di.rememberPlsolViewModel()
                            PlsolScreen(viewModel = vm, onOpenPressureSensors = { opened++ })
                        }
                    }
                }
                // 2100 is the most these sensors read, so 2000 is the most a requested boost may be.
                car.binWriter.writeBatchToDraft(car.tables.sensorsReadingTo2100())
                waitUntil(timeoutMillis = 10_000) { car.tables.sensorsReadTo2100() }
                vm.updateBarometricPressure("1000")
                waitForIdle()
                onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()

                // The stock file asks for more than that in some cell, and that alone says nothing.
                val shown = (0..31).map { "plsol-ds1-boost-cell-0-$it" }
                    .filter { onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }
                    .map { text(it).toDouble() }
                assertTrue(shown.any { it > 2000.0 })
                assertNoSensorWarning()

                val column = shown.indexOfFirst { it != 2000.0 }
                val cell = "plsol-ds1-boost-cell-0-$column"
                val z = car.tables.single { it.first.tableDescription.startsWith("KFVNTUXS Gasoline 0 ") }.first.zAxis
                val step = car.binWriter.decodeRaw(z, 1) - car.binWriter.decodeRaw(z, 0)
                assertEquals(2.0, car.binWriter.storedValue(z, 2.0))

                editCell(cell, "2000")
                writeButton().assertIsEnabled()
                assertNoSensorWarning()

                editCell(cell, ((2.0 + step) * 1000.0).toString())
                onNodeWithText("above the 2000 mbar sensor limit", substring = true).assertExists()
                writeButton().assertIsEnabled()
                click("plsol-open-pressure-sensors")
                assertEquals(1, opened)

                // A reading with a fraction: the warning's two numbers must not round into each other.
                car.binWriter.writeBatchToDraft(listOf("PVDMX", "PSRMX").map { symbol ->
                    car.tables.sensorScalar(symbol).first to
                        Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(2099.8)))
                })
                waitUntil(timeoutMillis = 10_000) {
                    listOf("PVDMX", "PSRMX").all { car.tables.sensorScalar(it).second.zAxis[0][0] in 2099.5..2099.81 }
                }
                onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()
                editCell(cell, "2000.0")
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
                setContent {
                    MxTTheme(darkTheme = true) { car.ProvideKoin { PlsolScreen(onOpenPressureSensors = {}) } }
                }
                waitForIdle()
                onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()

                editCell("plsol-ds1-boost-cell-0-3", "2900")

                writeButton().assertIsEnabled()
                assertNoSensorWarning()
            }
        }
    }

    private fun SkikoComposeUiTest.assertNoSensorWarning() {
        onNodeWithText("sensor limit", substring = true).assertDoesNotExist()
        onNodeWithTag("plsol-open-pressure-sensors").assertDoesNotExist()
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
                val cell = "plsol-ds1-boost-cell-0-2"
                onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()
                val fileShown = text(cell)
                editCell(cell, "2400")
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

                assertEquals(fileShown, text(cell))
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
                val cell = "plsol-ds1-boost-cell-0-2"
                onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()
                onNodeWithTag(cell).performClick()
                waitForIdle()
                onNodeWithTag(cell).performClick()
                waitForIdle()
                onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cell))).performTextReplacement("2400")

                click("plsol-switch-1")

                onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cell))).assertDoesNotExist()
                // And what was typed belongs to the switch it was typed on.
                assertTrue(text(cell) != "2400", "Map switch 1 shows ${text(cell)}")
                click("plsol-switch-0")
                assertEquals("2400", text(cell))
            }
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
                car.binWriter.writeBatchToDraft(writes)
                assertEquals(commits + 1, car.binWriter.commitCount.value)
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
    fun `a boost row typed back to the file's value is written to no map switch`() =
        onDs1({ it.flat("KFVNTUXS", 0, 2.0) + it.flat("KFVNTUXS", 5, 2.4) }) { car, vm, draft ->
            vm.updateBarometricPressure("1000")
            waitForIdle()
            onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()
            editCell("plsol-ds1-boost-cell-0-2", "2300")
            writeButton().assertIsEnabled()
            editCell("plsol-ds1-boost-cell-0-2", "2000")
            writeButton().assertIsNotEnabled()
            // Another ambient pressure does not bring the reverted row back.
            vm.updateBarometricPressure("960")
            waitForIdle()
            writeButton().assertIsNotEnabled()
            vm.updateBarometricPressure("1000")
            waitForIdle()

            click("plsol-all-switches")
            writeButton().assertIsNotEnabled()

            onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()
            editCell("plsol-ds1-boost-cell-0-3", "2300")
            clickBandWrite("plsol-write-band")
            confirm()

            val definitions = car.tables.map { it.first }
            val written = FileInputStream(draft).use { BinParser.parseToList(it, definitions) }
            fun row(fuel: String, row: Int) =
                written.single { it.first.tableDescription.startsWith("KFVNTUXS $fuel 5 ") }.second.zAxis[row]
            for (fuel in listOf("Gasoline", "Ethanol")) {
                assertTrue(row(fuel, 2).all { abs(it - 2.4) < 0.001 }, "$fuel 5 keeps the reverted engine speed")
                assertTrue(row(fuel, 3).all { abs(it - 2.3) < 0.001 }, "$fuel 5 takes the changed one")
            }
        }

    @Test
    @RequiresPrivateTestData
    fun `logs that add a load limit warning while the question is open stop the write`() =
        onDs1({ it.flat("KFRLXTSRN", 0, 210.0) }) { _, vm, draft ->
            val log = File.createTempFile("mxt-ds1-", ".csv").apply { deleteOnExit() }
            log.writeText(
                listOf(
                    "DS1 firmware:test,MED17",
                    "Time(s),Load(rl_w) (%),Pressure(psrg_w) (hPa),Baro(pu_w) (hPa),Throttle(wdkba) (%)," +
                        "Ve(fupsrls_w) (-),Charge temp(tans) (C),Pbrints(pbrints_w) (hPa)",
                    "0.1,150.0,1500.0,1000.0,95.0,0.1000,30.0,100.0",
                    "0.2,160.0,1580.0,1000.0,95.0,0.1000,30.0,100.0",
                ).joinToString("\n")
            )
            vm.updateBarometricPressure("1000")
            waitForIdle()
            onNodeWithTag("plsol-ds1-boost-scroll").performScrollTo()
            editCell("plsol-ds1-boost-cell-0-2", "2400")
            clickBandWrite("plsol-write-band")
            assertTrue("load limit is below" !in text("plsol-confirm-message"), text("plsol-confirm-message"))
            val before = draft.readBytes()

            vm.loadLogFiles(listOf(log), "Rev. 1")
            waitUntil(timeoutMillis = 10_000) { vm.uiState.value.hasLogs }
            waitForIdle()
            assertTrue("load limit is below" in bandText(), bandText())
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

    @Test
    @RequiresPrivateTestData
    fun `where both fuels allow the same load each still marks its own capping cells`() =
        onDs1({ it.flat("KFVNTUXS", 0, 1.5, 3.0) + it.flat("KFRLXTSRN", 0, 250.0) }) { _, vm, _ ->
            // Gasoline takes (1500 - 100) * 0.1 = 140 % of load, under the 250 % limit; ethanol 290 %, over it.
            vm.updateBarometricPressure("1000")
            vm.updateKfurl("0.1")
            vm.updatePbrints("100")
            waitForIdle()
            // The pixel just inside a cell's left edge is its fill, clear of the number.
            fun fill(table: String): Color {
                // The table scrolls the page; a cell alone would only scroll inside its own table.
                onNodeWithTag("$table-root").performScrollTo()
                waitForIdle()
                val cell = onNodeWithTag("$table-cell-0-0").fetchSemanticsNode().boundsInRoot
                val band = onNodeWithTag("plsol-write-band").fetchSemanticsNode().boundsInRoot
                assertTrue(cell.height > 0 && cell.bottom < band.top, "$table is above the band: $cell, $band")
                return onRoot().captureToImage().toPixelMap()[cell.left.toInt() + 4, cell.center.y.toInt()]
            }

            val gasoline = fill("plsol-ds1-load")
            val ethanol = fill("plsol-ds1-load-ethanol")
            // A capping cell is warm, the others are the table's violet.
            assertTrue(gasoline.blue > gasoline.red, "gasoline caps nothing: $gasoline")
            assertTrue(ethanol.red > ethanol.blue, "ethanol caps: $ethanol")
        }
}
