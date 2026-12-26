package replay

import data.adapter.FileBinWriteGateway
import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.draft.WriteTarget
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.model.optimizer.OptimizerCalculator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.registry.EcuModules
import ecu.api.EcuOptimizerAdapter
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

/**
 * #170 on the 551M with a flat 191 % target: the words KFMIOP and KFMIRL take in the file are
 * [OptimizerKfmiopLiterals]'s, derived from the CSV rows, the XDF text and the BIN bytes.
 */
class OptimizerKfmiopLiteralsTest {

    private val pair = OptimizerW9.me7Pairs.single { it.label == "551M stock" }
    private val definitions get() = ReplayFixtures.file(pair.xdf).inputStream().use { XdfParser.parseToList(it).second }
    private val stockFile get() = ReplayFixtures.file(pair.bin)

    /** The analysis of the stock BIN and the W9 logs with a flat 191 % target, and the two maps it read. */
    private fun analyze(): Triple<OptimizerCalculator.OptimizerResult, TableDefinition, TableDefinition> {
        val definitions = definitions
        val tables = stockFile.inputStream().use { BinParser.parseToList(it, definitions) }
        val kfmiop = tables.single { it.first.zAxis.address == OptimizerW9.ME7_KFMIOP.z }
        val kfmirl = tables.single { it.first.zAxis.address == OptimizerKfmiopWrites.ME7_KFMIRL.z }

        val module = EcuModules.forPlatform(EcuPlatform.ME7)
        val headers = LogHeaderConfig.fromMaps(
            me7Overrides = EcuCalibrationSnapshot.defaultProfileFor(EcuPlatform.ME7)!!.logHeaders
        )
        val logs = module.logs.parseOptimizerLogs(
            files = pair.logs.map { ReplayFixtures.file(it) }, label = "pulls", minThrottleAngle = 80.0, headers = headers
        )
        val gateway = FileBinWriteGateway(
            writeTargetFlow = MutableStateFlow(WriteTarget.Refused("read only")),
            knownDefinitionsProvider = { definitions },
        )
        val result = assertNotNull(
            module.optimizer.analyze(
                EcuOptimizerAdapter.AnalysisRequest(
                    values = logs.me7FormatValues,
                    kfmiopMap = kfmiop.second,
                    kfmiopDefinition = kfmiop.first,
                    kfmirlMap = kfmirl.second,
                    kfmirlDefinition = kfmirl.first,
                    ldrxnTarget = 191.0,
                    kfmiopMaxEncodable = gateway.encodableRange(kfmiop.first.zAxis)?.endInclusive,
                    allTables = tables,
                )
            )
        )
        return Triple(result, kfmiop.first, kfmirl.first)
    }

    @Test
    fun `a flat 191 percent target writes the derived KFMIOP and KFMIRL words`(@TempDir dir: File) {
        val (result, kfmiop, kfmirl) = analyze()

        // The mass-air-flow peak of these logs, as [OptimizerChain] derives it; the screen only lists limits reached.
        assertEquals(509.223, result.mechanicalLimits.mafMaxValue, 0.0005)

        // The rows that would not fit are named, with the maximum the word holds.
        val named = result.warnings.mapNotNull { Regex("KFMIOP row ([0-9.]+) rpm left unchanged.*").find(it) }
        assertEquals(OptimizerKfmiopWrites.scaledNotFit.map { it.rpm }, named.map { it.groupValues[1].toDouble() })
        assertTrue(named.all { "100.006" in it.value }, named.joinToString { it.value })

        val written = stockFile.copyTo(File(dir, "written.bin"))
        BinWriter.writeBatch(
            written,
            listOf(
                kfmiop to assertNotNull(result.suggestedMaps.kfmiop, "KFMIOP").suggested,
                kfmirl to assertNotNull(result.suggestedMaps.kfmirl, "KFMIRL").suggested,
            ),
            knownDefinitions = definitions,
        )
        OptimizerKfmiopWrites.assertMe7KfmiopWords("KFMIOP words", written.readBytes())
        OptimizerKfmiopWrites.assertMe7KfmirlWords("KFMIRL words", stockFile.readBytes(), written.readBytes())
    }

    /**
     * #171: KFMIRL is the KFMIRL-screen inverse of KFMIOP. A KFMIRL row whose bracketing KFMIOP rows the logs
     * leave alone keeps the BIN's values (stock Bosch data: the inverse of the stock KFMIOP), within 0.05 % load;
     * the 7000 rpm row lies above KFMIOP's last rpm and stays exactly as the BIN has it. The old index-paired cubic
     * inverse paired 7000 rpm with KFMIOP's 6520 row (+5..16 points) and deviated up to 1.6 points in range.
     */
    @Test
    fun `KFMIRL suggestion is the BIN's where KFMIOP is not scaled and above its last rpm`() {
        val shown = assertNotNull(analyze().first.suggestedMaps.kfmirl, "KFMIRL").suggested.zAxis
        val unscaled = OptimizerKfmiopLiterals.kfmirl.withIndex().filter { !it.value.bracketScaled }
        assertTrue(unscaled.size >= 10, "the oracle leaves at least ten KFMIRL rows unscaled: ${unscaled.size}")
        val wrong = unscaled.flatMap { (r, row) ->
            val tolerance = if (row.bracket.isEmpty()) 0.006 else 0.05
            row.stock.indices.mapNotNull { c ->
                val error = abs(shown[r][c] - row.stock[c])
                if (error <= tolerance) null
                else "KFMIRL (${row.rpm} rpm, col $c) is ${shown[r][c]}, BIN ${row.stock[c]}"
            }
        }
        assertTrue(wrong.isEmpty(), "KFMIRL suggestion differs from the BIN where KFMIOP is not scaled:\n" +
            wrong.take(12).joinToString("\n"))
    }
}
