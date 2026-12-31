package ui.screens.logger

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import replay.FakeFileChooser
import replay.LoggerInteractions.textsUnderTag
import replay.ReplayTestBase
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import replay.setContentWithChooser
import replay.typeInto
import support.runReplayUiTest
import data.project.CarContext
import ui.navigation.LocalCarContext
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The Logger's Variables tab: what it lists for the canonical 551M `.ecu`/`.cfg` pair, and what it offers without one. */
@OptIn(ExperimentalTestApi::class)
class LoggerVariablesTest : ReplayTestBase() {

    private val ecu = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.ecu")
    private val cfg = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.cfg")
    private val out = Files.createTempDirectory("mxt-variables-").toFile()

    @AfterTest
    fun cleanUp() { out.deleteRecursively() }

    private fun SkikoComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.awaitTag(tag: String, text: String) {
        waitUntil(timeoutMillis = 30_000) { textUnderTag(tag) == text }
        assertEquals(text, textUnderTag(tag), tag)
    }

    private fun variables(
        family: EcuPlatform = EcuPlatform.ME7,
        chooser: FakeFileChooser = FakeFileChooser(),
        test: SkikoComposeUiTest.() -> Unit,
    ) = runReplayUiTest(size = Size(1500f, 3000f), testTimeout = 5.minutes) {
        setContentWithChooser(chooser) {
            CompositionLocalProvider(LocalCarContext provides CarContext.forPlatform(family, null)) { LoggerScreen(family) }
        }
        press("logger-edit-signals")
        test()
    }

    private fun SkikoComposeUiTest.chooseCfg(path: String) {
        press("logger-tab-connection")
        typeInto(".cfg File", path)
        press("logger-tab-variables")
    }

    @Test
    fun `the chosen ecu lists its variables, the cfg ticks what is logged, and Save cfg writes the ticked ones`() {
        val saved = File(out, "mine.cfg")
        val chooser = FakeFileChooser(openAnswers = listOf(ecu.absoluteFile), saveAnswers = listOf(saved))
        variables(chooser = chooser) {
            press("logger-ecu-choose")
            awaitTag("logger-variables-count", "70 variables · 0 logged")
            onNodeWithTag("logger-save-cfg").assertIsNotEnabled()
            chooseCfg(cfg.absolutePath)
            awaitTag("logger-variables-count", "70 variables · 44 logged")

            press("logger-clear-all")
            awaitTag("logger-variables-count", "70 variables · 0 logged")

            typeInto("Filter variables", "dwkrz")
            (0..5).forEach { assertTrue(tagExists("logger-variable-dwkrz_$it"), "dwkrz_$it is listed") }
            assertTrue(!tagExists("logger-variable-nmot"), "the filter hides what does not match")
            assertEquals(
                listOf("dwkrz_0", "IgnitionRetardCyl1", "0x380C2B", "1"),
                textsUnderTag("logger-variable-dwkrz_0").take(4),
            )
            press("logger-variable-dwkrz_0")
            press("logger-variable-dwkrz_5")
            onNodeWithTag("logger-variable-dwkrz_0").assertIsOn()
            onNodeWithTag("logger-variable-dwkrz_1").assertIsOff()
            awaitTag("logger-variables-count", "70 variables · 2 logged")

            press("logger-save-cfg")
            waitUntil(timeoutMillis = 30_000) { saved.isFile && saved.readText().contains("dwkrz_5") }
            val names = saved.readLines().dropWhile { it.trim() != "[LogVariables]" }.drop(1)
                .filter { it.isNotBlank() && !it.startsWith(";") }.map { it.trim().split(Regex("[\\s;]"))[0] }
            assertEquals(setOf("dwkrz_0", "dwkrz_5"), names.toSet())
            assertEquals("8D0907551M-0002-5120-16bit-kfzw_custom.cfg", chooser.saveSuggestions.single())
        }
    }

    @Test
    fun `a car with the MAF step selects the variables open loop reads`() {
        val car = data.project.Car("me7", "owner", "S4", EcuPlatform.ME7, createdAt = "2026-12-01T00:00:00Z")
        // Open loop's own columns: the measured air mass, the requested lambda and the injector on time.
        val openLoop = setOf("mshfm_w", "lamsbg_w", "ti_b1")
        val available = listOf("nmot", "wdkba", "fr_w", "fra_w", "uhfm_w", "B_lr", "rl_w") + openLoop

        val selected = LoggerStepVariables.forCar(car, available, domain.port.CalibrationState(), data.contract.LogHeaderConfig.DEFAULT).selected

        assertEquals(emptySet(), openLoop - selected)
    }

