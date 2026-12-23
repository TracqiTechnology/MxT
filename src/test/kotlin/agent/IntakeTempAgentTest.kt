package agent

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
import replay.RawXdf
import replay.SweepOracles
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `mxt_calibrate_me7` with `intake_temp`, read back from the draft's bytes; IntakeTempCalibratorTest derives the numbers. */
class IntakeTempAgentTest {
    private val stock = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    private fun <T> onStock(tmp: File, definition: File = xdf, platform: String = "ME7", test: (MxTAgentEngine, File) -> T): T {
        val bin = stock.copyTo(File(tmp, "stock.bin"))
        val draft = File(tmp, "draft.bin")
        return MxTAgentEngine(File(tmp, "store")).use { engine ->
            val loaded = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", definition.absolutePath); put("bin_path", bin.absolutePath); put("platform", platform)
                put("create_draft", true); put("draft_path", draft.absolutePath)
            })
            assertTrue(loaded.ok, "$loaded")
            test(engine, draft)
        }
    }

    private val JsonObject.ok get() = this["ok"]!!.jsonPrimitive.boolean
    private fun MxTAgentEngine.intakeTemp(peak: Double? = null, apply: Boolean = false) = callTool("mxt_calibrate_me7", buildJsonObject {
        put("calculator", "intake_temp"); put("apply_to_draft", apply); if (peak != null) put("peak_load_pct", peak)
    })

    @Test
    fun `intake_temp reports the cold requests and writes them to the draft`(@TempDir tmp: File) = onStock(tmp) { engine, draft ->
        val looked = engine.intakeTemp()
        assertTrue(looked.ok, "$looked")
        val at5000 = looked["cold_requests"]!!.jsonArray.map { it.jsonObject }.single { it["rpm"]!!.jsonPrimitive.double == 5000.0 }
        fun value(key: String) = at5000[key]!!.jsonPrimitive.double
        assertEquals(135.0, value("full_load_pct"), 0.06)
        assertEquals(1570.0, value("full_load_mbar_at_reference"), 1.0)
        assertEquals(127.6, value("cold_load_pct"), 0.06)
        assertEquals(1388.0, value("cold_mbar"), 1.0)
        assertEquals(145.25, value("proposed_cold_load_pct"), 0.06)
        assertEquals("same boost", at5000["limited_by"]!!.jsonPrimitive.content)
        assertContentEquals(stock.readBytes(), draft.readBytes(), "looking writes nothing")

        val applied = engine.intakeTemp(peak = 137.0, apply = true)
        assertTrue(applied.ok && applied["write_result"]!!.jsonObject.ok, "$applied")
        val raw = RawXdf(xdf)
        val kftarx = raw.tables.first { it.name == "KFTARX" }
        val ldiata = raw.tables.first { it.name == "LDIATA" }
        val now = draft.readBytes()
        assertEquals(137.0 / 135.003, kftarx.z.values(now)[6][0], 6e-5)
        assertEquals(1.0, kftarx.z.values(now)[4][0], 1e-9)
        assertTrue(ldiata.z.values(now).flatten()[0] < -4.0)
        assertTrue(SweepOracles.nonChecksumChangedOffsets(stock.readBytes(), now).all { it in kftarx.z.bytes!! || it in ldiata.z.bytes!! })
    }

    @Test
    fun `intake_temp refuses what it cannot answer and leaves the draft alone`(@TempDir tmp: File) {
        onStock(File(tmp, "peak")) { engine, draft ->
            val low = engine.intakeTemp(peak = 20.0, apply = true)
            assertTrue(!low.ok && "50 to 480" in "$low", "$low")
            assertContentEquals(stock.readBytes(), draft.readBytes())
        }
        onStock(File(tmp, "axis"), File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")) { engine, draft ->
            val axis = engine.intakeTemp(apply = true)
            assertTrue(!axis.ok && "0x15FD8" in "$axis", "$axis")
            assertContentEquals(stock.readBytes(), draft.readBytes())
        }
        onStock(File(tmp, "family"), platform = "MED9") { engine, draft ->
            val family = engine.intakeTemp(apply = true)
            assertTrue(!family.ok && "ME7" in "$family", "$family")
            assertContentEquals(stock.readBytes(), draft.readBytes())
        }
    }
}
