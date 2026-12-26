package cli

import agent.AgentJson
import agent.MxTAgentEngine
import agent.MxTMcpServer
import data.project.ProjectStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import java.util.regex.Pattern

/**
 * Thin, instance-scoped headless CLI & REPL frontend backed 100% by [MxTAgentEngine].
 *
 * Every subcommand translates CLI arguments into a structured tool call on [MxTAgentEngine.callTool],
 * keeping CLI and MCP behavior, safety guards, and JSON schemas identical with zero mutable
 * file-level state.
 *
 * Usage:
 *   ./gradlew cli                           # interactive REPL
 *   ./gradlew cli --args="status --json"    # one-shot command
 *   MxT --cli checksum verify file.bin      # packaged binary CLI
 */
class CliContext(
    val engine: MxTAgentEngine = MxTAgentEngine(),
    var outputJson: Boolean = false,
) {
    fun repl() {
        if (!outputJson) {
            println("MxT CLI — type 'help' for commands, 'quit' to exit")
            print("mxt> ")
            System.out.flush()
        }

        BufferedReader(InputStreamReader(System.`in`)).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val trimmed = line!!.trim()
                if (trimmed.isEmpty()) {
                    if (!outputJson) { print("mxt> "); System.out.flush() }
                    continue
                }
                if (trimmed == "quit" || trimmed == "exit") {
                    if (!outputJson) println("Goodbye.")
                    break
                }
                dispatch(tokenize(trimmed))
                if (!outputJson) { print("mxt> "); System.out.flush() }
            }
        }
    }

    fun dispatch(rawArgs: Array<String>) {
        if (rawArgs.isEmpty()) return
        val jsonFlag = rawArgs.any { it == "--json" }
        val filtered = rawArgs.filterNot { it == "--json" || it.startsWith("--store=") }
        if (filtered.isEmpty()) return

        val prevJson = outputJson
        if (jsonFlag) outputJson = true
        try {
            val cmd = filtered[0].lowercase(Locale.ROOT)
            val rest = filtered.drop(1)
            when (cmd) {
                "help", "-h", "--help" -> printHelp()
                "mcp" -> MxTMcpServer.runProcessStdio(engine)
                "batch" -> runBatch(rest)
                "status" -> emit("mxt_status", buildJsonObject {})
                "project" -> cmdProject(rest)
                "draft" -> cmdDraft(rest)
                "load-ecu", "load" -> cmdLoadEcu(rest)
                "inspect" -> cmdInspect(rest)
                "maps" -> cmdMapsList(rest)
                "map" -> cmdMapGet(rest)
                "logs" -> cmdLogs(rest)
                "dyno" -> cmdDyno(rest)
                "aggregate" -> cmdAggregate(rest)
                "calibrate-me7" -> cmdCalibrate("mxt_calibrate_me7", rest)
                "calibrate-med17" -> cmdCalibrate("mxt_calibrate_med17", rest)
                "optimize" -> cmdOptimize(rest)
                "simulate", "plant-sim" -> cmdSimulate(cmd, rest)
                "write-map" -> cmdWriteMap(rest)
                "checksum" -> cmdChecksum(rest)
                "export" -> cmdExport(rest)
                "tool" -> cmdRawTool(rest)
                else -> emitError("Unknown command '$cmd'. Run 'help' for available commands.", code = "unknown_command")
            }
        } catch (e: Exception) {
            emitError(e.message ?: e.javaClass.simpleName, code = e.javaClass.simpleName)
        } finally {
            outputJson = prevJson
        }
    }

    private fun runBatch(args: List<String>) {
        val path = args.firstOrNull() ?: throw IllegalArgumentException("Usage: batch <script_file>")
        val file = File(path)
        require(file.isFile) { "Batch script not found: $path" }
        file.readLines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            dispatch(tokenize(trimmed))
        }
    }

    private fun cmdProject(args: List<String>) {
        val action = args.firstOrNull()
            ?: throw IllegalArgumentException("Usage: project <list_cars|open_car|create_draft|diff_draft|finish_draft|discard_draft> [--key value ...]")
        val payload = buildJsonObject {
            put("action", action)
            appendOptionFlags(args.drop(1))
        }
        emit("mxt_project", payload)
    }

    private fun cmdDraft(args: List<String>) {
        val sub = args.firstOrNull()?.lowercase(Locale.ROOT)
            ?: throw IllegalArgumentException("Usage: draft <create|diff|finish|discard> [name] [--from <rev>] [--path <bin>]")
        val rest = args.drop(1)
        val payload = buildJsonObject {
            when (sub) {
                "create" -> {
                    put("action", "create_draft")
                    val (pos, opts) = splitPositionalAndFlags(rest)
                    pos.firstOrNull()?.let { put("draft_path", it) }
                    opts.forEach { (k, v) ->
                        when (k) {
                            "from", "from_revision" -> v.toIntOrNull()?.let { put("from_revision", it) }
                            "path", "draft_path" -> put("draft_path", v)
                            "car_id" -> put("car_id", v)
                            else -> putInferred(k, v)
                        }
                    }
                }
                "diff" -> put("action", "diff_draft")
                "finish" -> {
                    put("action", "finish_draft")
                    val (pos, opts) = splitPositionalAndFlags(rest)
                    val name = opts["name"] ?: pos.joinToString(" ").takeIf { it.isNotBlank() }
                        ?: throw IllegalArgumentException("Usage: draft finish <revision_name>")
                    put("name", name)
                }
                "discard" -> put("action", "discard_draft")
                else -> throw IllegalArgumentException("Unknown draft subcommand '$sub'. Use: create, diff, finish, discard")
            }
        }
        emit("mxt_project", payload)
    }

    private fun cmdLoadEcu(args: List<String>) {
        val (pos, opts) = splitPositionalAndFlags(args)
        val defPath = opts["definition_path"] ?: opts["def"] ?: pos.getOrNull(0)
            ?: throw IllegalArgumentException("Usage: load-ecu <definition_path> <bin_path> [--platform ME7|MED17|MED9|MOTRONIC] [--5120] [--draft]")
        val binPath = opts["bin_path"] ?: opts["bin"] ?: pos.getOrNull(1)
            ?: throw IllegalArgumentException("Usage: load-ecu <definition_path> <bin_path>")
        val payload = buildJsonObject {
            put("definition_path", defPath)
            put("bin_path", binPath)
            opts["platform"]?.let { put("platform", it) }
            if (opts["5120"] == "true" || opts["hack_5120"] == "true") put("hack_5120", true)
            if (opts["draft"] == "true" || opts["create_draft"] == "true") put("create_draft", true)
            opts["draft_path"]?.let { put("draft_path", it) }
        }
        emit("mxt_load_ecu", payload)
    }

    private fun cmdInspect(args: List<String>) {
        val action = args.firstOrNull()?.lowercase(Locale.ROOT)
            ?: throw IllegalArgumentException("Usage: inspect <list|get|cell|lookup|axis> [map_name] [--filter <q>] [--x <v>] [--y <v>]")
        val (pos, opts) = splitPositionalAndFlags(args.drop(1))
        val payload = buildJsonObject {
            put("action", action)
            if (action == "list") {
                (opts["filter"] ?: pos.firstOrNull())?.let { put("filter", it) }
            } else {
                (opts["map_name"] ?: pos.firstOrNull())?.let { put("map_name", it) }
            }
            for ((k, v) in opts) {
                if (k == "filter" || k == "map_name") continue
                when (k) {
                    "no_values" -> put("include_values", false)
                    else -> putInferred(k, v)
                }
            }
        }
        emit("mxt_inspect_map", payload)
    }

    private fun cmdMapsList(args: List<String>) {
        val (pos, opts) = splitPositionalAndFlags(args)
        val payload = buildJsonObject {
            put("action", "list")
            (opts["filter"] ?: pos.firstOrNull())?.let { put("filter", it) }
            opts["limit"]?.toIntOrNull()?.let { put("limit", it) }
        }
        emit("mxt_inspect_map", payload)
    }

    private fun cmdMapGet(args: List<String>) {
        val (pos, opts) = splitPositionalAndFlags(args)
        val name = opts["map_name"] ?: pos.firstOrNull()
            ?: throw IllegalArgumentException("Usage: map <map_name> [--no-values] [--max-rows <n>]")
        val payload = buildJsonObject {
            put("action", "get")
            put("map_name", name)
            if (opts["no_values"] == "true") put("include_values", false)
            opts["max_rows"]?.toIntOrNull()?.let { put("max_rows", it) }
        }
        emit("mxt_inspect_map", payload)
    }

    private fun cmdLogs(args: List<String>) {
        val action = args.firstOrNull()?.lowercase(Locale.ROOT) ?: "list"
        val (pos, opts) = splitPositionalAndFlags(args.drop(1))
        val payload = buildJsonObject {
            put("action", action)
            if (action == "load" && pos.isNotEmpty()) {
                putJsonArray("paths") { pos.forEach { add(it) } }
            }
            if (action == "channels" && pos.isNotEmpty() && "filter" !in opts) {
                put("filter", pos.first())
            }
            for ((k, v) in opts) {
                when (k) {
                    "afr", "afr_path" -> put("afr_path", v)
                    "rev", "revision" -> v.toIntOrNull()?.let { put("revision", it) }
                    "append" -> put("replace", false)
                    else -> putInferred(k, v)
                }
            }
        }
        emit("mxt_logs", payload)
    }

    private fun cmdDyno(args: List<String>) {
        val paths = mutableListOf<String>()
        val etSpecs = mutableListOf<String>()
        val opts = linkedMapOf<String, String>()
        var i = 0
        while (i < args.size) {
            val tok = args[i]
            when {
                tok == "--et" && i + 1 < args.size -> {
                    etSpecs += args[++i]
                }
                tok.startsWith("--") -> {
                    val stripped = tok.removePrefix("--")
                    val eq = stripped.indexOf('=')
                    if (eq > 0) {
                        opts[normalizeKey(stripped.substring(0, eq))] = stripped.substring(eq + 1)
                    } else {
                        val key = normalizeKey(stripped)
                        val next = args.getOrNull(i + 1)
                        if (key in BOOLEAN_FLAGS) {
                            if (next != null && (next.equals("true", ignoreCase = true) || next.equals("false", ignoreCase = true))) {
                                opts[key] = next
                                i++
                            } else {
                                opts[key] = "true"
                            }
                        } else if (next != null && (!next.startsWith("--") || next.toDoubleOrNull() != null)) {
                            opts[key] = next
                            i++
                        } else {
                            opts[key] = "true"
                        }
                    }
                }
                else -> paths += tok
            }
            i++
        }
        val payload = buildJsonObject {
            if (paths.isNotEmpty()) putJsonArray("log_paths") { paths.forEach { add(it) } }
            applyCommonDynoFlags(opts, etSpecs)
            if (opts["curves"] == "true" || opts["include_curves"] == "true") put("include_curves", true)
        }
        emit("mxt_dyno", payload)
    }

    private fun cmdAggregate(args: List<String>) {
        val sets = mutableListOf<Pair<String, String>>()
        val etSpecs = mutableListOf<String>()
        val opts = linkedMapOf<String, String>()
        var i = 0
        while (i < args.size) {
            val tok = args[i]
            when {
                tok == "--set" && i + 1 < args.size -> {
                    val spec = args[++i]
                    val eq = spec.indexOf('=')
                    require(eq > 0 && eq < spec.lastIndex) { "Invalid --set '$spec'. Use --set \"Name=/path/to/logs\"" }
                    sets += spec.substring(0, eq).trim() to spec.substring(eq + 1).trim()
                }
                tok == "--et" && i + 1 < args.size -> etSpecs += args[++i]
                tok.startsWith("--") -> {
                    val stripped = tok.removePrefix("--")
                    val eq = stripped.indexOf('=')
                    if (eq > 0) {
                        opts[normalizeKey(stripped.substring(0, eq))] = stripped.substring(eq + 1)
                    } else {
                        val key = normalizeKey(stripped)
                        val next = args.getOrNull(i + 1)
                        if (key in BOOLEAN_FLAGS) {
                            if (next != null && (next.equals("true", ignoreCase = true) || next.equals("false", ignoreCase = true))) {
                                opts[key] = next
                                i++
                            } else {
                                opts[key] = "true"
                            }
                        } else if (next != null && (!next.startsWith("--") || next.toDoubleOrNull() != null)) {
                            opts[key] = next
                            i++
                        } else {
                            opts[key] = "true"
                        }
                    }
                }
            }
            i++
        }
        require(sets.isNotEmpty()) { "Usage: aggregate --set \"SetA=/path/a\" --set \"SetB=/path/b\" [--sae SAE_J1349] [--et 60-90mph]" }
        val payload = buildJsonObject {
            putJsonArray("cohorts") {
                for ((name, pathStr) in sets) {
                    val f = File(pathStr)
                    addJsonObject {
                        put("name", name)
                        if (f.isDirectory) {
                            putJsonArray("folders") { add(pathStr) }
                        } else {
                            putJsonArray("files") { add(pathStr) }
                        }
                    }
                }
            }
            applyCommonDynoFlags(opts, etSpecs)
            if (opts["bins"] == "true" || opts["include_rpm_bins"] == "true") put("include_rpm_bins", true)
        }
        emit("mxt_aggregate_sets", payload)
    }

    private fun cmdCalibrate(toolName: String, args: List<String>) {
        val calc = args.firstOrNull()
            ?: throw IllegalArgumentException("Usage: ${if (toolName == "mxt_calibrate_me7") "calibrate-me7" else "calibrate-med17"} <calculator> [--key value ...] [--dry-run] [--apply]")
        val payload = buildJsonObject {
            put("calculator", calc)
            appendOptionFlags(args.drop(1))
        }
        emit(toolName, payload)
    }

    private fun cmdOptimize(args: List<String>) {
        val payload = buildJsonObject {
            appendOptionFlags(args)
        }
        emit("mxt_optimize", payload)
    }

    private fun cmdSimulate(cmd: String, args: List<String>) {
        val (pos, opts) = splitPositionalAndFlags(args)
        val explicitMode = opts["mode"] ?: pos.firstOrNull()?.takeIf { it.lowercase(Locale.ROOT) in setOf("plant", "closed_loop", "static", "chain", "pid") }
        val mode = when {
            cmd == "plant-sim" -> "plant"
            explicitMode != null -> explicitMode
            "load" in opts -> "static"
            "target_mbar" in opts || "target" in opts -> "pid"
            else -> "plant"
        }
        val payload = buildJsonObject {
            put("mode", mode)
            for ((k, v) in opts) {
                if (k == "mode") continue
                when (k) {
                    "target" -> putInferred("target_mbar", v)
                    "ambient_mbar" -> putInferred("baro_mbar", v)
                    "ambient_c" -> putInferred("iat_c", v)
                    else -> putInferred(k, v)
                }
            }
        }
        emit("mxt_simulate", payload)
    }

    private fun cmdWriteMap(args: List<String>) {
        val (pos, opts) = splitPositionalAndFlags(args)
        val mapName = opts["map_name"] ?: pos.firstOrNull()
            ?: throw IllegalArgumentException("Usage: write-map <map_name> [--scalar <v>] [--scale <v>] [--offset <v>] [--dry-run]")
        val payload = buildJsonObject {
            put("map_name", mapName)
            for ((k, v) in opts) {
                if (k == "map_name") continue
                when (k) {
                    "scalar" -> putInferred("scalar_value", v)
                    "scale" -> putInferred("scale_factor", v)
                    "offset" -> putInferred("add_offset", v)
                    "no_shared_axes" -> put("confirm_shared_axes", false)
                    else -> putInferred(k, v)
                }
            }
        }
        emit("mxt_write_map", payload)
    }

    private fun cmdChecksum(args: List<String>) {
        val (pos, opts) = splitPositionalAndFlags(args)
        val first = pos.firstOrNull()?.lowercase(Locale.ROOT)
        val (action, fileArgs) = if (first in setOf("verify", "check", "fix", "correct", "repair")) {
            first!! to pos.drop(1)
        } else {
            "verify" to pos
        }
        val inPath = opts["bin_path"] ?: fileArgs.getOrNull(0)
        val outPath = opts["out"] ?: opts["output_path"] ?: fileArgs.getOrNull(1)
        val payload = buildJsonObject {
            put("action", action)
            inPath?.let { put("bin_path", it) }
            outPath?.let { put("output_path", it) }
        }
        emit("mxt_checksum", payload)
    }

    private fun cmdExport(args: List<String>) {
        val (pos, opts) = splitPositionalAndFlags(args)
        val kind = opts["kind"] ?: pos.getOrNull(0)
            ?: throw IllegalArgumentException("Usage: export <map_csv|dyno_csv|xdf_patch> <output_path> [--map <name>] [--units imperial|metric]")
        val outPath = opts["output_path"] ?: opts["out"] ?: pos.getOrNull(1)
            ?: throw IllegalArgumentException("Usage: export <map_csv|dyno_csv|xdf_patch> <output_path>")
        val payload = buildJsonObject {
            put("kind", kind)
            put("output_path", outPath)
            (opts["map"] ?: opts["map_name"])?.let { put("map_name", it) }
            opts["units"]?.let { put("units", it) }
        }
        emit("mxt_export", payload)
    }

    private fun cmdRawTool(args: List<String>) {
        val toolName = args.firstOrNull()
            ?: throw IllegalArgumentException("Usage: tool <mcp_tool_name> ['{\"arg\": ...}']")
        val rawJson = args.drop(1).joinToString(" ").trim()
        val parsed = if (rawJson.isEmpty()) {
            buildJsonObject {}
        } else {
            AgentJson.compact.parseToJsonElement(rawJson).jsonObject
        }
        emit(toolName, parsed)
    }

    // ── Formatting & Option Helpers ──────────────────────────────────────

    private fun emit(toolName: String, args: JsonObject) {
        val res = engine.callTool(toolName, args)
        if (outputJson) {
            println(AgentJson.pretty.encodeToString(JsonObject.serializer(), res))
        } else {
            printHumanResult(toolName, res)
        }
    }

    private fun emitError(message: String, code: String) {
        val err = AgentJson.errorObj(message, code = code)
        if (outputJson) {
            println(AgentJson.pretty.encodeToString(JsonObject.serializer(), err))
        } else {
            println("Error [$code]: $message")
        }
    }

    private fun printHumanResult(toolName: String, res: JsonObject) {
        val ok = res["ok"]?.jsonPrimitive?.booleanOrNull ?: true
        if (!ok) {
            val code = res["code"]?.jsonPrimitive?.contentOrNull ?: "error"
            val msg = res["error"]?.jsonPrimitive?.contentOrNull ?: res.toString()
            println("Error [$code]: $msg")
            return
        }
        when (toolName) {
            "mxt_load_ecu" -> {
                val count = res["maps_parsed"]?.jsonPrimitive?.contentOrNull ?: "0"
                val plat = res["platform"]?.jsonPrimitive?.contentOrNull ?: ""
                val def = res["definition"]?.jsonPrimitive?.contentOrNull ?: ""
                val bin = res["bin"]?.jsonPrimitive?.contentOrNull ?: ""
                println("Loaded $plat ($count maps loaded): def=$def bin=$bin")
            }
            "mxt_checksum" -> {
                val summary = res["summary"]?.jsonPrimitive?.contentOrNull
                if (summary != null) println(summary)
                else println(AgentJson.pretty.encodeToString(JsonObject.serializer(), res))
            }
            else -> {
                println(AgentJson.pretty.encodeToString(JsonObject.serializer(), res))
            }
        }
    }

    private fun JsonObjectBuilder.applyCommonDynoFlags(opts: Map<String, String>, etSpecs: List<String>) {
        for ((k, v) in opts) {
            when (k) {
                "preset", "vehicle_preset" -> put("vehicle_preset", v)
                "sae", "correction_standard" -> put("correction_standard", v)
                "loss", "drivetrain_loss_pct" -> putInferred("drivetrain_loss_pct", v)
                "gear", "gear_filter" -> putInferred("gear_filter", v)
                "tire", "tire_size" -> put("tire_size", v)
                "weight_lb", "curb_weight_lb" -> putInferred("curb_weight_lb", v)
                "curves", "include_curves", "bins", "include_rpm_bins" -> Unit
                else -> putInferred(k, v)
            }
        }
        if (etSpecs.isNotEmpty()) {
            putJsonArray("et_ranges") {
                for (spec in etSpecs) {
                    val parsed = parseEtSpec(spec)
                    addJsonObject {
                        put("unit", parsed.unit)
                        put("start", parsed.start)
                        put("end", parsed.end)
                        put("label", parsed.label)
                    }
                }
            }
        }
    }

    private fun JsonObjectBuilder.appendOptionFlags(tokens: List<String>) {
        val (_, opts) = splitPositionalAndFlags(tokens)
        for ((k, v) in opts) {
            when (k) {
                "apply" -> put("apply_to_draft", v.toBooleanStrictOrNull() ?: true)
                "dry_run" -> put("dry_run", v.toBooleanStrictOrNull() ?: true)
                "displacement" -> putInferred("displacement_cc", v)
                "injector" -> putInferred("injector_cc", v)
                "afr" -> putInferred("stoich_afr", v)
                "fuel_density", "gas_density" -> putInferred("fuel_density_g_cc", v)
                "ldrxn" -> putInferred("ldrxn_target", v)
                "tolerance" -> putInferred("tolerance_mbar", v)
                "min_throttle" -> putInferred("min_throttle_pct", v)
                "targets" -> putJsonArray("targets") {
                    v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
                }
                else -> putInferred(k, v)
            }
        }
    }

    private fun JsonObjectBuilder.putInferred(key: String, raw: String) {
        val lower = raw.lowercase(Locale.ROOT)
        when {
            lower == "true" -> put(key, true)
            lower == "false" -> put(key, false)
            raw.toIntOrNull() != null -> put(key, raw.toInt())
            raw.toDoubleOrNull() != null -> put(key, raw.toDouble())
            raw.startsWith("[") || raw.startsWith("{") -> {
                val elem: JsonElement = runCatching { AgentJson.compact.parseToJsonElement(raw) }
                    .getOrElse { JsonPrimitive(raw) }
                put(key, elem)
            }
            else -> put(key, raw)
        }
    }

    private fun splitPositionalAndFlags(tokens: List<String>): Pair<List<String>, Map<String, String>> {
        val pos = mutableListOf<String>()
        val opts = linkedMapOf<String, String>()
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.startsWith("--")) {
                val stripped = tok.removePrefix("--")
                val eq = stripped.indexOf('=')
                if (eq > 0) {
                    opts[normalizeKey(stripped.substring(0, eq))] = stripped.substring(eq + 1)
                } else {
                    val key = normalizeKey(stripped)
                    val next = tokens.getOrNull(i + 1)
                    if (key in BOOLEAN_FLAGS) {
                        if (next != null && (next.equals("true", ignoreCase = true) || next.equals("false", ignoreCase = true))) {
                            opts[key] = next
                            i++
                        } else {
                            opts[key] = "true"
                        }
                    } else if (next != null && (!next.startsWith("--") || next.toDoubleOrNull() != null)) {
                        opts[key] = next
                        i++
                    } else {
                        opts[key] = "true"
                    }
                }
            } else {
                pos += tok
            }
            i++
        }
        return pos to opts
    }

    private fun normalizeKey(raw: String): String = raw.trim().lowercase(Locale.ROOT).replace('-', '_')

    private data class ParsedEt(val unit: String, val start: Double, val end: Double, val label: String)

    private fun parseEtSpec(raw: String): ParsedEt {
        val cleaned = raw.trim()
        val m = Regex("""^(\d+(?:\.\d+)?)\s*-\s*(\d+(?:\.\d+)?)\s*([a-zA-Z/]+)?$""").matchEntire(cleaned)
            ?: throw IllegalArgumentException("Invalid --et '$raw'. Examples: 60-90mph, 100-200kmh, 4200-6500rpm")
        val start = m.groupValues[1].toDouble()
        val end = m.groupValues[2].toDouble()
        val unitRaw = m.groupValues[3].lowercase(Locale.ROOT).ifBlank { "mph" }
        val unit = when (unitRaw) {
            "kmh", "km/h", "kph" -> "kmh"
            "rpm" -> "rpm"
            else -> "mph"
        }
        return ParsedEt(unit, start, end, cleaned)
    }

    private fun printHelp() {
        println(
            """
            MxT CLI — Unified Headless Frontend (backed by MxTAgentEngine / 14 MCP tools)

            Commands:
              status                                             Show open car, BIN, draft, logs, dyno profile
              project <list_cars|open_car|create_draft|diff_draft|finish_draft|discard_draft> [--key val ...]
              draft <create|diff|finish|discard> [name]          Draft lifecycle shorthand
              load-ecu <def> <bin> [--platform P] [--5120] [--draft]
              inspect <list|get|cell|lookup|axis> [map] [...]    Inspect loaded ECU maps
              maps [filter] [--limit N]                          List maps shorthand
              map <name> [--no-values]                           Read map shorthand
              logs <load|list|channels|limits> [paths...]        Load/inspect logs & sensor/rail limits
              dyno [paths...] [--preset P] [--sae STD] [--et 60-90mph]
              aggregate --set "A=/dirA" --set "B=/dirB" [--sae STD] [--et 60-90mph]
              calibrate-me7 <calc> [--key val ...] [--dry-run] [--apply]
              calibrate-med17 <calc> [--key val ...] [--dry-run] [--apply]
              optimize [--ldrxn V] [--targets KFLDRL,KFLDIMX] [--dry-run] [--apply]
                       [--boost-control-mode BOSCH|FEED_FORWARD]     Default: the car's saved choice, else BOSCH
                       [--kfldimx-from-steady-duty]                  KFLDIMX from the steady duty, KFLDRL kept (BOSCH only)
                       [--invert-through-kfldrl]                     KFLDIMX upstream of the file's KFLDRL (BOSCH only)
              simulate [plant|static|pid] [--rpm R] [--load L] [--target P]
              write-map <name> [--scalar V] [--scale F] [--offset D] [--dry-run]
              checksum <verify|fix> [in.bin] [out.bin] [--out out.bin]
              export <map_csv|dyno_csv|xdf_patch> <out_path> [--map name]
              tool <mcp_tool_name> ['{...}']                     Invoke any MCP tool directly
              batch <script_file>                                Run commands from a file
              mcp                                                Start stdio JSON-RPC 2.0 MCP server
              help | quit | exit

            Global options:
              --json                Emit machine-readable JSON
              --store=<path>        Override project store directory (default: ${ProjectStore.appDataDir().path})
            """.trimIndent()
        )
    }

    companion object {
        private val BOOLEAN_FLAGS = setOf(
            "5120", "hack_5120", "draft", "create_draft", "no_values", "dry_run",
            "apply", "apply_to_draft", "append", "curves", "include_curves",
            "confirm_shared_axes", "confirm", "wideband", "wot_wideband",
            "include_wot_wideband", "json", "help", "h", "open_draft", "load_logs",
            "include_values", "replace", "kfldimx_from_steady_duty",
            "invert_through_kfldrl",
        )

        fun tokenize(line: String): Array<String> {
            val tokens = mutableListOf<String>()
            val cur = StringBuilder()
            var quote: Char? = null
            var inToken = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    quote != null -> {
                        if (c == quote) {
                            quote = null
                        } else {
                            cur.append(c)
                        }
                    }
                    c == '"' || c == '\'' -> {
                        quote = c
                        inToken = true
                    }
                    c.isWhitespace() -> {
                        if (inToken) {
                            tokens += cur.toString()
                            cur.setLength(0)
                            inToken = false
                        }
                    }
                    else -> {
                        cur.append(c)
                        inToken = true
                    }
                }
                i++
            }
            if (inToken) {
                tokens += cur.toString()
            }
            return tokens.toTypedArray()
        }
    }
}

