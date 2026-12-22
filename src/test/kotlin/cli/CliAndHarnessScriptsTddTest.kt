package cli

import agent.MxTAgentEngine
import agent.MxTMcpServer
import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Red-before-green TDD coverage for:
 * - #375: CLI help, MCP `mxt_project.draft_path` schema, and `bin/mxt-mcp` describe `ProjectStore.appDataDir()`
 *   rather than the retired `~/.mxt` directory.
 * - #377: `bin/mxtcli` and `bin/mxt-mcp` quote arguments containing spaces, single quotes, and JSON payloads
 *   for Gradle's `--args` splitter without splitting on `printf %q` backslash escapes.
 * - #376: `bin/me7-tune-analyze`, `bin/me7-tune-copilot`, and `bin/me7-bin-write --apply-optimizer` use
 *   current `MxTCli` commands and JSON `suggested_values` matrices end-to-end on real ME7 fixtures.
 */
class CliAndHarnessScriptsTddTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun javaExecutable(): String {
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val exe = File(System.getProperty("java.home"), "bin/java" + if (isWin) ".exe" else "")
        return exe.absolutePath
    }

    private fun pythonExecutable(): String {
        val candidates = if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
            listOf("python", "python3")
        } else {
            listOf("python3", "python")
        }
        for (candidate in candidates) {
            val ok = runCatching {
                val p = ProcessBuilder(candidate, "--version").redirectErrorStream(true).start()
                p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)
            if (ok) return candidate
        }
        error("No working python3/python executable found on PATH")
    }

    /**
     * Parses a Gradle `JavaExec --args` string using Gradle/Ant `Commandline.translateCommandline` rules:
     * unquoted whitespace splits tokens; `'...'` and `"..."` are literal spans (backslashes are NOT escape
     * characters!) and adjacent spans concatenate into a single token (e.g. `'Bob'"'"'s S4'` -> `Bob's S4`).
     */
    private fun parseGradleArgsString(raw: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var inToken = false
        for (c in raw) {
            when {
                quote != null -> {
                    if (c == quote) {
                        quote = null
                    } else {
                        current.append(c)
                    }
                }
                c == '\'' || c == '"' -> {
                    quote = c
                    inToken = true
                }
                c.isWhitespace() -> {
                    if (inToken) {
                        result += current.toString()
                        current.setLength(0)
                        inToken = false
                    }
                }
                else -> {
                    current.append(c)
                    inToken = true
                }
            }
        }
        if (inToken) {
            result += current.toString()
        }
        return result
    }

    private fun captureCli(engine: MxTAgentEngine? = null, vararg args: String): String {
        val prev = System.out
        val buf = ByteArrayOutputStream()
        System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
        try {
            runCli(args.toList().toTypedArray(), engine)
        } finally {
            System.setOut(prev)
        }
        return buf.toString(StandardCharsets.UTF_8).trim()
    }

    @Test
    fun `issue 375 - CLI help, MCP schema, and bin mxt-mcp replace stale tilde-mxt store path`(@TempDir dir: File) {
        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            val helpOut = captureCli(engine, "help")
            assertFalse("~/.mxt" in helpOut, "MxTCli help must not advertise retired ~/.mxt store path:\n$helpOut")
            assertTrue(
                ProjectStore.appDataDir().path in helpOut,
                "MxTCli help must show ProjectStore.appDataDir() (${ProjectStore.appDataDir().path}):\n$helpOut"
            )

            val server = MxTMcpServer(engine)
            val listResp = ByteArrayOutputStream()
            val listReq = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""" + "\n"
            server.serve(
                listReq.byteInputStream(StandardCharsets.UTF_8),
                PrintStream(listResp, true, StandardCharsets.UTF_8),
            )
            val parsed = json.parseToJsonElement(listResp.toString(StandardCharsets.UTF_8).trim()).jsonObject
            val tools = parsed["result"]!!.jsonObject["tools"]!!.jsonArray
            val projectTool = tools.first { it.jsonObject["name"]!!.jsonPrimitive.content == "mxt_project" }.jsonObject
            val draftPathDesc = projectTool["inputSchema"]!!.jsonObject["properties"]!!
                .jsonObject["draft_path"]!!.jsonObject["description"]!!.jsonPrimitive.content
            assertFalse("~/.mxt" in draftPathDesc, "MCP mxt_project.draft_path description must not say ~/.mxt: $draftPathDesc")
            assertTrue("project store" in draftPathDesc.lowercase(), "Expected project store mention in draft_path description: $draftPathDesc")

            val mcpWrapper = File("bin/mxt-mcp").readText()
            assertFalse("~/.mxt" in mcpWrapper, "bin/mxt-mcp must not mention retired ~/.mxt:\n$mcpWrapper")
        } finally {
            engine.close()
        }
    }

    @Test
    fun `space-separated --afr and --gas-density flags propagate E85 stoichiometry and wideband AFR file path`(@TempDir dir: File) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "551m.xdf"))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "551m.bin"))
        val me7Log = File("example/me7/logs/me7/log_typical_20180722_131032.csv").copyTo(File(dir, "me7.csv"))
        val afrLog = File("example/me7/logs/ziet/zeitronix.csv").copyTo(File(dir, "afr.csv"))

        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            val loaded = json.parseToJsonElement(
                captureCli(engine, "load-ecu", xdf.absolutePath, bin.absolutePath, "--draft", "--json")
            ).jsonObject
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean)

            // Hand-derived E85 KRKTE: 50.2624 * (2.671 / 6) / (550 * 0.785 * 9.8 * 0.00068 * 100 / 60 ...):
            // KrkteCalculator: airMassPerStrokeG = 1.2929 * (2.671 / 6) = 0.575556 g;
            // stoichFuelMassG = 0.575556 / 9.8 = 0.058730 g; injectorFlowGPerMs = (550 * 0.785) / 60000 = 0.00719583 g/ms;
            // krkte = (0.058730 / 0.00719583) / (100 * 1.05) -> ~0.0777–0.0816 ms/% (vs gasoline 14.7 ~0.053 ms/%).
            val krkteOut = captureCli(
                engine,
                "calibrate-me7", "krkte",
                "--displacement", "2671",
                "--cylinders", "6",
                "--injector", "550",
                "--afr", "9.8",
                "--gas-density", "0.785",
                "--dry-run",
                "--json",
            )
            val krkteRes = json.parseToJsonElement(krkteOut).jsonObject
            assertTrue(krkteRes["ok"]!!.jsonPrimitive.boolean, "calibrate-me7 krkte failed: $krkteOut")
            assertEquals(9.8, krkteRes["stoich_afr"]!!.jsonPrimitive.content.toDouble(), 1e-3, "Space-separated --afr 9.8 must not be swallowed as boolean true: $krkteOut")
            val calcKrkte = krkteRes["calculated_krkte"]!!.jsonPrimitive.content.toDouble()
            assertTrue(calcKrkte > 0.075, "E85 --afr 9.8 --gas-density 0.785 KRKTE must be ~0.0816 (not ~0.053 gasoline fallback), got $calcKrkte")

            // logs load <me7.csv> --afr <afr.csv> must pass wideband AFR path via afr_path, not boolean true.
            val logsOut = captureCli(engine, "logs", "load", me7Log.absolutePath, "--afr", afrLog.absolutePath, "--json")
            val logsRes = json.parseToJsonElement(logsOut).jsonObject
            assertTrue(logsRes["ok"]!!.jsonPrimitive.boolean, "logs load --afr failed: $logsOut")
            assertEquals(1, logsRes["ecu_logs_loaded"]?.jsonPrimitive?.int ?: 0, "Expected 1 ECU log loaded: $logsOut")
            assertEquals(1, logsRes["afr_logs_loaded"]?.jsonPrimitive?.int ?: 0, "Expected 1 AFR file loaded via --afr <path>: $logsOut")
        } finally {
            engine.close()
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `issue 377 - bin mxtcli and bin mxt-mcp preserve spaces and single quotes for Gradle --args`(@TempDir dir: File) {
        val capturedArgsFile = File(dir, "captured_gradle_args.txt")
        val fakeGradlew = File(dir, "fake-gradlew.sh").apply {
            writeText(
                """
                #!/usr/bin/env bash
                set -euo pipefail
                for arg in "$@"; do
                    case "${'$'}arg" in
                        --args=*)
                            printf '%s' "${'$'}{arg#--args=}" > "${capturedArgsFile.absolutePath}"
                            ;;
                    esac
                done
                """.trimIndent()
            )
            setExecutable(true)
        }

        val storeWithSpaces = File(dir, "My Store Dir")
        val seededStore = ProjectStore(storeWithSpaces)
        val customer = seededStore.addCustomer("Bob Trango")
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "def.xdf"))
        val car = seededStore.createCar(
            customerId = customer.id,
            name = "Bob's B5 S4",
            family = EcuPlatform.ME7,
            stockBin = bin,
            definitions = CarDefinitions(xdf = xdf.absolutePath),
            profileName = null,
            partNumber = null,
        )

        val proc = ProcessBuilder(
            "bash",
            File("bin/mxtcli").absolutePath,
            "--store=${storeWithSpaces.absolutePath}",
            "project",
            "open_car",
            "--car_name",
            "Bob's B5 S4",
            "--json",
        ).apply {
            environment()["MXT_GRADLEW"] = fakeGradlew.absolutePath
            redirectErrorStream(true)
        }.start()
        val wrapperOut = proc.inputStream.bufferedReader().readText()
        assertTrue(proc.waitFor(15, TimeUnit.SECONDS), "bin/mxtcli timed out: $wrapperOut")
        assertEquals(0, proc.exitValue(), "bin/mxtcli exited non-zero: $wrapperOut")
        assertTrue(capturedArgsFile.isFile, "bin/mxtcli must invoke gradlew with --args=...")

        val gradleTokens = parseGradleArgsString(capturedArgsFile.readText())
        assertEquals(
            listOf(
                "--store=${storeWithSpaces.absolutePath}",
                "project",
                "open_car",
                "--car_name",
                "Bob's B5 S4",
                "--json",
            ),
            gradleTokens,
            "Gradle --args splitter must receive intact arguments with spaces and apostrophes"
        )

        // Feed the exact Gradle-split tokens into runCli to verify end-to-end opening of "Bob's B5 S4".
        val cliOut = captureCli(null, *gradleTokens.toTypedArray())
        val opened = json.parseToJsonElement(cliOut).jsonObject
        assertTrue(opened["ok"]!!.jsonPrimitive.boolean, "runCli failed on Gradle-split tokens: $cliOut")
        assertEquals(car.id, opened["car_id"]!!.jsonPrimitive.content)

        // Verify bin/mxt-mcp uses the same Gradle-safe quoting for --store paths with spaces.
        capturedArgsFile.delete()
        val mcpProc = ProcessBuilder(
            "bash",
            File("bin/mxt-mcp").absolutePath,
            "--store=${storeWithSpaces.absolutePath}",
        ).apply {
            environment()["MXT_GRADLEW"] = fakeGradlew.absolutePath
            redirectErrorStream(true)
        }.start()
        assertTrue(mcpProc.waitFor(15, TimeUnit.SECONDS))
        assertEquals(0, mcpProc.exitValue())
        assertEquals(
            listOf("--store=${storeWithSpaces.absolutePath}"),
            parseGradleArgsString(capturedArgsFile.readText()),
            "bin/mxt-mcp must preserve spaces in --store path for Gradle --args"
        )
    }

    @Test
    fun `issue 376 - me7-tune-copilot and me7-bin-write run end-to-end against current MxTCli and apply optimizer suggestions`(
        @TempDir dir: File,
    ) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "551m.xdf"))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "551m.bin"))
        val logsDir = File(dir, "logs").apply { mkdirs() }
        File("example/me7/logs/me7/log_typical_20180722_131032.csv").copyTo(File(logsDir, "wot1.csv"))
        File("example/me7/logs/me7/log_typical_20200825_141742.csv").copyTo(File(logsDir, "wot2.csv"))

        val storeDir = File(dir, "isolated-store")
        val dbDir = File(dir, "copilot-db")
        val outBin = File(dir, "tuned_out.bin")
        val py = pythonExecutable()
        val javaBin = javaExecutable()
        val cp = System.getProperty("java.class.path")

        fun runCopilot(vararg subArgs: String): Pair<Int, String> {
            val p = ProcessBuilder(listOf(py, File("bin/me7-tune-copilot").absolutePath) + subArgs.toList()).apply {
                environment()["MXT_JAVA_BIN"] = javaBin
                environment()["MXT_CLI_CLASSPATH"] = cp
                environment()["MXT_STORE_DIR"] = storeDir.absolutePath
                // Simulate Windows cp1252 pipe default on every OS so UTF-8 stdout reconfiguration is always exercised.
                environment()["PYTHONIOENCODING"] = "cp1252"
                redirectErrorStream(true)
            }.start()
            val out = p.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            assertTrue(p.waitFor(120, TimeUnit.SECONDS), "me7-tune-copilot timed out:\n$out")
            return p.exitValue() to out
        }

        // 1) analyze --format json must return valid optimizer, limits, and session JSON (not fail on retired commands).
        val (analyzeCode, analyzeOut) = runCopilot(
            "--db-dir", dbDir.absolutePath,
            "--format", "json",
            "analyze",
            "--xdf", xdf.absolutePath,
            "--bin", bin.absolutePath,
            "--logs", logsDir.absolutePath,
        )
        assertEquals(0, analyzeCode, "me7-tune-copilot analyze failed:\n$analyzeOut")
        val jsonStart = analyzeOut.indexOf("\n{\n").takeIf { it >= 0 }?.plus(1) ?: analyzeOut.indexOf('{')
        assertTrue(jsonStart >= 0, "Expected JSON block in me7-tune-copilot analyze output:\n$analyzeOut")
        val analyzeJson = json.parseToJsonElement(analyzeOut.substring(jsonStart).trim()).jsonObject
        val optObj = assertNotNull(analyzeJson["optimizer"]?.jsonObject, "Missing optimizer section:\n$analyzeOut")
        assertTrue((optObj["wot_samples"]?.jsonPrimitive?.int ?: 0) > 0, "Expected WOT samples > 0 in optimizer:\n$optObj")
        val limitsObj = assertNotNull(analyzeJson["limits"]?.jsonObject, "Missing limits section:\n$analyzeOut")
        assertTrue("mechanical_limits" in limitsObj, "Expected mechanical_limits in limits output:\n$limitsObj")
        val sessionObj = assertNotNull(analyzeJson["session"]?.jsonObject, "Missing session status section:\n$analyzeOut")
        assertTrue((sessionObj["maps_loaded"]?.jsonPrimitive?.int ?: 0) > 50, "Expected maps_loaded > 50 in session:\n$sessionObj")

        // 2) apply must write KFLDRL/KFLDIMX suggestions from AgentOptimizerRunner.suggested_values via me7-bin-write.
        val (applyCode, applyOut) = runCopilot(
            "--db-dir", dbDir.absolutePath,
            "apply",
            "--xdf", xdf.absolutePath,
            "--bin", bin.absolutePath,
            "--logs", logsDir.absolutePath,
            "--out", outBin.absolutePath,
        )
        assertEquals(0, applyCode, "me7-tune-copilot apply failed:\n$applyOut")
        assertFalse("Could not parse KFLDRL" in applyOut, "me7-bin-write failed to parse KFLDRL from optimizer output:\n$applyOut")
        assertTrue(outBin.isFile && outBin.length() == bin.length(), "Expected written output BIN at ${outBin.absolutePath}:\n$applyOut")
        assertFalse(
            bin.readBytes().contentEquals(outBin.readBytes()),
            "me7-tune-copilot apply must modify KFLDRL/KFLDIMX bytes in output BIN:\n$applyOut"
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `issue 376 - me7-tune-analyze --help exits 0 and full CLI pipeline produces non-error phase reports`(
        @TempDir dir: File,
    ) {
        val helpProc = ProcessBuilder("bash", File("bin/me7-tune-analyze").absolutePath, "--help")
            .redirectErrorStream(true)
            .start()
        val helpOut = helpProc.inputStream.bufferedReader().readText()
        assertTrue(helpProc.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, helpProc.exitValue(), "me7-tune-analyze --help must exit 0:\n$helpOut")
        assertFalse("~/Dropbox/S4/" in helpOut, "me7-tune-analyze --help must not print obsolete personal Dropbox paths:\n$helpOut")

        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "551m.xdf"))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "551m.bin"))
        val logsDir = File(dir, "logs").apply { mkdirs() }
        File("example/me7/logs/me7/log_typical_20180722_131032.csv").copyTo(File(logsDir, "log1.csv"))
        val outDir = File(dir, "analysis-out")

        val runProc = ProcessBuilder(
            "bash",
            File("bin/me7-tune-analyze").absolutePath,
            "--xdf", xdf.absolutePath,
            "--bin", bin.absolutePath,
            "--logs", logsDir.absolutePath,
            "--output", outDir.absolutePath,
            "--skip-ecuxplot",
            "--skip-knock",
        ).apply {
            environment()["MXT_JAVA_BIN"] = javaExecutable()
            environment()["MXT_CLI_CLASSPATH"] = System.getProperty("java.class.path")
            environment()["MXT_STORE_DIR"] = File(dir, "analyze-store").absolutePath
            redirectErrorStream(true)
        }.start()
        val runOut = runProc.inputStream.bufferedReader().readText()
        assertTrue(runProc.waitFor(120, TimeUnit.SECONDS), "me7-tune-analyze timed out:\n$runOut")
        assertEquals(0, runProc.exitValue(), "me7-tune-analyze exited non-zero:\n$runOut")

        val reportSubdir = outDir.listFiles()?.firstOrNull { it.isDirectory }
        assertNotNull(reportSubdir, "Expected timestamped report subdirectory in $outDir:\n$runOut")
        for (phaseFile in listOf("phase1_ecu.txt", "phase2_optimizer.txt", "phase3_krkte.txt", "phase4_mlhfm.txt", "phase5_limits.txt")) {
            val f = File(reportSubdir, phaseFile)
            assertTrue(f.isFile && f.length() > 20, "Missing or empty $phaseFile")
            val text = f.readText()
            assertFalse("unknown_command" in text, "$phaseFile called a retired CLI command:\n$text")
            assertFalse("Unknown command" in text, "$phaseFile called a retired CLI command:\n$text")
        }
        val exportedKfmiop = File(reportSubdir, "KFMIOP.csv")
        assertTrue(exportedKfmiop.isFile && exportedKfmiop.length() > 50, "Phase 1 must export KFMIOP.csv via export map_csv")
    }
}
