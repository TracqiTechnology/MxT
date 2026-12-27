package agent

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Architectural guardrails for `src/main/kotlin/agent/` and `src/main/kotlin/cli/`:
 * - Zero global singletons (`CurrentProject`, global `Drafts`, `data.preferences.*`)
 * - Zero direct `BinWriter.writeBatch` / `BinWriter.checkBatch` (route via `BinWriteGateway`)
 * - Zero file-level mutable `var`s in `MxTCli.kt`
 * - Zero hardcoded `EcuPlatform` branches in calibrators (route via `EcuModules`)
 */
class AgentArchitectureGuardTest {

    private val bannedAgentAndCliPatterns = listOf(
        Regex("""\bCurrentProject\b""") to "Use instance-scoped engine.store / engine.activeCarId instead of global CurrentProject",
        Regex("""\bimport\s+data\.project\.draft\.Drafts\b""") to "Use instance-scoped engine.draftService instead of global Drafts",
        Regex("""\bDrafts\s*\.""") to "Use instance-scoped engine.draftService instead of global Drafts",
        Regex("""\bdata\.preferences\.""") to "Agent and CLI must not read or mutate OS java.util.prefs singletons",
        Regex("""\bBinWriter\.(writeBatch|checkBatch|write|decodeRaw|encodableRange|fixMed17ChecksumFile|storedValue|changedCellCount)\b""") to "Route binary reads/checks/writes/checksums through engine.binWriteGateway",
        Regex("""\bFiles\.copy\b""") to "Use ProjectStore.copyVerified or DraftService instead of Files.copy (Rule W1)",
    )

    private fun stripComments(source: String): String =
        source
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .replace(Regex("""//[^\n]*"""), "")

    @Test
    fun `agent and cli packages have zero global singleton or direct BinWriter calls`() {
        val roots = listOf(File("src/main/kotlin/agent"), File("src/main/kotlin/cli"))
        val violations = mutableListOf<String>()

        for (root in roots) {
            assertTrue(root.isDirectory, "Expected directory ${root.path}")
            for (file in root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }) {
                val text = stripComments(file.readText())
                for ((pattern, reason) in bannedAgentAndCliPatterns) {
                    val m = pattern.find(text)
                    if (m != null) {
                        violations += "${file.path}: matched '${m.value}' — $reason"
                    }
                }
            }
        }

        assertTrue(
            violations.isEmpty(),
            "Agent/CLI architecture violations found:\n" + violations.joinToString("\n")
        )
    }

    @Test
    fun `MxTCli has zero file-level mutable state`() {
        val cliFile = File("src/main/kotlin/cli/MxTCli.kt")
        assertTrue(cliFile.isFile, "Expected ${cliFile.path}")
        val fileLevelVar = Regex("""(?m)^(?:private\s+|internal\s+)?var\s+\w+""")
        val matches = fileLevelVar.findAll(cliFile.readText()).map { it.value }.toList()
        assertTrue(
            matches.isEmpty(),
            "MxTCli.kt must keep all state inside CliContext; found file-level vars: $matches"
        )
    }

    @Test
    fun `agent calibrators never branch on EcuPlatform`() {
        val calibratorFiles = listOf(
            "src/main/kotlin/agent/MxTAgentCalibrators.kt",
            "src/main/kotlin/agent/AgentSharedCalibrators.kt",
            "src/main/kotlin/agent/AgentMe7Calibrators.kt",
            "src/main/kotlin/agent/AgentMed17Calibrators.kt",
            "src/main/kotlin/agent/AgentOptimizerRunner.kt",
        )
        val branchPattern = Regex(
            """(==|!=|in\s+setOf\([^)]*)\s*(?:data\.model\.)?EcuPlatform\.(ME7|MED17|MED9|MOTRONIC)|(?:data\.model\.)?EcuPlatform\.(ME7|MED17|MED9|MOTRONIC)\s*->"""
        )
        val violations = mutableListOf<String>()
        for (path in calibratorFiles) {
            val f = File(path)
            assertTrue(f.isFile, "Expected $path")
            val m = branchPattern.find(f.readText())
            if (m != null) violations += "$path matched '${m.value}'"
        }
        assertTrue(
            violations.isEmpty(),
            "Hardcoded EcuPlatform branches found in agent calibrators:\n" + violations.joinToString("\n")
        )
    }
}
