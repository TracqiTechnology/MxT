package ui.screens.configuration

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.TextLayoutResult
import data.model.EcuPlatform
import domain.session.Med17MadeUpCar
import domain.session.med17DnwaDefinition
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.navigation.CarSection
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #701: "Maps in the definition" shows every symbol whole, in one column as wide as the widest one. */
@OptIn(ExperimentalTestApi::class)
class SetupSymbolColumnTest {

    private class Symbol(val text: String, val width: Int, val layout: TextLayoutResult)

    @Test
    fun `the made-up MED17 car's symbols are whole and the titles line up`() =
        withSetup(EcuPlatform.MED17, { root -> Med17MadeUpCar(File(root, "made-up")).let { it.bin to it.xdf } }) {
            val symbols = symbols()
            assertTrue(symbols.any { it.text == "InjSys_facPrtnPfiGdiHomNrmWrm_GM" })
            assertWhole(symbols)
            val width = symbols.map { it.width }.distinct().single()
            assertTrue(width in 137..240, "$width")

            // A missing map's title starts after its dot, so only rows with a map are compared.
            val missing = symbolsOf("config-map-row-name-").filter { it.text() == "Not found" }.map { it.id }.toSet()
            val starts = symbolsOf("config-map-row-name-").filter { it.id !in missing }.map { it.positionInRoot.x }
            assertTrue(starts.size > 10)
            assertEquals(1, starts.distinct().size, "${starts.distinct()}")
        }

    @Test
    fun `a symbol wider than 240 dp wraps`() {
        val long = "TrqMod_agOptGDI_MadeUpToBeWiderThanTheColumn_GM"
        withSetup(EcuPlatform.MED17, { root ->
            val (bin, xdf) = med17DnwaDefinition(File(root, "dnwa").apply { mkdirs() })
            // Setup takes this row's symbol from the definition's description.
            xdf.writeText(xdf.readText().replace("TrqMod_agOptGDI_GM", long))
            bin to xdf
        }) {
            val symbols = symbols()
            assertWhole(symbols)
            assertEquals(listOf(240), symbols.map { it.width }.distinct())
            assertTrue(symbols.single { it.text == long }.layout.lineCount > 1)
            assertEquals(1, symbols.single { it.text == "TrqMod_agOptGDIPFI_GM" }.layout.lineCount)
        }
    }

    @Test
    fun `ME7's column stays 136 dp`() =
        withSetup(EcuPlatform.ME7, { root ->
            File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(root, "stock.bin")) to
                File("example/me7/xdf/8D0907551M-20190711.xdf")
        }) {
            val symbols = symbols()
            assertWhole(symbols)
            assertEquals(listOf(136), symbols.map { it.width }.distinct())
        }

    private fun assertWhole(symbols: List<Symbol>) {
        val cut = symbols.filter { symbol ->
            symbol.layout.hasVisualOverflow || (0 until symbol.layout.lineCount).any(symbol.layout::isLineEllipsized)
        }
        assertEquals(emptyList(), cut.map { it.text })
    }

    private fun SemanticsNodeInteractionsProvider.symbolsOf(prefix: String): List<SemanticsNode> = onAllNodes(
        SemanticsMatcher(prefix) { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true },
        useUnmergedTree = true,
    ).fetchSemanticsNodes()

    private fun SemanticsNode.text() = config[SemanticsProperties.Text].joinToString("") { it.text }

    private fun SemanticsNodeInteractionsProvider.symbols(): List<Symbol> =
        symbolsOf("config-map-row-symbol-").map { node ->
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            Symbol(node.text(), node.size.width, layouts.single())
        }.also { assertTrue(it.isNotEmpty()) }

    private fun withSetup(
        family: EcuPlatform,
        files: (File) -> Pair<File, File>,
        check: SemanticsNodeInteractionsProvider.() -> Unit,
    ) = runDesktopComposeUiTest(width = 1440, height = 12000) {
        TestCarFixture.unconfined().use { fixture ->
            val (bin, xdf) = files(fixture.root)
            fixture.openCar(family = family, bin = bin, xdf = xdf)
            val nav = NavigationState().also { it.navigateToCar(CarSection.Setup) }
            setContent { fixture.ProvideKoin { MxTTheme { MxTApp(nav) } } }
            // The rows without a picker arrive with the BIN check.
            waitUntil(timeoutMillis = 30_000) {
                onAllNodes(hasText("read and written back", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            check()
        }
    }
}
