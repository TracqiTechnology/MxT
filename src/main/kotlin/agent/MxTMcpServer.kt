package agent

import agent.AgentJson.compact
import agent.AgentJson.pretty
import kotlinx.serialization.json.*
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets

/**
 * Zero-dependency Model Context Protocol (MCP) server over stdio JSON-RPC 2.0,
 * backed directly by [MxTAgentEngine].
 *
 * Exposes 13 high-leverage tools (keeping agent context token overhead small),
 * 4 live MCP resources (`mxt://cars`, `mxt://session/status`, `mxt://session/maps`,
 * `mxt://session/draft-diff`), and 3 Bosch-FR-grounded tuning workflow prompts.
 *
 * Launching via `MxT --mcp` or `./gradlew mcp` redirects `System.out` → `System.err`
 * before processing any request so stray diagnostic prints from parsers can never
 * corrupt the JSON-RPC stream on stdout.
 */
class MxTMcpServer(
    val engine: MxTAgentEngine = MxTAgentEngine(),
) {
    companion object {
        const val SERVER_NAME = "mxt-ecu-tuner"
        const val SERVER_VERSION = "2.0.0"
        const val DEFAULT_PROTOCOL_VERSION = "2024-11-05"

        /**
         * Starts the stdio MCP loop on the process's real stdin/stdout, redirecting
         * `System.out` to `System.err` so all parser/JVM notices stay off the wire.
         */
        fun runProcessStdio(engine: MxTAgentEngine = MxTAgentEngine()) {
            java.util.Locale.setDefault(java.util.Locale.ENGLISH)
            val wireOut = System.out
            System.setOut(System.err)
            MxTMcpServer(engine).serve(System.`in`, wireOut)
        }
    }

    /** Serves newline-delimited JSON-RPC 2.0 requests from [input] to [output] until EOF. */
    fun serve(input: InputStream, output: OutputStream) {
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        val writer = PrintStream(output, true, StandardCharsets.UTF_8)
        while (true) {
            val rawLine = reader.readLine() ?: break
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val reply = handleMessage(trimmed)
            if (reply != null) {
                writer.println(reply)
                writer.flush()
            }
        }
    }

    /**
     * Handles one JSON-RPC 2.0 request or notification line and returns the compact JSON
     * response string (or `null` for notifications that expect no reply).
     */
    fun handleMessage(rawJson: String): String? {
        val msg: JsonObject = try {
            compact.parseToJsonElement(rawJson).jsonObject
        } catch (e: Exception) {
            return compact.encodeToString(
                JsonObject.serializer(),
                jsonRpcError(JsonNull, -32700, "Parse error: ${e.message}")
            )
        }

        val id = msg["id"]
        val method = msg["method"]?.jsonPrimitive?.contentOrNull
        val params = msg["params"]?.takeIf { it is JsonObject }?.jsonObject ?: buildJsonObject {}

        // Notifications have no id and MUST NOT receive a response
        if (id == null || method?.startsWith("notifications/") == true) {
            return null
        }
        if (method == null) {
            return compact.encodeToString(JsonObject.serializer(), jsonRpcError(id, -32600, "Invalid Request: missing method"))
        }

        val response = try {
            when (method) {
                "initialize" -> {
                    val clientProto = params["protocolVersion"]?.jsonPrimitive?.contentOrNull ?: DEFAULT_PROTOCOL_VERSION
                    jsonRpcResult(id, buildJsonObject {
                        put("protocolVersion", clientProto)
                        putJsonObject("capabilities") {
                            putJsonObject("tools") { put("listChanged", false) }
                            putJsonObject("resources") { put("subscribe", false); put("listChanged", false) }
                            putJsonObject("prompts") { put("listChanged", false) }
                        }
                        putJsonObject("serverInfo") {
                            put("name", SERVER_NAME)
                            put("version", SERVER_VERSION)
                        }
                        put(
                            "instructions",
                            "MxT ECU Calibration, Virtual Dyno & 50 Hz Plant Simulator MCP server. " +
                                "Safety rule: ALWAYS create a draft (mxt_project action='create_draft') before writing maps; " +
                                "flashed revisions and base BINs are immutable. Preview impactful changes with dry_run=true " +
                                "and validate with mxt_simulate (50 Hz plant sim) before finishing a draft."
                        )
                    })
                }

                "ping" -> jsonRpcResult(id, buildJsonObject {})

                "tools/list" -> jsonRpcResult(id, buildJsonObject {
                    put("tools", toolSchemas())
                })

                "tools/call" -> {
                    val toolName = params["name"]?.jsonPrimitive?.contentOrNull
                        ?: return compact.encodeToString(JsonObject.serializer(), jsonRpcError(id, -32602, "Missing tool name"))
                    val toolArgs = params["arguments"]?.takeIf { it is JsonObject }?.jsonObject ?: buildJsonObject {}
                    val result = engine.callTool(toolName, toolArgs)
                    val ok = result["ok"]?.jsonPrimitive?.booleanOrNull ?: true
                    val formatted = pretty.encodeToString(JsonObject.serializer(), result)
                    jsonRpcResult(id, buildJsonObject {
                        putJsonArray("content") {
                            addJsonObject {
                                put("type", "text")
                                put("text", formatted)
                            }
                        }
                        put("isError", !ok)
                    })
                }

                "resources/list" -> jsonRpcResult(id, buildJsonObject {
                    putJsonArray("resources") {
                        addJsonObject {
                            put("uri", "mxt://cars")
                            put("name", "MxT Project Cars & Revisions")
                            put("description", "All customers, cars, revisions, open drafts, and log counts in the local MxT store.")
                            put("mimeType", "application/json")
                        }
                        addJsonObject {
                            put("uri", "mxt://session/status")
                            put("name", "Active Tuning Session Status")
                            put("description", "Currently loaded BIN, draft, definition file, platform, loaded logs, and dyno profile.")
                            put("mimeType", "application/json")
                        }
                        addJsonObject {
                            put("uri", "mxt://session/maps")
                            put("name", "Loaded ECU Maps Catalog")
                            put("description", "Summary catalog of parsed ECU calibration tables in the active BIN/definition.")
                            put("mimeType", "application/json")
                        }
                        addJsonObject {
                            put("uri", "mxt://session/draft-diff")
                            put("name", "Active Draft vs Base BIN Diff")
                            put("description", "Byte count and per-map cell/axis diff between the base revision and active draft.")
                            put("mimeType", "application/json")
                        }
                    }
                })

                "resources/read" -> {
                    val uri = params["uri"]?.jsonPrimitive?.contentOrNull
                        ?: return compact.encodeToString(JsonObject.serializer(), jsonRpcError(id, -32602, "Missing resource uri"))
                    val payload = when (uri) {
                        "mxt://cars" -> engine.listCarsResource()
                        "mxt://session/status" -> engine.status()
                        "mxt://session/maps" -> engine.inspectMap(buildJsonObject {
                            put("action", "list")
                            put("limit", 500)
                        })
                        "mxt://session/draft-diff" -> engine.diffDraft()
                        else -> return compact.encodeToString(JsonObject.serializer(), jsonRpcError(id, -32602, "Unknown resource URI: $uri"))
                    }
                    jsonRpcResult(id, buildJsonObject {
                        putJsonArray("contents") {
                            addJsonObject {
                                put("uri", uri)
                                put("mimeType", "application/json")
                                put("text", pretty.encodeToString(JsonObject.serializer(), payload))
                            }
                        }
                    })
                }

                "prompts/list" -> jsonRpcResult(id, buildJsonObject {
                    putJsonArray("prompts") {
                        addJsonObject {
                            put("name", "tune-me7-workflow")
                            put("description", "Step-by-step Bosch ME7.1 Funktionsrahmen log-driven tuning & simulation procedure using MxT.")
                            putJsonArray("arguments") {
                                addJsonObject {
                                    put("name", "goal")
                                    put("description", "Target tuning goal (e.g. 'Stage 2 22 psi pump gas' or '5120 3.5 bar MAP + 750cc injectors')")
                                    put("required", false)
                                }
                            }
                        }
                        addJsonObject {
                            put("name", "tune-med17-workflow")
                            put("description", "Step-by-step Bosch MED17.1.62 (EA855 EVO / DS1) fuel trim, PFI split, torque/load & simulation workflow.")
                            putJsonArray("arguments") {
                                addJsonObject {
                                    put("name", "goal")
                                    put("description", "Target MED17 tuning goal (e.g. 'E85 fuel trim + reverse PFI split for 650 WHP')")
                                    put("required", false)
                                }
                            }
                        }
                        addJsonObject {
                            put("name", "compare-log-cohorts")
                            put("description", "Compare two or more multi-log folders/revisions (e.g. 2.7T vs 2.8T) with Mean ± σ WHP, custom ETs, Welch p-value, and SAE on/off.")
                        }
                    }
                })

                "prompts/get" -> {
                    val pName = params["name"]?.jsonPrimitive?.contentOrNull
                        ?: return compact.encodeToString(JsonObject.serializer(), jsonRpcError(id, -32602, "Missing prompt name"))
                    val pArgs = params["arguments"]?.takeIf { it is JsonObject }?.jsonObject ?: buildJsonObject {}
                    val goal = pArgs["goal"]?.jsonPrimitive?.contentOrNull ?: "safe, accurate calibration matching logged behavior"
                    val promptText = when (pName) {
                        "tune-me7-workflow" -> me7Prompt(goal)
                        "tune-med17-workflow" -> med17Prompt(goal)
                        "compare-log-cohorts" -> cohortPrompt()
                        else -> return compact.encodeToString(JsonObject.serializer(), jsonRpcError(id, -32602, "Unknown prompt: $pName"))
                    }
                    jsonRpcResult(id, buildJsonObject {
                        put("description", "MxT tuning workflow guidance for $pName")
                        putJsonArray("messages") {
                            addJsonObject {
                                put("role", "user")
                                putJsonObject("content") {
                                    put("type", "text")
                                    put("text", promptText)
                                }
                            }
                        }
                    })
                }

                else -> jsonRpcError(id, -32601, "Method not found: $method")
            }
        } catch (e: Exception) {
            jsonRpcError(id, -32603, e.message ?: e.javaClass.simpleName)
        }

        return compact.encodeToString(JsonObject.serializer(), response)
    }

    // ── Tool JSON Schemas (13 Focused, High-Leverage Tools) ───────────────

    private fun toolSchemas(): JsonArray = buildJsonArray {
        tool(
            name = "mxt_status",
            description = "Return current session state: open car/revision/draft, loaded BIN/definition, loaded logs, pending proposals, and Virtual Dyno profile.",
            properties = {},
        )
        tool(
            name = "mxt_project",
            description = "Manage local MxT project cars, revisions, and writable drafts. Always create a draft before writing maps — flashed/base BINs are never mutated.",
            properties = {
                prop("action", "string", "One of: list_cars, open_car, create_draft, diff_draft, finish_draft, discard_draft")
                prop("car_id", "string", "Car ID (for open_car / create_draft)")
                prop("car_name", "string", "Car name substring match (for open_car)")
                prop("revision", "integer", "Revision number to open (default: active/on-the-car revision; explicitly setting revision opens that revision instead of an open draft unless open_draft=true)")
                prop("open_draft", "boolean", "Attach to existing open draft BIN on open_car (default true when revision is omitted, false when revision is explicitly provided)")
                prop("from_revision", "integer", "Parent revision number when branching a new draft")
                prop("draft_path", "string", "Output BIN path when creating a standalone draft outside the MxT project store")
                prop("name", "string", "Revision name when calling finish_draft")
                prop("load_logs", "boolean", "Auto-load the car's revision logs on open_car (default true)")
            },
            required = listOf("action"),
        )
        tool(
            name = "mxt_load_ecu",
            description = "Load a standalone ECU BIN and calibration definition (.xdf, .kp, .a2l, or WinOLS .csv) for ME7, MED17, MED9, or Motronic. Optionally creates a writable draft copy.",
            properties = {
                prop("definition_path", "string", "Absolute path to .xdf, .kp, .a2l, or .csv definition file")
                prop("bin_path", "string", "Absolute path to ECU .bin file")
                prop("platform", "string", "Optional platform override: ME7, MED17, MED9, MOTRONIC (auto-inferred if omitted)")
                prop("hack_5120", "boolean", "Use ME7 5120 pressure scaling when the files cannot establish the binary scale")
                prop("create_draft", "boolean", "Immediately create a writable .draft.bin copy (default false)")
                prop("draft_path", "string", "Custom path for the writable draft BIN copy")
            },
            required = listOf("definition_path", "bin_path"),
        )
        tool(
            name = "mxt_inspect_map",
            description = "Inspect loaded ECU maps: list maps (with filter), read a full map's axes/values/shared-axis sharers, read nearest cell, bilinear lookup, or axis breakpoints.",
            properties = {
                prop("action", "string", "One of: list, get, cell, lookup, axis")
                prop("map_name", "string", "Map name (e.g. KFMIOP, KFMIRL, KFZW, MLHFM, PFI_SPLIT_WARM)")
                prop("address_hex", "string", "Optional hex address (e.g. 0x1dcf4) to disambiguate duplicate map names")
                prop("filter", "string", "Substring filter for action='list'")
                prop("limit", "integer", "Max maps returned for action='list' (default 100)")
                prop("x", "number", "X-axis coordinate for cell/lookup")
                prop("y", "number", "Y-axis coordinate for cell/lookup")
                prop("include_values", "boolean", "Include full Z matrix on action='get' (default true)")
                prop("max_rows", "integer", "Row cap for Z matrix on action='get' (default 64)")
            },
            required = listOf("action"),
        )
        tool(
            name = "mxt_logs",
            description = "Load ME7Logger, MED17 DS1, MxT Logger, Zeitronix AFR, or generic CSV logs (file, folder, or car revision), list channels, and detect mechanical saturation or HPFP/LPFP fuel-rail droop.",
            properties = {
                prop("action", "string", "One of: load, list, channels, limits")
                prop("path", "string", "Single CSV file or folder path (scanned recursively) for action='load'")
                prop("paths", "array", "List of CSV file or folder paths for action='load'")
                prop("afr_path", "string", "Optional Zeitronix wideband AFR CSV path for ME7 open-loop fueling")
                prop("revision", "integer", "Load all stored logs from a revision number on the open car")
                prop("replace", "boolean", "Replace currently loaded logs (default true)")
                prop("filter", "string", "Channel name/alias substring filter for action='channels'")
            },
            required = listOf("action"),
        )
        tool(
            name = "mxt_dyno",
            description = "Run WOT pull detection, Virtual Dyno HP/TQ estimation (Wheel & Crank), SAE J1349 / STD J607 logged-data-gated correction, and arbitrary speed/RPM ET timers (e.g. 60–90 mph, 60–130 mph across shifts, FATS). Vehicle, gearing, tyre and correction settings are saved with the open car, except with log_paths or persist=false; values no car can have are refused.",
            properties = {
                prop("log_paths", "array", "Optional override list of log files/folders (defaults to session logs)")
                prop("persist", "boolean", "Save changed settings with the open car (default true)")
                prop("vehicle_preset", "string", "Preset name substring: 'B5 S4', 'RS3', 'B5 RS4', 'Golf R'")
                prop("curb_weight_lb", "number", "Vehicle curb weight in lb")
                prop("curb_weight_kg", "number", "Vehicle curb weight in kg")
                prop("occupant_lb", "number", "Driver + cargo/fuel weight in lb")
                prop("drag_cd", "number", "Aerodynamic drag coefficient Cd (e.g. 0.31)")
                prop("frontal_area_ft2", "number", "Frontal area in ft²")
                prop("frontal_area_m2", "number", "Frontal area in m²")
                prop("rolling_crr", "number", "Rolling resistance coefficient (default 0.015)")
                prop("road_grade_pct", "number", "Road slope grade in % (positive = uphill)")
                prop("tire_size", "string", "Tire spec, e.g. '225/45R17', '235/35R19', '25.0 in', '635 mm'")
                prop("final_drive_ratio", "number", "Primary differential final drive ratio (e.g. 4.111)")
                prop("secondary_final_drive_ratio", "number", "Optional secondary final drive ratio (e.g. DQ500 3.444)")
                prop("gear_ratios", "object", "Map of gear numbers to ratios, e.g. {'1': 3.5, '3': 1.231}")
                prop("default_gear", "integer", "Fallback gear when gangi is not logged (default 3)")
                prop("drivetrain_loss_pct", "number", "Drivetrain loss % for Wheel -> Crank conversion (default 20)")
                prop("correction_standard", "string", "UNCORRECTED, SAE_J1349, or STD_J607")
                prop("require_logged_data_for_sae", "boolean", "Only apply SAE when the log carries valid baro data (default true)")
                prop("baro_mbar", "number", "Fallback barometric pressure in mbar")
                prop("ambient_temp_c", "number", "Fallback ambient temp in °C")
                prop("speed_source", "string", "AUTO, RPM_AND_GEARING, or LOGGED_SPEED")
                prop("smoothing_level", "integer", "Time-windowed Savitzky-Golay smoothing level 0..7")
                prop("gear_filter", "integer", "Optional gear number filter (e.g. 3)")
                prop("good_pulls_only", "boolean", "Keep only GOOD-quality WOT pulls")
                prop("et_ranges", "array", "Custom ET ranges: [{ unit: 'mph'|'kmh'|'rpm', start: 60, end: 90, label?: '60–90 mph' }]")
                prop("units", "string", "imperial (default) or metric")
                prop("include_curves", "boolean", "Include per-sample RPM/WHP/WTQ arrays (default false)")
            },
        )
        tool(
            name = "mxt_aggregate_sets",
            description = "Aggregate and statistically compare multiple multi-log sets (e.g. 2.7T Engine vs 2.8T Engine, or Revision Set A vs Set B) with RPM-binned Mean ± 1σ WHP/WTQ/Crank HP, custom ET distributions, Welch's t-test p-values, and live SAE on/off. Settings given here apply to this call only and are not saved.",
            properties = {
                prop("cohorts", "array", "Array of cohorts: [{ name, folders?: [...], files?: [...], revisions?: [...], car_id?: '...' }]")
                prop("correction_standard", "string", "UNCORRECTED, SAE_J1349, or STD_J607")
                prop("require_logged_data_for_sae", "boolean", "Gate SAE strictly on logged baro data (default true)")
                prop("drivetrain_loss_pct", "number", "Drivetrain loss % for Crank HP")
                prop("tire_size", "string", "Tire spec (e.g. '225/45R17')")
                prop("curb_weight_lb", "number", "Curb weight in lb")
                prop("drag_cd", "number", "Aerodynamic drag Cd")
                prop("final_drive_ratio", "number", "Final drive ratio")
                prop("gear_ratios", "object", "Individual gear ratios map")
                prop("gear_filter", "integer", "Filter pulls to one gear")
                prop("good_pulls_only", "boolean", "Include only GOOD pulls")
                prop("et_ranges", "array", "Custom ET ranges: [{ unit: 'mph'|'kmh'|'rpm', start: 60, end: 90 }]")
                prop("include_rpm_bins", "boolean", "Include 50-RPM binned mean ± stdDev arrays (default false)")
            },
            required = listOf("cohorts"),
        )
        tool(
            name = "mxt_calibrate_me7",
            description = "Run any Bosch ME7 calibration calculator (krkte, mlhfm, plsol, kfmiop, kfmirl, kfzw, kfzwop, kfvpdksd, wdkugdn, ldrpid, map_5120, fkkvs, intake_temp, torque_monitor, protection) with optional dry_run or apply_to_draft.",
            properties = {
                prop("calculator", "string", "One of: krkte, mlhfm, plsol, kfmiop, kfmirl, kfzw, kfzwop, kfvpdksd, wdkugdn, ldrpid, map_5120, fkkvs, intake_temp, torque_monitor, protection")
                prop("apply_to_draft", "boolean", "Commit calculated map(s) to the active draft BIN (default false)")
                prop("dry_run", "boolean", "Validate round-trip encode & shared-axis impacts without writing (default false)")
                prop("map_name", "string", "Optional explicit map name for krkte, mlhfm, kfmiop, kfmirl, kfzw, kfzwop, kfvpdksd, wdkugdn or fkkvs. Without an override, uses the Setup pick for its slot or looks up the symbol when there is no pick.")
                prop("address_hex", "string", "Optional hex address (e.g. 0x1dcf4) of the map to write for krkte, mlhfm, kfmiop, kfmirl, kfzw, kfzwop, kfvpdksd or wdkugdn. Without a name or address, uses the Setup pick, then the symbol for a slot with no pick.")
                prop("mode", "string", "For mlhfm: closed (default) or open")
                prop("poly_degree", "integer", "For mlhfm: optional polynomial fit degree (2..10)")
                prop("displacement_cc", "number", "For krkte: engine displacement in cc (default 2671)")
                prop("cylinders", "integer", "For krkte: cylinder count (default 6)")
                prop("injector_cc", "number", "For krkte: injector flow rate in cc/min")
                prop("stoich_afr", "number", "Stoichiometric AFR (14.7 gas, 9.765 E85)")
                prop("peak_load_pct", "number", "For intake_temp: the most load cold air may add up to, in % (default: LDRXN's own peak)")
                prop("target_map_mbar", "number", "For kfmiop: target MAP sensor ceiling in mbar")
                prop("target_boost_mbar", "number", "For kfmiop: target max boost pressure in mbar")
                prop("target_max_rpm", "number", "For kfmiop/kfzw: optional RPM axis ceiling stretch")
                prop("sync_x_from_kfmiop", "boolean", "For kfzw/kfzwop: sync load axis from pending/current KFMIOP")
                prop("sync_y_from_kfmiop", "boolean", "For kfzw/kfzwop: sync RPM axis from pending/current KFMIOP")
                prop("apply_knock_retard", "boolean", "For kfzw: apply safe logged knock retard overlay")
                prop("filter_base_spring_wgdc", "boolean", "For kfvpdksd: restrict to <=5% WGDC samples")
                prop("smooth_ramp", "boolean", "For kfvpdksd: apply 2-cell smooth ramp at boost onset")
                prop("window_s", "number", "For kfvpdksd: seconds after the request within which the dynamic map counts the boost (0.1 to 3.0, default the one kept with the open file, else 0.5)")
                prop("v1", "number", "For map_5120: lower MAP voltage (default 0.4)")
                prop("p1_hpa", "number", "For map_5120: lower MAP pressure hPa (default 200)")
                prop("v2", "number", "For map_5120: upper MAP voltage (default 4.65)")
                prop("p2_hpa", "number", "For map_5120: upper MAP pressure hPa (default 4000)")
                prop("hack_5120", "boolean", "For map_5120: apply 5120 halving (default true)")
                prop("include_map", "boolean", "Include full output Z matrix in response")
            },
            required = listOf("calculator"),
        )
        tool(
            name = "mxt_calibrate_med17",
            description = "Run a Bosch MED17.1.62 calibration calculator with optional dry_run or apply_to_draft. KFMIOP takes target_max_load (%) and calculates MDNORM automatically. Old pressure and MDNORM target fields are refused.",
            properties = {
                prop("calculator", "string", "One of: fuel_trim, dual_injection, krkate, ldrpid, kfmiop, kfmirl, kfzw, kfzwop, plsol")
                prop("apply_to_draft", "boolean", "Commit calculated map(s) to the active draft BIN (default false)")
                prop("dry_run", "boolean", "Preview/validate batch write without touching disk (default false)")
                prop("map_name", "string", "Optional explicit map name for krkate, kfmiop, kfmirl, kfzw, kfzwop or dual_injection scale_injector. On DS1, KFZW and KFZW_MAIN select the ignition family and honor switch and fuel filters. For single tables, the default is the Setup pick or the symbol for a slot with no pick.")
                prop("address_hex", "string", "Optional hex address (e.g. 0x1dcf4) of the map to write for krkate, kfmiop, kfmirl, kfzw, kfzwop or dual_injection scale_injector. Without a name or address, uses its family targets and the Setup pick, then the symbol for a slot with no pick.")
                prop("include_wot_wideband", "boolean", "For fuel_trim: include WOT wideband lambda error bins")
                prop("trim_threshold_pct", "number", "For fuel_trim: minimum trim % to adjust (default 3.0)")
                prop("min_samples", "integer", "For fuel_trim: minimum samples per bin (default 3)")
                prop("fuel_type", "string", "For fuel_trim/krkate/dual_injection: filter targets by fuel type (e.g. GASOLINE, ETHANOL)")
                prop("ethanol_pct", "number", "For fuel_trim/dual_injection/kfzw: ethanol percentage override (0..100)")
                prop("map_switch", "integer", "For fuel_trim/kfzw: active DS1 map-switch slot index (0..9). For dual_injection: solve and write this switch alone; omit to pool logs across the car's picked switches")
                prop("sub_action", "string", "For dual_injection: reverse_pfi_split (default), auto_tune_from_log, scale_injector, rail_health")
                prop("target", "string", "For krkate/scale_injector: GDI or PFI")
                prop("injector_cc", "number", "For krkate: injector rated flow cc/min")
                prop("rated_pressure_bar", "number", "For krkate: injector rated test pressure bar")
                prop("operating_pressure_bar", "number", "For krkate: injector operating differential/rail pressure bar")
                prop("offset_pct", "number", "For krkate: optional percentage trim offset")
                prop("dual_fuel", "boolean", "For krkate: compute E0 + E100 pair for DS1 flex-fuel slots")
                prop("write_ds1_slots", "boolean", "For krkate: batch-write DS1 Gasoline/Ethanol slots")
                prop("include_native", "boolean", "For krkate: include native scalar alongside DS1 switch slots")
                prop("krkte_pfi", "number", "For dual_injection: port KRKATE (ms/%), used where the file holds none, or with map_switch")
                prop("krkte_gdi", "number", "For dual_injection: direct KRKATE (ms/%), used where the file holds none, or with map_switch")
                prop("target_di_ms", "number", "For dual_injection: target max GDI pulsewidth ms")
                prop("extended_load_bins", "boolean", "For dual_injection: use 20-360% high-boost load bins (default true)")
                prop("pressure_compensated", "boolean", "For dual_injection: true if KRKATE already compensates rail/boost pressure")
                prop("reference_pfi_bar", "number", "For dual_injection: reference PFI differential pressure bar (default 3.0)")
                prop("operating_pfi_rail_bar", "number", "For dual_injection: operating PFI rail gauge pressure bar (default 4.0)")
                prop("operating_manifold_bar", "number", "For dual_injection: operating manifold boost gauge pressure bar (default 0.0)")
                prop("reference_gdi_bar", "number", "For dual_injection: reference GDI rail absolute pressure bar (default 100.0)")
                prop("operating_gdi_bar", "number", "For dual_injection: operating GDI rail absolute pressure bar (default 240.0)")
                prop("old_flow_cc", "number", "For scale_injector: stock flow cc/min")
                prop("new_flow_cc", "number", "For scale_injector: new flow cc/min")
                prop("target_max_load", "number", "For kfmiop: Max Load (%), with automatic MDNORM. Old pressure and MDNORM target fields are refused.")
                prop("target_max_rpm", "number", "For kfmiop: optional RPM axis ceiling")
                prop("include_ignition", "boolean", "For kfmiop: include the ignition axis family")
                prop("include_lambda_target", "boolean", "For kfmiop: include the lambda-target axis family (default false)")
                prop("include_monitor", "boolean", "For kfmiop: include the torque monitor (defaults on for a changed MDNORM)")
            },
            required = listOf("calculator"),
        )
        tool(
            name = "mxt_optimize",
            description = "Run the 6-phase boost/load Optimizer (KFLDRL, KFLDIMX, KFPBRK, KFURL, KFPRG) on ME7 or MED17 logs with optional dry_run or apply_to_draft. KFLDRL and KFLDIMX are Boost Control's proposal for boost_control_mode; without the argument it is the open car's saved choice, else Bosch PID. The result names it and boost_control_mode_source (argument, saved_choice or default).",
            properties = {
                prop("ldrxn_target", "number", "Target LDRXN load % (default 191)")
                prop("tolerance_mbar", "number", "Boost tracking tolerance mbar (default: car Setup MAP tolerance, else 30)")
                prop("min_throttle_pct", "number", "Minimum WOT throttle % (default: car Setup Min Throttle Angle, else 80)")
                prop("kfldimx_overhead_pct", "number", "KFLDIMX headroom % above KFLDRL (default 8)")
                prop("boost_control_mode", "string", "BOSCH (also BOSCH_LINEARIZED_PID, KFLDIMX) or FEED_FORWARD (also FEED_FORWARD_PRECONTROL, KFLDRL). Without it: the open car's saved choice, else BOSCH")
                prop("kfldimx_from_steady_duty", "boolean", "Take KFLDIMX from the duty the logs held on request and keep the file's KFLDRL, as the tick on Boost Control does (default false; no effect under FEED_FORWARD)")
                prop("invert_through_kfldrl", "boolean", "Take the file's KFLDRL as the linearization and work out KFLDIMX alone, upstream of it, as the tick on Boost Control does (default false; no effect under FEED_FORWARD)")
                prop("targets", "array", "Subset of maps to write (e.g. ['KFLDRL', 'KFLDIMX']); default all suggested")
                prop("apply_to_draft", "boolean", "Write suggested maps to the active draft BIN (default false)")
                prop("dry_run", "boolean", "Validate writes without modifying draft BIN (default false)")
            },
        )
        tool(
            name = "mxt_simulate",
            description = "Simulate calibration changes BEFORE flashing: 'plant' (50 Hz closed-loop Base vs Draft digital twin calibrated from logs), 'static' (4-link operating-point chain), or 'pid' (boost step transient).",
            properties = {
                prop("mode", "string", "plant (default, 50 Hz closed-loop Base vs Draft), static, or pid")
                prop("base_bin", "string", "Optional override base BIN path for plant comparison")
                prop("candidate_bin", "string", "Optional override candidate/draft BIN path")
                prop("start_rpm", "number", "Pull start RPM (default auto from logs)")
                prop("end_rpm", "number", "Pull end RPM (default auto from logs)")
                prop("baro_mbar", "number", "Ambient barometric pressure mbar")
                prop("iat_c", "number", "Intake air temperature °C")
                prop("gear", "integer", "Simulated gear (default auto from logs)")
                prop("map_switch", "string", "MED17 DS1 map-switch slot label (e.g. 'Gasoline 0', 'Ethanol 2'); plant mode default: the slot the logs ran in, else Gasoline 0")
                prop("ethanol_pct", "number", "What-If ethanol content override 0..100% for flex-fuel simulation")
                prop("injector_flow_ratio", "number", "What-If physical injector swap ratio (e.g. 1.36)")
                prop("target_load_pct", "number", "What-If max target load override %")
                prop("rpm", "number", "Operating RPM for static/pid mode")
                prop("load", "number", "Requested load % for static mode")
                prop("fupsrls", "number", "MED17 static-mode load/pressure conversion factor (%/hPa)")
                prop("pbrints_mbar", "number", "MED17 static-mode residual gas pressure offset (mbar)")
                prop("target_mbar", "number", "Target pressure mbar for pid mode")
                prop("start_mbar", "number", "Start pressure mbar for pid mode")
                prop("duration_sec", "number", "Duration sec for pid mode")
            },
        )
        tool(
            name = "mxt_write_map",
            description = "Directly edit a map's cells, scalar, scale factor, offset, or axes in the active draft BIN. Always runs shared-axis sibling resampling and BinWriter round-trip validation; refuses writes if no draft is open.",
            properties = {
                prop("map_name", "string", "Target table name")
                prop("address_hex", "string", "Optional hex address (e.g. 0x1dcf4) to disambiguate duplicate map names")
                prop("edits", "array", "List of cell edits: [{ row?, col?, x?, y?, value }]")
                prop("scalar_value", "number", "New value for a 1x1 scalar map")
                prop("scale_factor", "number", "Multiply every Z cell by this factor")
                prop("add_offset", "number", "Add this offset to every Z cell")
                prop("x_axis", "array", "Optional replacement X-axis breakpoints")
                prop("y_axis", "array", "Optional replacement Y-axis breakpoints")
                prop("z_values", "array", "Optional full 2D Z matrix replacement")
                prop("dry_run", "boolean", "Validate & preview byte/cell/shared-axis impacts without writing (default false)")
                prop("confirm_shared_axes", "boolean", "Resample & write shared-axis sibling maps atomically (default true)")
            },
            required = listOf("map_name"),
        )
        tool(
            name = "mxt_checksum",
            description = "Verify or fix Bosch ME7.1/ME7.5 flash checksums natively (calibration IEEE CRC32 blocks, Main ROM 32-bit word-sum + complement, and all 16 KB multipoint checksums). Refuses to mutate immutable base/revision BINs in place; fail-closed on RSA-signed or unsupported images.",
            properties = {
                prop("action", "string", "One of: verify (default), fix")
                prop("bin_path", "string", "Optional BIN file path (defaults to active open draft or loaded BIN)")
                prop("output_path", "string", "Optional destination path for action='fix' (defaults to in-place on open draft or standalone BIN)")
            },
        )
        tool(
            name = "mxt_export",
            description = "Export a calibration map CSV ('map_csv'), Virtual Dyno pull summary CSV ('dyno_csv'), or Optimizer XDF patch ('xdf_patch') to disk.",
            properties = {
                prop("kind", "string", "One of: map_csv, dyno_csv, xdf_patch")
                prop("output_path", "string", "Absolute destination file path")
                prop("map_name", "string", "Map name (required for kind='map_csv')")
                prop("units", "string", "imperial or metric (for kind='dyno_csv')")
            },
            required = listOf("kind", "output_path"),
        )
    }

    private fun JsonArrayBuilder.tool(
        name: String,
        description: String,
        properties: JsonObjectBuilder.() -> Unit,
        required: List<String> = emptyList(),
    ) {
        addJsonObject {
            put("name", name)
            put("description", description)
            putJsonObject("inputSchema") {
                put("type", "object")
                putJsonObject("properties", properties)
                if (required.isNotEmpty()) {
                    putJsonArray("required") { required.forEach { add(it) } }
                }
            }
        }
    }

    private fun JsonObjectBuilder.prop(name: String, type: String, description: String) {
        putJsonObject(name) {
            put("type", type)
            put("description", description)
        }
    }

    // ── Built-in Tuning Prompts ───────────────────────────────────────────

    private fun me7Prompt(goal: String): String = """
        You are tuning a Bosch ME7 ECU using TracQi MxT MCP tools.
        Goal: $goal

        Follow the Bosch ME7 Funktionsrahmen dependency order strictly:
        1. Inspect state & safety first: call `mxt_status`, `mxt_project(action='open_car')` or `mxt_load_ecu`, `mxt_logs(action='load')`, `mxt_logs(action='limits')`, and `mxt_dyno` to establish baseline WHP/WTQ/FATS/60–90 mph and check sensor saturation.
        2. Create a writable draft: `mxt_project(action='create_draft')`. NEVER attempt to modify flashed revisions directly.
        3. Calibrate in dependency order (previewing with `dry_run=true` when axes rescale):
           - Hardware & fueling foundation: `map_5120` (if upgraded MAP), `krkte`, `mlhfm` (closed-loop + open-loop w/ wideband).
           - Torque/load structure: `kfmiop` (auto-resamples shared `KFZWOP`/`KFZWOP2`/`KFMDS`) → `kfmirl` (exact inverse of `KFMIOP`).
           - Ignition & knock safety: `kfzw` (respect 8-bit 191.25% load ceiling unless 16-bit KFZW XDF is used; apply `apply_knock_retard=true` when logs show retard).
           - Throttle & boost control: `kfvpdksd`, `wdkugdn`, `ldrpid` (`KFLDRL`/`KFLDIMX`), and `mxt_optimize`.
        4. Simulate before finishing: call `mxt_simulate(mode='plant')` to compare Base vs Draft in the 50 Hz closed-loop digital twin and inspect `mxt_project(action='diff_draft')`.
        5. Present the exact diff, simulation delta, and safety checks to the user before calling `finish_draft`.
    """.trimIndent()

    private fun med17Prompt(goal: String): String = """
        You are tuning a Bosch MED17.1.62 (EA855 EVO / DS1) ECU using TracQi MxT MCP tools.
        Goal: $goal

        Follow this safe MED17 workflow:
        1. Open car/BIN + definitions (`.xdf`/`.kp`) and load DS1 logs via `mxt_logs(action='load')`.
        2. Check HPFP/LPFP rail droop via `mxt_logs(action='limits')` and baseline Virtual Dyno + ETs via `mxt_dyno`.
        3. Create a writable draft via `mxt_project(action='create_draft')`.
        4. Run `mxt_calibrate_med17`:
           - `fuel_trim` (closed-loop STFT/LTFT + optional `include_wot_wideband=true`, preview with `dry_run=true`, then batch-apply to active `rk_w` tables).
           - `dual_injection` (`rail_health`, `scale_injector`, `reverse_pfi_split` → `PFI_SPLIT_WARM`).
           - `kfmiop` → `kfmirl` → `kfzw` / `kfzwop` when raising load/boost ceilings.
        5. Validate Base vs Draft in `mxt_simulate(mode='plant')` and inspect `mxt_project(action='diff_draft')` before asking the user to finish/flash.
    """.trimIndent()

    private fun cohortPrompt(): String = """
        Use `mxt_aggregate_sets` to compare two or more multi-log cohorts (for example, 2.7T Engine logs vs 2.8T Engine logs, or Tune Set A vs Tune Set B):
        1. Configure vehicle specs (`tire_size`, `curb_weight_lb`, `drag_cd`, `final_drive_ratio`, `gear_ratios`, `drivetrain_loss_pct`) and custom `et_ranges` (e.g. `60–90 mph`, `FATS 4200–6500 RPM`, `60–130 mph`).
        2. Run `mxt_aggregate_sets` first with `correction_standard='UNCORRECTED'` and then with `correction_standard='SAE_J1349'` (`require_logged_data_for_sae=true`).
        3. Report Mean ± σ WHP, Crank HP, WTQ, custom ETs, Welch's t-test p-values, SAE data coverage (`sae_applied_pulls` vs `sae_missing_data_pulls`), and whether the performance change is statistically significant (`p < 0.05`).
    """.trimIndent()

    // ── JSON-RPC 2.0 Envelope Builders ────────────────────────────────────

    private fun jsonRpcResult(id: JsonElement, result: JsonElement): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun jsonRpcError(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }
}
