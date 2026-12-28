package ui.screens.configuration

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** Setup -> Log Headers: a tooltip names the channel MxT looks for, not one that reads like it. */
@OptIn(ExperimentalTestApi::class)
class LogHeaderTooltipTest {

    /** The column the app looks for, and the other channels its tooltip may name beside it. */
    private class Row(val column: String, val alsoNamed: Set<String> = emptySet(), val namesColumn: Boolean = true)

    private val rows = mapOf(
        Header.START_TIME_HEADER to Row("start_time", namesColumn = false),
        Header.TIME_STAMP_COLUMN_HEADER to Row("TIME", namesColumn = false),
        Header.RPM_COLUMN_HEADER to Row("nmot"),
        Header.STFT_COLUMN_HEADER to Row("fr_w"),
        Header.LTFT_COLUMN_HEADER to Row("fra_w"),
        Header.MAF_VOLTAGE_HEADER to Row("uhfm_w"),
        Header.MAF_GRAMS_PER_SECOND_HEADER to Row("mshfm_w"),
        Header.THROTTLE_PLATE_ANGLE_HEADER to Row("wdkba"),
        Header.LAMBDA_CONTROL_ACTIVE_HEADER to Row("B_lr"),
        Header.REQUESTED_LAMBDA_HEADER to Row("lamsbg_w"),
        Header.FUEL_INJECTOR_ON_TIME_HEADER to Row("ti_b1"),
        Header.ENGINE_LOAD_HEADER to Row("rl_w"),
        Header.WASTEGATE_DUTY_CYCLE_HEADER to Row("ldtvm"),
        Header.BAROMETRIC_PRESSURE_HEADER to Row("pus_w"),
        Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to Row("pvdks_w"),
        Header.SELECTED_GEAR_HEADER to Row("gangi", namesColumn = false),
        Header.WIDE_BAND_O2_HEADER to Row("lamsoni_w", namesColumn = false),
        Header.REQUESTED_PRESSURE_HEADER to Row("pssol_w"),
        Header.REQUESTED_LOAD_HEADER to Row("rlsol_w"),
        Header.ACTUAL_LOAD_HEADER to Row("rl"),
        Header.THROTTLE_MODEL_AIRFLOW_HEADER to Row("msdk_w", setOf("mshfm_w")),
        Header.INTAKE_TEMPERATURE_HEADER to Row("tans"),
        Header.REQUESTED_PRESSURE_MAX_HEADER to Row("pvdxs_w"),
        Header.RELATIVE_REQUESTED_PRESSURE_HEADER to Row("plsolr_w", setOf("pssol_w", "pus_w")),
        Header.RELATIVE_FUEL_MASS_HEADER to Row("rk_w", setOf("rka_w")),
        Header.ADDITIVE_ADAPTATION_HEADER to Row("rka_w", setOf("rk_w", "lamsbg_w")),
        Header.CANISTER_PURGE_ACTIVE_HEADER to Row("B_te"),
        Header.FULL_LOAD_ENRICHMENT_HEADER to Row("B_vl"),
        Header.CATALYST_HEATING_HEADER to Row("B_kh"),
        Header.TRANSIENT_COMPENSATION_HEADER to Row("rkukg_w"),
        Header.FUEL_CUT_ACTIVE_HEADER to Row("B_sa"),
        Header.INTAKE_CAM_ANGLE_HEADER to Row("wnwsrm_w", setOf("wnwi_w")),
    )

    /** ME7 variables: the names with an underscore, and the ones without that a log column can be. */
    private val channel = Regex("""\b(?:[A-Za-z]+_[A-Za-z0-9_]+|nmot|wdkba|ldtvm|rl|gangi|tans)\b""")

    @Test
    fun `every log header tooltip names the column MxT looks for`() =
        runDesktopComposeUiTest(width = 1440, height = 6000) {
            TestCarFixture.unconfined().use { fixture ->
                val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin"))
                fixture.openCar(
                    family = EcuPlatform.ME7, bin = bin, xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
                )
                setContent { MxTTheme { fixture.ProvideKoin { ConfigurationScreen(NavigationState()) } } }
                waitForIdle()
                onNodeWithText("Log Headers").performScrollTo().performClick()
                waitForIdle()

                assertEquals(Header.entries.toSet(), rows.keys)
                val named = Header.entries.associateWith { header ->
                    assertEquals(rows.getValue(header).column, header.defaultHeader, header.name)
                    channel.findAll(tooltipOf(header.title)).map { it.value }.toSet()
                }
                val wrong = Header.entries.mapNotNull { header ->
                    val row = rows.getValue(header)
                    val names = named.getValue(header)
                    val expected = if (row.namesColumn) setOf(row.column) else emptySet()
                    "${header.title} names $names, MxT reads ${row.column}"
                        .takeUnless { names.containsAll(expected) && (expected + row.alsoNamed).containsAll(names) }
                }
                assertEquals(emptyList(), wrong)
            }
        }

    /** The text of the tooltip behind the info mark of the row [title], which closes the one opened before. */
    private fun ComposeUiTest.tooltipOf(title: String): String {
        fun texts() = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
        onNodeWithContentDescription("$title info", useUnmergedTree = true).performScrollTo()
            .performTouchInput { longClick() }
        waitForIdle()
        val body = texts().filter { "column header" in it || "MAF mass airflow" in it }
        assertEquals(1, body.size, "one open tooltip for $title: $body")
        return body.single()
    }
}
