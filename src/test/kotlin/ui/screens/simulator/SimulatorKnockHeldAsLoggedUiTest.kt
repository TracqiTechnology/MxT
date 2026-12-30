package ui.screens.simulator

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import domain.model.simulator.checks.CheckId
import domain.model.simulator.checks.CheckLocation
import domain.model.simulator.checks.CheckResult
import domain.model.simulator.checks.ConditionCase
import domain.model.simulator.checks.ConditionChecks
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.KnockInput
import domain.model.simulator.plant.Stock551m
import support.runComposeUiTest
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SimulatorKnockHeldAsLoggedUiTest {

    private fun textOf(node: androidx.compose.ui.semantics.SemanticsNode): String {
        val parts = mutableListOf<String>()
        fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
            if (SemanticsProperties.Text in n.config) {
                parts += n.config[SemanticsProperties.Text].joinToString(" ") { it.text }
            }
            for (c in n.children) walk(c)
        }
        walk(node)
        return parts.joinToString(" ")
    }

    @Test
    fun `check chip and knock table heading show held-as-logged words for lambda, ethanol, both and neither`() {
        val baseCmp = ClosedLoopEngineSimulator.compareBins(Stock551m.plant, Stock551m.snapshot, Stock551m.snapshot)
        val reference = ConditionCase(25.0, 1013.0, 3, beyondLogs = false)
        val cases = listOf(
            emptySet<KnockInput>() to null,
            setOf(KnockInput.LAMBDA) to "Same lambda as logged",
            setOf(KnockInput.ETHANOL) to "Same ethanol as logged",
            setOf(KnockInput.LAMBDA, KnockInput.ETHANOL) to "Same lambda and ethanol as logged"
        )

        for ((held, expectedText) in cases) {
            val steps = baseCmp.candidateResult.steps.mapIndexed { idx, s ->
                if (idx == 0) s.copy(knockHeldAsLogged = held) else s.copy(knockHeldAsLogged = emptySet())
            }
            val cmp = baseCmp.copy(candidateResult = baseCmp.candidateResult.copy(steps = steps))
            val check = CheckResult(
                id = CheckId.KNOCK,
                fails = true,
                worstValue = 4.8,
                worst = reference,
                where = CheckLocation(rpm = 5000.0),
                heldAsLogged = held
            )
            val checksState = ChecksState.Done(ConditionChecks(60, listOf(check), reference))

            runComposeUiTest {
                setContent {
                    MxTTheme {
                        androidx.compose.foundation.layout.Column {
                            SimulatorChecks(checksState, opened = null, onCheck = {})
                            TimingAndKnockTab(cmp, accuracy = null)
                        }
                    }
                }
                waitForIdle()
                val chipNode = onNodeWithTag("sim-check-knock").fetchSemanticsNode()
                val chipText = textOf(chipNode)
                val chipState = chipNode.config[SemanticsProperties.StateDescription]
                val tableText = textOf(onNodeWithTag("sim-knock-table").fetchSemanticsNode())

                if (expectedText == null) {
                    assertFalse("as logged" in chipText, "unexpected text in chip: $chipText")
                    assertFalse("as logged" in chipState, "unexpected stateDescription: $chipState")
                    assertFalse("as logged" in tableText, "unexpected text in table heading: $tableText")
                } else {
                    assertTrue(expectedText in chipText, "expected '$expectedText' in chip: $chipText")
                    assertTrue(expectedText in chipState, "expected '$expectedText' in stateDescription: $chipState")
                    assertTrue(expectedText in tableText, "expected '$expectedText' in table heading: $tableText")
                }
            }
        }
    }

    @Test
    fun `passing beyond-logs knock check keeps both Beyond the logs and held-as-logged in stateDescription`() {
        val reference = ConditionCase(25.0, 1013.0, 3, beyondLogs = false)
        val beyond = ConditionCase(45.0, 1013.0, 3, beyondLogs = true)
        val check = CheckResult(
            id = CheckId.KNOCK,
            fails = false,
            worstValue = 1.5,
            worst = beyond,
            where = CheckLocation(rpm = 5000.0),
            heldAsLogged = setOf(KnockInput.LAMBDA)
        )
        runComposeUiTest {
            setContent {
                MxTTheme {
                    SimulatorChecks(ChecksState.Done(ConditionChecks(60, listOf(check), reference)), opened = null, onCheck = {})
                }
            }
            waitForIdle()
            onNodeWithTag("sim-checks-pass").performClick()
            val chipState = onNodeWithTag("sim-check-knock").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertTrue("Beyond the logs" in chipState, chipState)
            assertTrue("Same lambda as logged" in chipState, chipState)
        }
    }
}
