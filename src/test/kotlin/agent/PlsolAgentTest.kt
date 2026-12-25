package agent

import data.model.EcuPlatform
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The agent's `plsol` calculator gives the pressures of the PLSOL page. */
class PlsolAgentTest {

    private fun at150(dir: File, platform: EcuPlatform, vararg args: Pair<String, Any>): JsonObject =
        MxTAgentEngine(File(dir, "store")).use { engine ->
            engine.platform = platform
            val result = engine.callTool("mxt_calibrate_${platform.name.lowercase()}", buildJsonObject {
                put("calculator", "plsol")
                for ((key, value) in args) if (value is Boolean) put(key, value) else put(key, value as Double)
            })
            assertTrue(result["ok"]!!.jsonPrimitive.boolean, "$result")
            result["points"]!!.jsonArray.map { it.jsonObject }.single { it.number("load_pct") == 150.0 }
        }

    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.double

    /**
     * ME7 Funktionsrahmen l.130334-130337 at the tool's defaults, 1013 hPa, 25 °C, KFURL 0.106: evtmod = 25 + 71 * 0.02 =
     * 26.42, ftbr = 273 / 299.42 * 698.425 / 731.334 = 0.870734, (150 / (0.106 * ftbr) + 70) / 1.016 = 1668.5 hPa.
     * vpsspls_w is 1 with the throttle open under boost, so the fixed 1.016 has no place in it (#299).
     */
    @Test
    fun `ME7 pressures have no fixed vpsspls`(@TempDir dir: File) {
        val point = at150(dir, EcuPlatform.ME7)
        assertEquals(1668.5, point.number("abs_pressure_mbar"), 0.051)
        assertEquals(9.51, point.number("rel_boost_psi"), 0.0051, "(1668.5 - 1013) * 0.0145038")
    }

    @Test
    fun `MED17 pressures are psrs_w, and follow the inputs when the KFURL model is asked for`(@TempDir dir: File) {
        val native = at150(dir, EcuPlatform.MED17, "fupsrls" to 0.1037, "pbrints_mbar" to 40.0)
        assertEquals(1486.5, native.number("abs_pressure_mbar"), 0.051, "150 / 0.1037 + 40")

        // 1000 hPa, 30 °C, KFURL 0.110: evtmod 31.32, ftbr = 273 / 304.32 * 703.425 / 731.334 = 0.862846,
        // (150 / (0.110 * ftbr) + 70 * 1000 / 1013) / 1.016 = 1623.5 hPa.
        val kfurl = at150(
            dir, EcuPlatform.MED17, "use_native_med17_model" to false, "baro_mbar" to 1000.0, "iat_c" to 30.0, "kfurl" to 0.110,
        )
        assertEquals(1623.5, kfurl.number("abs_pressure_mbar"), 0.051)
    }
}