fun main(args: Array<String>) {
    Locale.setDefault(Locale.ENGLISH)
    val storeArg = args.firstOrNull { it.startsWith("--store=") }?.substringAfter("=")
    val storeDir = if (!storeArg.isNullOrBlank()) File(storeArg) else ProjectStore.appDataDir()
    val jsonGlobal = args.any { it == "--json" }
    val remaining = args.filterNot { it.startsWith("--store=") || it == "--json" }.toTypedArray()
    MxTAgentEngine(storeRoot = storeDir).use { engine ->
        val ctx = CliContext(engine = engine, outputJson = jsonGlobal)
        if (remaining.isNotEmpty()) {
            ctx.dispatch(remaining)
        } else {
            ctx.repl()
        }
    }
}

/**
 * Programmatic headless CLI entrypoint backed by an explicit [MxTAgentEngine] instance
 * (or an isolated temporary engine honoring `--store=`).
 */
fun runCli(args: Array<String>, engine: MxTAgentEngine? = null) {
    Locale.setDefault(Locale.ENGLISH)
    if (engine != null) {
        val ctx = CliContext(engine = engine)
        if (args.isNotEmpty()) ctx.dispatch(args)
        return
    }
    val storeArg = args.firstOrNull { it.startsWith("--store=") }?.substringAfter("=")
    val storeDir = if (!storeArg.isNullOrBlank()) File(storeArg) else ProjectStore.appDataDir()
    MxTAgentEngine(storeRoot = storeDir).use { owned ->
        val ctx = CliContext(engine = owned)
        if (args.isNotEmpty()) ctx.dispatch(args)
    }
}