    @Test
    fun `a MED17 car logs the requested pressure and load for Boost Control`() {
        val car = data.project.Car("med17", "owner", "MED17", EcuPlatform.MED17, createdAt = "2026-12-01T00:00:00Z")
        // MED17's requested pressure before the throttle and requested load.
        val asked = setOf("pvds_w", "rlsol_w")

        val both = LoggerStepVariables.forCar(car, listOf("nmot_w") + asked, domain.port.CalibrationState(), data.contract.LogHeaderConfig.DEFAULT)
        assertEquals(emptySet(), asked - both.selected)

        val neither = LoggerStepVariables.forCar(car, listOf("nmot_w"), domain.port.CalibrationState(), data.contract.LogHeaderConfig.DEFAULT)
        assertTrue("Boost Control" to "pvds_w" in neither.missing, neither.missing.toString())
        assertTrue("Boost Control" to "rlsol_w" in neither.missing, neither.missing.toString())
    }

    @Test
    fun `ME7 step selection takes channel aliases and names the missing ones on their tabs`() {
        val car = data.project.Car("me7", "owner", "S4", EcuPlatform.ME7, createdAt = "2026-12-01T00:00:00Z")
        val available = listOf("nmot", "pvdks_w", "pus_w", "wdkba", "dwkrz_0", "dwkrz_1", "tmot")
        val steps = LoggerStepVariables.forCar(car, available, domain.port.CalibrationState(), data.contract.LogHeaderConfig.DEFAULT)
        assertEquals(available.toSet() - "tmot", steps.selected)
        assertTrue("Boost Control" to "ldtvm" in steps.missing)
        assertTrue(steps.missing.none { it.second == "dwkrz" })
    }

    @Test
    fun `ME7 Logger includes the Wheels & Gears speed channel`() {
        val car = data.project.Car("me7", "owner", "S4", EcuPlatform.ME7, createdAt = "2026-12-01T00:00:00Z")
        val calibration = domain.port.CalibrationState()
        val withSpeed = LoggerStepVariables.forCar(car, listOf("nmot_w", "vfil_w"), calibration, data.contract.LogHeaderConfig.DEFAULT)
        assertTrue("vfil_w" in withSpeed.selected)
        assertFalse("Wheels & Gears" to "vfzg_w" in withSpeed.missing)

        val withoutSpeed = LoggerStepVariables.forCar(car, listOf("nmot_w"), calibration, data.contract.LogHeaderConfig.DEFAULT)
        assertTrue("Wheels & Gears" to "vfzg_w" in withoutSpeed.missing)
    }

    @Test
    fun `stock MED17 step selection reports the four channels Standard UDS lacks and adds registered bank companions`() {
        val car = data.project.Car("med17", "owner", "MED17", EcuPlatform.MED17, createdAt = "2026-12-01T00:00:00Z")
        val calibration = domain.port.CalibrationState(platformPair = domain.model.platform.PlatformPair(
            domain.model.platform.CalibrationPlatform.STOCK, domain.model.platform.CalibrationPlatform.STOCK,
        ))
        val factors = listOf("fwnwe", "fwnwa", "flb_w", "Ign_bVlvLExNxtIAs")
        val uds = listOf("nmot_w", "psrg_w", "psr2_w", "stft_pct", "stft_b2_pct", "ltft_pct", "ltft_b2_pct", "tmot")
        val standard = LoggerStepVariables.forCar(car, uds, calibration, data.contract.LogHeaderConfig.DEFAULT, standardUds = true)
        assertEquals(uds.toSet() - "tmot", standard.selected)
        assertTrue(standard.needsStockRowChannels)
        assertEquals(4, standard.missing.count { it.first == "Torque & Timing" && it.second in factors })
        assertTrue(standard.missing.none { it.second in listOf("mapswitch", "ethanolpercent", "blendfuel", "blendload", "blendignition", "stft_b2_pct") })

        val ecu = LoggerStepVariables.forCar(car, factors + listOf("nmot_w", "rl_w", "frm_w", "fra_w", "longft1_w"), calibration, data.contract.LogHeaderConfig.DEFAULT)
        assertTrue(ecu.selected.containsAll(factors + listOf("frm_w", "fra_w")))
        assertTrue(ecu.missing.none { it.second in factors })
    }

    @Test
    fun `Standard UDS keeps registered alternative DIDs while an ecu picks the reader's first alias`() {
        val car = data.project.Car("med17", "owner", "MED17", EcuPlatform.MED17, createdAt = "2026-12-01T00:00:00Z")
        val calibration = domain.port.CalibrationState()
        val registered = data.logger.uds.StandardUdsDids.ALL.map { it.name }
        val standard = LoggerStepVariables.forCar(car, registered, calibration, data.contract.LogHeaderConfig.DEFAULT, standardUds = true)
        assertTrue(standard.selected.containsAll(listOf(
            "frm_w", "stft_pct", "stft_b2_pct", "fra_w", "ltft_pct", "ltft_b2_pct",
            "pu_w", "pus_w", "tans", "tanslin",
        )))
        assertFalse("tmot" in standard.selected)

        val ecu = LoggerStepVariables.forCar(car, listOf("frm_w", "stft_pct", "fra_w", "ltft_pct", "pu_w", "pus_w"), calibration, data.contract.LogHeaderConfig.DEFAULT)
        assertEquals(setOf("frm_w", "fra_w", "pu_w"), ecu.selected)
    }

