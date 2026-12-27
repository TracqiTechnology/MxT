package architecture

import data.preferences.AppUiPreferences
import data.preferences.PickerIds
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.InMemoryPreferencesFactory

class FeatureMaturityTest {
    @Test
    fun `desktop UI has no Alpha or Beta feature labels`() {
        val roots = listOf(
            "src/main/kotlin",
            "core/src/main/kotlin",
            "ecu-me7/src/main/kotlin",
            "ecu-med17/src/main/kotlin",
            "ecu-med9/src/main/kotlin",
            "ecu-motronic/src/main/kotlin",
        )
        val sources = roots.flatMap { path ->
            val root = File(path)
            assertTrue(root.isDirectory, "Kotlin source root is missing: $path")
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
                .also { assertTrue(it.isNotEmpty(), "No Kotlin sources in $path") }
        }

        val stringLiteral = Regex(""""(?:\\.|[^"\\])*"""")
        // A maturity word can stand alone or qualify another label. Hyphenated
        // step names and version suffixes, such as Alpha-N and 2.1.7-beta, are legitimate.
        val maturityWord = Regex("""(?<![\w.-])(?:alpha|beta)(?![\w-]|\.\d)""", RegexOption.IGNORE_CASE)
        val violations = sources.flatMap { source ->
            source.readLines().mapIndexedNotNull { index, line ->
                val code = line.trimStart()
                val isComment = code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")
                if (!isComment && stringLiteral.findAll(code).any { maturityWord.containsMatchIn(it.value) }) {
                    "${source.path}:${index + 1}: ${line.trim()}"
                } else {
                    null
                }
            }
        }

        assertTrue(violations.isEmpty(), violations.joinToString("\n", "Feature maturity labels:\n"))
    }

    @Test
    fun `startup does not gate the main window on the retired feature disclaimer`() {
        val startup = File("src/main/kotlin/Main.kt").readText()
        val retiredGate = Regex("""\b(?:disclaimerAccepted|AlphaBetaDisclaimer)\b""")

        assertTrue(
            !retiredGate.containsMatchIn(startup),
            "Startup must reach the main window regardless of the stored feature disclaimer value",
        )
    }

    @Test
    fun `legacy disclaimer entries coexist with EULA and chooser preferences`() {
        val key = "alpha_beta_disclaimer_accepted"
        for (accepted in listOf(false, true)) {
            val root = InMemoryPreferencesFactory().userRoot()
            val current = root.node("com/tracqi/mxt/ui")
            val legacy = root.node("data/preferences")
            val legacyDisclaimer = legacy.node("disclaimer")
            current.putBoolean(key, accepted)
            legacyDisclaimer.putBoolean(key, accepted)
            legacy.node("eula").putBoolean("eula_accepted", true)
            legacy.node("filechooser").put("last_directory", "previous-bin-folder")

            val preferences = AppUiPreferences(node = current, legacyRoot = legacy)
            assertTrue(preferences.eulaAccepted)
            assertEquals("previous-bin-folder", preferences.lastDirectory(PickerIds.BIN))
            preferences.setLastDirectory(PickerIds.XDF, "current-definition-folder")

            val reopened = AppUiPreferences(node = current, legacyRoot = null)
            assertTrue(reopened.eulaAccepted)
            assertEquals("current-definition-folder", reopened.lastDirectory(PickerIds.XDF))
            assertEquals(accepted.toString(), current.get(key, null))
            assertEquals(accepted.toString(), legacyDisclaimer.get(key, null))
        }
    }
}
