package agent

import kotlinx.serialization.json.*
import kotlin.math.round

/**
 * Clean, strict JSON helpers built on `kotlinx.serialization.json` for both the headless
 * [MxTAgentEngine], the stdio MCP server ([MxTMcpServer]), and the upgraded CLI (`--json`).
 */
internal object AgentJson {

    val pretty = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    val compact = Json {
        prettyPrint = false
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun num(v: Double?, decimals: Int? = null): JsonElement {
        if (v == null || !v.isFinite()) return JsonNull
        val clean = if (decimals != null) {
            val scale = Math.pow(10.0, decimals.toDouble())
            val r = round(v * scale) / scale
            if (r == -0.0) 0.0 else r
        } else {
            if (v == -0.0) 0.0 else v
        }
        return JsonPrimitive(clean)
    }

    fun doubleArrayJson(arr: DoubleArray, decimals: Int? = 3): JsonArray = buildJsonArray {
        for (v in arr) add(num(v, decimals))
    }

    fun doubleArrayJson(arr: Array<Double>, decimals: Int? = 3): JsonArray = buildJsonArray {
        for (v in arr) add(num(v, decimals))
    }

    fun matrixJson(grid: Array<Array<Double>>, decimals: Int? = 3, maxRows: Int = Int.MAX_VALUE): JsonArray = buildJsonArray {
        val limit = minOf(grid.size, maxRows)
        for (r in 0 until limit) {
            add(doubleArrayJson(grid[r], decimals))
        }
    }

    fun matrixJson(grid: Array<DoubleArray>, decimals: Int? = 3, maxRows: Int = Int.MAX_VALUE): JsonArray = buildJsonArray {
        val limit = minOf(grid.size, maxRows)
        for (r in 0 until limit) {
            add(doubleArrayJson(grid[r], decimals))
        }
    }

    // ── Argument Extractors ───────────────────────────────────────────────

    fun JsonObject.str(key: String): String? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    fun JsonObject.reqStr(key: String): String =
        str(key) ?: throw IllegalArgumentException("Missing required string parameter '$key'")

    fun JsonObject.dbl(key: String): Double? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.doubleOrNull

    fun JsonObject.reqDbl(key: String): Double =
        dbl(key) ?: throw IllegalArgumentException("Missing required numeric parameter '$key'")

    fun JsonObject.int(key: String): Int? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull
            ?: dbl(key)?.toInt()

    fun JsonObject.bool(key: String, default: Boolean = false): Boolean =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.booleanOrNull ?: default

    fun JsonObject.strList(key: String): List<String> =
        this[key]?.takeIf { it !is JsonNull }?.let { elem ->
            when (elem) {
                is JsonArray -> elem.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) }
                is JsonPrimitive -> listOfNotNull(elem.contentOrNull?.takeIf(String::isNotBlank))
                else -> emptyList()
            }
        } ?: emptyList()

    fun JsonObject.intList(key: String): List<Int> =
        this[key]?.takeIf { it !is JsonNull }?.let { elem ->
            when (elem) {
                is JsonArray -> elem.mapNotNull { it.jsonPrimitive.intOrNull ?: it.jsonPrimitive.doubleOrNull?.toInt() }
                is JsonPrimitive -> listOfNotNull(elem.intOrNull)
                else -> emptyList()
            }
        } ?: emptyList()

    fun JsonObject.dblList(key: String): List<Double> =
        this[key]?.takeIf { it !is JsonNull }?.let { elem ->
            when (elem) {
                is JsonArray -> elem.mapNotNull { it.jsonPrimitive.doubleOrNull }
                else -> emptyList()
            }
        } ?: emptyList()

    fun JsonObject.obj(key: String): JsonObject? =
        this[key]?.takeIf { it is JsonObject }?.jsonObject

    fun JsonObject.objList(key: String): List<JsonObject> =
        this[key]?.takeIf { it is JsonArray }?.jsonArray?.mapNotNull { it as? JsonObject } ?: emptyList()

    fun errorObj(message: String, code: String = "error"): JsonObject = buildJsonObject {
        put("ok", false)
        put("error", message)
        put("code", code)
    }

    fun okObj(block: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("ok", true)
        block()
    }
}
