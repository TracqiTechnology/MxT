package ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import ui.components.HowToUseLink
import ui.navigation.CalibrationTab
import ui.navigation.ToolsTab
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "How to use" replaces the instructions the screens used to carry, so every one has to lead to a section that is there. */
@OptIn(ExperimentalTestApi::class)
class HowToUseTest {

    @Test
    fun `every calibration tab of every ECU leads to its own section`() {
        var checked = 0
        for (module in EcuModules.all) for (tab in CalibrationTab.entries.filter { module.platform in it.platforms }) {
            val guide = module.workflow.calibrationGuide(tab.workflowId)
            assertTrue('#' in guide, "${module.platform} ${tab.label} has no section of its own: $guide")
            assertSection(guide, "${module.platform} ${tab.label}")
            checked++
        }
        assertEquals(41, checked, "13 tabs on ME7, 9 on MED17, 11 on MED9 and 8 on Motronic")
    }

    @Test
    fun `the Optimizer, the Simulator and every tool lead to a section`() {
        for (module in EcuModules.all) {
            assertEquals(module.workflow.capabilities.supportsOptimizer, module.workflow.optimizerGuide != null, "${module.platform}")
            module.workflow.optimizerGuide?.let { assertSection(it, "${module.platform} Optimizer") }
        }
        for (tool in ToolsTab.entries) assertSection(tool.guide, tool.label)
        assertSection("README.md#6-preview-the-draft-in-the-simulator", "Simulate")
    }

    @Test
    fun `the link opens the guide on GitHub`() = runComposeUiTest {
        val opened = mutableListOf<String>()
        setContent {
            CompositionLocalProvider(LocalUriHandler provides object : UriHandler {
                override fun openUri(uri: String) { opened += uri }
            }) { HowToUseLink("documentation/me7-calibration-guide.md#ldrpid-feed-forward-pid") }
        }
        onNodeWithTag("how-to-use").performClick()
        assertEquals(
            listOf("https://github.com/TracqiTechnology/MxT/blob/master/documentation/me7-calibration-guide.md#ldrpid-feed-forward-pid"), opened
        )
    }

    /** GitHub's anchor of a heading: lower case, punctuation dropped, every space a hyphen. */
    private fun assertSection(guide: String, what: String) {
        val file = File(guide.substringBefore('#'))
        assertTrue(file.isFile, "$what leads to $file, which is not in the repository")
        val anchors = file.readLines().filter { it.matches(Regex("#{1,6} .*")) }
            .map { line -> line.trimStart('#').trim().lowercase().filter { it.isLetterOrDigit() || it in " -_" }.replace(' ', '-') }
        assertTrue(guide.substringAfter('#') in anchors, "$what leads to $guide, and the file has no such section")
    }
}
