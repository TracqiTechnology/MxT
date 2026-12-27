package ui

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * Issue #449 guard: every UI call to `writeToDraft(...)` or `writeBatchToDraft(...)`
 * must explicitly pass `asked =` so no screen or ViewModel silently writes to whatever
 * draft happens to be open at confirmation time.
 */
class WriteAskedTargetGuardTest {

    private val uiRoot = File("src/main/kotlin/ui")
    private val callPattern = Regex("""\b(?:writeToDraft|writeBatchToDraft)\s*\(""")

    @Test
    fun `every UI call to writeToDraft or writeBatchToDraft passes asked`() {
        assertTrue(uiRoot.isDirectory, "UI source directory not found: ${uiRoot.absolutePath}")
        val violations = mutableListOf<String>()

        uiRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val raw = file.readText()
                val stripped = stripComments(raw)
                for (match in callPattern.findAll(stripped)) {
                    val openParen = match.range.last
                    val closeParen = findMatchingParen(stripped, openParen)
                    val args = if (closeParen > openParen) {
                        stripped.substring(openParen + 1, closeParen)
                    } else {
                        ""
                    }
                    if (!Regex("""\basked\s*=""").containsMatchIn(args)) {
                        val line = raw.substring(0, match.range.first).count { it == '\n' } + 1
                        violations += "${file.path}:$line -> ${match.value.trim()}... missing `asked =`"
                    }
                }
            }

        assertTrue(
            violations.isEmpty(),
            "UI calls to writeToDraft/writeBatchToDraft must pass `asked =` (#449):\n" +
                violations.joinToString("\n")
        )
    }

    /** Replace comments with spaces of equal length so line numbers and indices stay aligned. */
    private fun stripComments(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        var inString = false
        while (i < src.length) {
            val c = src[i]
            val next = src.getOrNull(i + 1)
            if (inString) {
                out.append(c)
                if (c == '\\' && next != null) {
                    out.append(next)
                    i += 2
                    continue
                }
                if (c == '"') inString = false
                i++
            } else if (c == '"') {
                inString = true
                out.append(c)
                i++
            } else if (c == '/' && next == '/') {
                while (i < src.length && src[i] != '\n') {
                    out.append(' ')
                    i++
                }
            } else if (c == '/' && next == '*') {
                out.append("  ")
                i += 2
                while (i < src.length) {
                    if (src[i] == '*' && src.getOrNull(i + 1) == '/') {
                        out.append("  ")
                        i += 2
                        break
                    }
                    out.append(if (src[i] == '\n') '\n' else ' ')
                    i++
                }
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun findMatchingParen(src: String, openIndex: Int): Int {
        var depth = 0
        var inString = false
        var i = openIndex
        while (i < src.length) {
            val c = src[i]
            if (inString) {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }
}
