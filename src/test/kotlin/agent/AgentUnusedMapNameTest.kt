package agent

import data.model.EcuPlatform
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.RecordedProfileLogCar
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #693: a calculator that takes no map name refuses one, as it refuses an address. */
class AgentUnusedMapNameTest {

    private val refusal = "map_name is not used by this calculator."

    @Test
    fun `ME7 calculators that take no map name refuse one and leave the draft alone`(@TempDir dir: File) =
        checkRefused(
            dir, EcuPlatform.ME7,
            listOf("plsol", "ldrpid", "map_5120", "intake_temp", "torque_monitor", "protection").map { it to null },
        )

    @Test
    fun `MED17 calculators that take no map name refuse one and leave the draft alone`(@TempDir dir: File) =
        checkRefused(
            dir, EcuPlatform.MED17,
            listOf("fuel_trim", "ldrpid", "plsol", "dual_injection", "pfi_split").map { it to null } +
                listOf("reverse_pfi_split", "auto_tune_from_log", "rail_health").map { "dual_injection" to it },
        )

    @Test
    fun `ME7 calculators that take a map name look that name up`(@TempDir dir: File) =
        checkNamed(
            dir, EcuPlatform.ME7,
            listOf("krkte", "mlhfm", "kfmiop", "kfmirl", "kfzw", "kfzwop", "kfvpdksd", "wdkugdn", "fkkvs")
                .map { it to null },
        )

    @Test
    fun `MED17 calculators that take a map name look that name up`(@TempDir dir: File) =
        checkNamed(
            dir, EcuPlatform.MED17,
            listOf("krkate", "krkte", "kfmiop", "kfmirl", "kfzw", "kfzwop").map { it to null } +
                listOf("dual_injection" to "scale_injector", "pfi_split" to "scale_injector"),
        )

    @Test
    fun `a blank map name is no name`(@TempDir dir: File) = withDraft(dir, EcuPlatform.ME7) { engine, _ ->
        for (calculator in listOf("plsol", "fkkvs")) {
            val unnamed = engine.calibrate(EcuPlatform.ME7, calculator, null) {}
            val blank = engine.calibrate(EcuPlatform.ME7, calculator, null) { put("map_name", "  ") }
            assertEquals(unnamed, blank, calculator)
        }
    }

    private fun checkRefused(dir: File, family: EcuPlatform, calls: List<Pair<String, String?>>) =
        withDraft(dir, family) { engine, draft ->
            val before = draft.readBytes()
            for ((calculator, action) in calls) {
                val result = engine.calibrate(family, calculator, action) {
                    put("map_name", "KFMIOP")
                    put("apply_to_draft", true)
                }
                assertEquals(false, result.getValue("ok").jsonPrimitive.boolean, "$calculator $action $result")
                assertEquals(refusal, result["error"]?.jsonPrimitive?.content, "$calculator $action")
                assertContentEquals(before, draft.readBytes(), "$calculator $action")
            }
        }

    private fun checkNamed(dir: File, family: EcuPlatform, calls: List<Pair<String, String?>>) =
        withDraft(dir, family) { engine, _ ->
            for ((calculator, action) in calls) {
                val result = engine.calibrate(family, calculator, action) {
                    put("map_name", "NO_SUCH_MAP")
                    put("target_max_load", 200.0)
                    put("old_flow_cc", 700.0)
                    put("new_flow_cc", 1050.0)
                }
                assertEquals("Map not found: NO_SUCH_MAP", result["error"]?.jsonPrimitive?.content, "$calculator $action $result")
            }
        }

    private fun withDraft(dir: File, family: EcuPlatform, check: (MxTAgentEngine, File) -> Unit) {
        val fixture = RecordedProfileLogCar(dir, family)
        MxTAgentEngine(storeRoot = fixture.root).use { engine ->
            engine.call("mxt_project") { put("action", "open_car"); put("car_id", fixture.car.id) }
            val draft = engine.call("mxt_project") { put("action", "create_draft"); put("from_revision", 0) }
            check(engine, File(draft.getValue("draft_bin").jsonPrimitive.content))
        }
    }

    private fun MxTAgentEngine.calibrate(
        family: EcuPlatform,
        calculator: String,
        action: String?,
        args: JsonObjectBuilder.() -> Unit,
    ): JsonObject = callTool(
        if (family == EcuPlatform.ME7) "mxt_calibrate_me7" else "mxt_calibrate_med17",
        buildJsonObject {
            put("calculator", calculator)
            action?.let { put("sub_action", it) }
            args()
        },
    )

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit) =
        callTool(tool, buildJsonObject(args)).also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }
}
