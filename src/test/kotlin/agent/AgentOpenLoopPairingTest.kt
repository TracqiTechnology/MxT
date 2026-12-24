package agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.OpenLoopPair
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `mxt_calibrate_me7` with `mlhfm` in open loop pairs the logs as the Open Loop screen does. */
class AgentOpenLoopPairingTest {
    private val stock = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    /** MLHFM is 512 words of 0.1 kg/h from here (`<EMBEDDEDDATA mmedaddress="0x14254">` in the XDF). */
    private val mlhfm = 0x14254

    private fun File.mlhfmKgH(bin: Int): Double = readBytes().let { b ->
        ((b[mlhfm + 2 * bin].toInt() and 0xFF) or ((b[mlhfm + 2 * bin + 1].toInt() and 0xFF) shl 8)) * 0.1
    }

    private val JsonObject.isOk get() = getValue("ok").jsonPrimitive.boolean

    /** Corrects MLHFM in a draft of the stock file from [me7Log] and the Zeitronix export; [decoy] is a wideband log loaded before the export. */
    private fun correct(tmp: File, me7Log: File, decoy: File? = null, check: (JsonObject, File) -> Unit) {
        for (f in listOf(stock, xdf, me7Log, OpenLoopPair.WIDEBAND_LOG)) assertTrue(f.isFile, "fixture missing: ${f.path}")
        val bin = stock.copyTo(File(tmp, "stock.bin"))
        val draft = File(tmp, "draft.bin")
        MxTAgentEngine(File(tmp, "store")).use { engine ->
            val loaded = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", xdf.absolutePath); put("bin_path", bin.absolutePath); put("platform", "ME7")
                put("create_draft", true); put("draft_path", draft.absolutePath)
            })
            assertTrue(loaded.isOk, "$loaded")
            val logs = engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("afr_path", (decoy ?: OpenLoopPair.WIDEBAND_LOG).absolutePath)
                putJsonArray("paths") { add(me7Log.absolutePath); if (decoy != null) add(OpenLoopPair.WIDEBAND_LOG.absolutePath) }
            })
            assertTrue(logs.isOk, "$logs")
            check(engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "mlhfm"); put("mode", "open"); put("mlofs_kgh", 0.0); put("apply_to_draft", true)
            }), draft)
        }
    }

    private fun assertCorrected(answer: JsonObject, draft: File) {
        assertTrue(answer.isOk, "$answer")
        // src/test/resources/closedloop/derive_closedloop_expected.py, "as recorded" (no MxT code); one word is 0.1 kg/h
        val expected = mapOf(180 to 99.434, 200 to 108.840, 300 to 314.744, 375 to 551.230, 400 to 648.592)
        for ((i, kgPerH) in expected) assertEquals(kgPerH, draft.mlhfmKgH(i), 0.101, "MLHFM[$i]")
    }

    @Test
    fun `MLHFM is corrected from the AFR the matching Zeitronix log read at the same time`(@TempDir tmp: File) =
        correct(tmp, OpenLoopPair.ME7_LOG, check = ::assertCorrected)

    @Test
    fun `the matching Zeitronix log is found among several`(@TempDir tmp: File) {
        // The export with the engine at 3000 rpm all along: 14.7,2341.5 becomes 14.7,3000.
        val decoy = File(tmp, "decoy_zeitronix.csv").apply {
            writeText(OpenLoopPair.WIDEBAND_LOG.readLines(Charsets.ISO_8859_1).joinToString("\r\n") { line ->
                val cells = line.split(',').toMutableList()
                if (line.startsWith("05:") && cells.size > 2) cells[2] = "3000"
                cells.joinToString(",")
            }, Charsets.ISO_8859_1)
        }
        correct(tmp, OpenLoopPair.ME7_LOG, decoy, ::assertCorrected)
    }

    @Test
    fun `a Zeitronix log of another drive is refused by name and nothing is written`(@TempDir tmp: File) =
        correct(tmp, File("example/me7/logs/me7/me7logger.csv")) { answer, draft ->
            assertFalse(answer.isOk, "$answer")
            val reason = Regex("me7logger\\.csv: [1-9]\\d* open-loop pulls, zeitronix\\.csv: (RPM differs by \\d+ rpm|the logs don't overlap)\\.")
            assertTrue(reason.containsMatchIn("$answer"), "$answer")
            assertContentEquals(stock.readBytes(), draft.readBytes())
        }
}
