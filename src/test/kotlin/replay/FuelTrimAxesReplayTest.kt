package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.FUEL_TRIM
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Tag
import replay.ComposeInteractions.editCell
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.components.MapCellDashedKey
import ui.screens.fueltrim.FuelTrimScreen
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimAxesReplayTest {
    @Test
    fun `Max Load proposes a writable axis before logs and every copy follows a typed top`() {
        val xdf = FuelTrimW3.file(FuelTrimW3.XDF)
        val bin = FuelTrimW3.file(FuelTrimW3.bins.first())
        val raw = RawXdf(xdf)
        val trim = raw.tables.filter { Regex("RelMCorHom[123]_MAP", RegexOption.IGNORE_CASE).containsMatchIn(it.description) }
        assertEquals(63, trim.size)

        DraftSessions.open(xdf, bin, family = EcuPlatform.MED17).use { session ->
            FuelTrimW3.applyProfile()
            val stock = session.bytes()
            val active = session.fixture.findMap(domain.port.CalibrationMapSlot.KFMIOP)!!.first
            val torque = raw.tables.single { it.z.address == active.zAxis.address }
            val maxLoad = torque.otherAxis(stock).values(stock).flatten().last() /
                torque.z.values(stock).flatten().max() * 100
            val loadAxes = trim.map { it.x!! }.distinctBy { it.address }
            val typedRow = loadAxes.first().values(stock).flatten()
            val sharedStorages = loadAxes.filter { it.values(stock).flatten() == typedRow }
            assertTrue(sharedStorages.size > 1, "several physical axes open on the same editable row")
            assertTrue(loadAxes.all { it.values(stock).flatten().last() < maxLoad })
            val car = requireNotNull(session.fixture.openCar)
            val (scope, _) = MxTKoin.openCarScope(session.fixture.koin, CarContext.forCar(car))
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                val status = runBlocking { withTimeout(60_000) { flow.state.first { it.settled }.status(FUEL_TRIM) } }
                assertEquals(StepStatus.READY, status, "the workflow detects the default axis proposal without logs")
                assertContentEquals(stock, session.bytes(), "checking the proposal does not write the file")
            } finally {
                scope.close()
            }

            runReplayUiTest(size = Size(1440f, 1300f), testTimeout = 10.minutes) {
                setContent { session.fixture.ProvideKoin { FuelTrimScreen() } }
                awaitFuelTrimWrite()
                val lastColumn = loadAxes.first().cols - 1
                val extrapolated = onNodeWithTag("fuel-trim-grid-cell-0-$lastColumn")
                val dashed = SemanticsMatcher.expectValue(MapCellDashedKey, true)
                extrapolated.assert(dashed)
                showView("change")
                extrapolated.assert(dashed)
                showView("parent")
                extrapolated.assert(SemanticsMatcher.keyNotDefined(MapCellDashedKey))
                showView("draft")
                pickFuelTrimSwitches(setOf(2, 5))
                // Raise the last breakpoint on the first displayed row above the automatic proposal.
                val top = maxLoad + 5.0
                val cell = "fuel-trim-axis-load-cell-0-$lastColumn"
                onNodeWithTag(cell).performScrollTo()
                editCell(cell, top.toString())
                awaitFuelTrimWrite()
                val button = onNode(fuelTrimWriteButton())
                button.performClick()
                awaitTag("fuel-trim-bulk-status", 120_000) { it.startsWith("✓") }
                session.awaitShownMatchesDisk()
                waitUntil(timeoutMillis = 120_000) { !isFuelTrimWriteEnabled() }
                assertFalse(isFuelTrimWriteEnabled(), "the reread has reached Max Load")
            }

            val after = session.bytes()
            loadAxes.forEach { axis ->
                val prior = axis.values(stock).flatten()
                val next = axis.values(after).flatten()
                assertTrue(prior.last() in next)
                assertTrue(next.last() + 1e-9 >= maxLoad)
            }
            for (axis in sharedStorages) {
                assertEquals(maxLoad + 5.0, axis.values(after).flatten().last(), axis.oneCount(stock),
                    "the typed top reaches the axis at 0x${axis.address?.toString(16)}")
            }
            for (table in trim) {
                val prior = table.x!!.values(stock).flatten()
                val next = table.x.values(after).flatten()
                for ((c, point) in next.withIndex()) {
                    val old = prior.indexOf(point)
                    if (old < 0) continue
                    for (r in 0 until table.z.rows) {
                        assertEquals(table.z.raw(stock, r, old), table.z.raw(after, r, c), "kept breakpoint")
                    }
                }
            }
            val moved = loadAxes.map { it.address }.toSet()
            val allowed = (loadAxes.mapNotNull { it.bytes } +
                raw.tables.filter { it.x?.address in moved || it.y?.address in moved }.mapNotNull { it.z.bytes })
            val restored = after.copyOf()
            allowed.forEach { range -> stock.copyInto(restored, range.first, range.first, range.last + 1) }
            assertContentEquals(stock, restored, "only load-axis storage and maps that read it can change")
        }
    }
}
