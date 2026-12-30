package agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What `mxt_optimize` reads from a MED17 log. The logs and the definition are written here. */
class AgentOptimizeMed17LogTest {

    private val columns = "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Load rel(rl_w) (%),Load tgt(rlsol_w) (%)," +
        "Pres intake manifold abs(psrg_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Pres atmo(pu_w) (hPa),WGDC(tvldste_w) (%)"

    private fun log(dir: File, name: String, header: String, vararg rows: String) =
        File(dir, name).apply {
            parentFile.mkdirs()
            writeText("DS1 firmware:test,MED17\n$header\n${rows.joinToString("\n")}\n")
        }

    /** Two full-throttle rows without pvdg1_w: the manifold pressure is 29.5 and 14.75 hPa short of the target. */
    private fun psrgLog(dir: File, name: String = "manifold_pressure_only.csv") = log(
        dir, name, columns,
        "0.0,3600,99.0,180.0,185.0,2210.5,2240.0,1005.0,62.0",
        "0.1,4200,99.0,192.0,195.0,2315.25,2330.0,1005.0,66.0",
    )

    private fun optimize(dir: File, vararg logs: File): JsonObject {
        val definition = File(dir, "one_table.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.70">
                  <XDFHEADER>
                    <deftitle>OneTable</deftitle>
                    <DEFAULTS datasizeinbits="16" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1" flags="0x0">
                    <title>Unused</title>
                    <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x10" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val bin = File(dir, "blank.bin").apply { writeBytes(ByteArray(256)) }
        return MxTAgentEngine(File(dir, "store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", definition.absolutePath)
                put("bin_path", bin.absolutePath)
                put("platform", "MED17")
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("paths", JsonArray(logs.map { JsonPrimitive(it.absolutePath) }))
            })["ok"]!!.jsonPrimitive.boolean)
            engine.callTool("mxt_optimize", buildJsonObject { put("dry_run", true) })
        }
    }

    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.double

    @Test
    fun `mxt_optimize takes psrg_w as the actual boost where the log has no pvdg1_w`(@TempDir dir: File) {
        val result = optimize(dir, psrgLog(dir))

        assertTrue(result.getValue("ok").jsonPrimitive.boolean, result.toString())
        assertEquals(2, result.getValue("wot_samples").jsonPrimitive.int)
        assertEquals(29.5, result.number("max_boost_error_mbar"), 0.05)
        assertEquals((29.5 + 14.75) / 2, result.number("mean_abs_boost_error_mbar"), 0.05)
    }

    @Test
    fun `mxt_optimize refuses a log without requested load and reads the complete one beside it`(@TempDir dir: File) {
        val incomplete = log(
            dir, "no_requested_load.csv", columns.replace(",Load tgt(rlsol_w) (%)", ""),
            "0.0,3500,99.0,160.0,2100.0,2150.0,1000.0,65.0",
            "0.1,4000,99.0,175.0,2200.0,2250.0,1000.0,70.0",
        )

        val alone = optimize(dir, incomplete)
        assertFalse(alone.getValue("ok").jsonPrimitive.boolean, alone.toString())
        val refusal = alone.getValue("error").jsonPrimitive.content
        assertTrue("No usable log data" in refusal && incomplete.name in refusal && "rlsol_w" in refusal, refusal)

        val both = optimize(dir, incomplete, psrgLog(dir))
        assertTrue(both.getValue("ok").jsonPrimitive.boolean, both.toString())
        assertEquals(2, both.getValue("wot_samples").jsonPrimitive.int, "only the complete log's rows are read")
        val missingLoad = "Required optimizer headers were not found: rlsol_w or rlmds_w"
        val warnings = both.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(
            listOf("Skipped 1 incomplete log(s): ${incomplete.name} ($missingLoad)"),
            warnings.filter { it.startsWith("Skipped ") },
        )

        val completeCopy = psrgLog(dir, "revisions/R0/logs/pull.csv")
        val incompleteCopy = incomplete.copyTo(File(dir, "revisions/R1/logs/pull.csv"))
        val duplicate = optimize(dir, completeCopy, incompleteCopy)
        assertTrue(duplicate.getValue("ok").jsonPrimitive.boolean, "$duplicate")
        assertEquals(2, duplicate.getValue("wot_samples").jsonPrimitive.int)
        val skipped = duplicate.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }.single { it.startsWith("Skipped ") }
        assertEquals("Skipped 1 incomplete log(s): R1/pull.csv ($missingLoad)", skipped)
        assertFalse("R0/pull.csv" in skipped, skipped)
        assertFalse(dir.absolutePath in skipped, skipped)
    }
}
