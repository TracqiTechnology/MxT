package replay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import domain.port.CalibrationMapSlot
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.FUEL_TRIM
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.screens.dualinjection.Med17InjectorsScreen
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimDnwaReplayTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `majority corrects the three maps and only picked switches gain the minority factor`() =
        checkWrite(majorityFactor = 1.20, minorityFactor = 1.50, expectedTableWrites = 3)

    @Test
    fun `the workflow marks Fuel Trim done when only the second fuel constants change`() =
        checkWrite(majorityFactor = 1.00, minorityFactor = 1.25, expectedTableWrites = 0)

    private fun checkWrite(majorityFactor: Double, minorityFactor: Double, expectedTableWrites: Int) {
        val xdf = PrivateTestData.file("example/med17/404H/404H_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404H/ots/ots-stage-2x-980cc.bin")
        val raw = RawXdf(xdf)
        val tables = raw.tables.filter {
            Regex("RelMCorHom[123]_MAP", RegexOption.IGNORE_CASE).containsMatchIn(it.description)
        }
        val constants = raw.tables.filter {
            Regex("""\bKRKATE(?:PFI)? Ethanol [25]\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(it.description + " " + it.title)
        }.distinctBy { it.z.address }
        assertEquals(3, tables.size)
        assertEquals(4, constants.size)
        DraftSessions.open(xdf, bin, family = EcuPlatform.MED17).use { session ->
            session.fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_DNWA.mxtprofile.json")
            session.fixture.clearMap(CalibrationMapSlot.KFMIOP)
            val before = session.bytes()
            val load = commonPoint(tables.map { it.x!!.values(before).flatten() })
            val rpm = commonPoint(tables.map { it.y!!.values(before).flatten() })
            val log = temp.resolve("dnwa-two-fuels.csv").apply {
                writeText(buildString {
                    appendLine("DS1 firmware:test,MED17")
                    appendLine(
                        "Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%),STFT(frm_w) (-),LTFT(fra_w) (-)," +
                            "Fuel blend(blendfuel) (%),Map switch(mapswitch) (-)",
                    )
                    repeat(100) { appendLine("${it / 10.0},$rpm,$load,$majorityFactor,1.0,0,1") }
                    repeat(24) { appendLine("${20 + it / 10.0},$rpm,$load,$minorityFactor,1.0,100,2") }
                    repeat(24) { appendLine("${30 + it / 10.0},$rpm,$load,$minorityFactor,1.0,100,5") }
                    repeat(16) { appendLine("${40 + it / 10.0},$rpm,$load,1.10,1.0,100,9") }
                })
            }
            CarLogs.open(listOf(log), fixture = session.fixture)
            val injectors = mutableStateOf(false)
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent {
                    session.fixture.ProvideKoin {
                        if (injectors.value) Med17InjectorsScreen() else FuelTrimScreen()
                    }
                }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
                pickFuelTrimSwitches(setOf(2, 5))
                assertTrue(textOfTag("fuel-trim-base-refused") == null, "Fuel Trim should accept these logs")
                writeFuelTrim(expectedTableWrites + constants.size)
                session.awaitShownMatchesDisk()
                runOnIdle { injectors.value = true }
                awaitTag("med17-trim-factor-e100", 120_000) { it.contains("1.25") }
            }

            val after = session.bytes()
            val unchanged = after.copyOf()
            fun checkWord(axis: RawXdf.Axis, row: Int, col: Int, factor: Double) {
                val size = axis.bits / 8
                val cell = axis.address!! + size * if (axis.byColumn) col * axis.rows + row else row * axis.cols + col
                val beforeWord = axis.raw(before, row, col)
                val afterWord = axis.raw(after, row, col)
                if (factor == 1.0) assertEquals(beforeWord, afterWord)
                else assertTrue(abs(afterWord - beforeWord * factor) <= 1.0)
                before.copyInto(unchanged, cell, cell, cell + size)
            }
            for (table in tables) {
                val r = table.y!!.values(before).flatten().indexOf(rpm)
                val c = table.x!!.values(before).flatten().indexOf(load)
                checkWord(table.z, r, c, majorityFactor)
            }
            // Gasoline weighs 100 rows even though switch 1 was not picked. The two inputs each
            // leave the 48 chosen ethanol rows needing 1.25 times what the maps already give.
            constants.forEach { checkWord(it.z, 0, 0, 1.25) }
            assertContentEquals(before, unchanged, "every other switch and map keeps its bytes")

            val car = requireNotNull(session.fixture.openCar)
            val (scope, _) = MxTKoin.openCarScope(session.fixture.koin, CarContext.forCar(car))
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                val status = runBlocking { withTimeout(60_000) { flow.state.first { it.settled }.status(FUEL_TRIM) } }
                assertEquals(StepStatus.DONE, status, "the completed Fuel Trim write is recognized")
            } finally {
                scope.close()
            }
        }
    }

    private fun commonPoint(axes: List<List<Double>>): Double =
        axes.map { it.toSet() }.reduce(Set<Double>::intersect).sorted().let { it[it.size / 2] }
}