    @Test
    fun `without an ecu the tab offers the family's ways to get one, and no other text`() {
        variables(EcuPlatform.ME7) {
            assertEquals("No .ecu file chosen yet", textUnderTag("logger-variables-empty"))
            assertTrue(tagExists("logger-ecu-choose") && tagExists("logger-ecu-from-a2l") && tagExists("logger-ecu-from-bin"))
            assertTrue(!tagExists("logger-variables-count"))
        }
    }

    @Test
    fun `MED9 offers both makers`() = variables(EcuPlatform.MED9) {
        assertTrue(tagExists("logger-ecu-from-a2l") && tagExists("logger-ecu-from-bin"))
    }

    @Test
    fun `Motronic offers only finding addresses in a BIN`() = variables(EcuPlatform.MOTRONIC) {
        assertTrue(tagExists("logger-ecu-from-bin"))
        assertTrue(!tagExists("logger-ecu-from-a2l"))
    }

    @Test
    fun `MED17 starts on the standard UDS channels, with no file to choose`() = variables(EcuPlatform.MED17) {
        assertTrue(!tagExists("logger-ecu-choose") && !tagExists("logger-ecu-from-a2l"))
        // Counted from data/logger/uds/StandardUdsDids.kt: its spec entries, and those marked as defaults.
        press("logger-uds-select-all")
        val all = textUnderTag("logger-uds-count")!!
        press("logger-uds-clear")
        assertEquals(all.replaceBefore(" of ", "0"), textUnderTag("logger-uds-count"))
        press("logger-uds-defaults")
        assertEquals("$STANDARD_DEFAULTS of $STANDARD_CHANNELS channels", textUnderTag("logger-uds-count"))
        assertEquals("$STANDARD_CHANNELS of $STANDARD_CHANNELS channels", all)
    }

    @Test
    fun `an ecu that cannot be read says so above the same ways to get one`() {
        variables {
            press("logger-tab-connection")
            typeInto(".ecu File", File(out, "gone.ecu").absolutePath)
            press("logger-tab-variables")
            awaitTag("logger-variables-empty", "gone.ecu could not be read")
            assertTrue(tagExists("logger-ecu-choose") && tagExists("logger-ecu-from-a2l") && tagExists("logger-ecu-from-bin"))
        }
    }

    private companion object {
        const val STANDARD_CHANNELS = 76
        const val STANDARD_DEFAULTS = 50
    }

    @Test
    fun `MED17 filters standard UDS channels by signal name alias or DID hex and defaults V8 bank-2 and temp channels`() = variables(EcuPlatform.MED17) {
        typeInto("Filter channels", "pvd2_w")
        assertTrue(tagExists("logger-variable-pvd2_w"), "pvd2_w is listed by name")
        assertTrue(!tagExists("logger-variable-nmot_w"), "non-matching channels are hidden")
        onNodeWithTag("logger-variable-pvd2_w").assertIsOn()
        assertEquals("$STANDARD_DEFAULTS of $STANDARD_CHANNELS channels", textUnderTag("logger-uds-count"))

        typeInto("Filter channels", "0x11BD")
        assertTrue(tagExists("logger-variable-toel_w"), "toel_w is found by DID hex")
        onNodeWithTag("logger-variable-toel_w").assertIsOn()

        typeInto("Filter channels", "149e")
        assertTrue(tagExists("logger-variable-tanslin"), "tanslin is found by unprefixed hex")
        onNodeWithTag("logger-variable-tanslin").assertIsOn()

        typeInto("Filter channels", "B2")
        for (bank2 in listOf("psr2_w", "pvd2_w", "prist2_w", "tavso2_w")) {
            assertTrue(tagExists("logger-variable-$bank2"), "$bank2 is listed under B2 filter")
            onNodeWithTag("logger-variable-$bank2").assertIsOn()
        }

        typeInto("Filter channels", "zzzz_no_match")
        assertEquals("No matching channels", textUnderTag("logger-uds-empty"))
    }

    @Test
    fun `MED17 offers Make from an A2L once it reads RAM addresses`() = variables(EcuPlatform.MED17) {
        press("logger-tab-connection")
        press("logger-uds-method-RAM_ADDRESS_2C")
        press("logger-tab-variables")
        assertTrue(tagExists("logger-ecu-choose") && tagExists("logger-ecu-from-a2l"))
        assertTrue(!tagExists("logger-ecu-from-bin"), "MED17 has no sniffer")
    }
}
