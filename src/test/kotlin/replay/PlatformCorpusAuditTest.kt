package replay

import data.model.EcuPlatform
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectPlatforms
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import support.RequiresPrivateTestData
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

@Tag("real-tune")
@RequiresPrivateTestData
class PlatformCorpusAuditTest {
    @Test
    fun `report platforms and write eligibility across the full inventory`() {
        assumeTrue(BinSweepPairs.full && System.getProperty("mxt.tune.cars") == "all", "The platform audit needs the full inventory")
        val pairs = BinSweepPairs.all + RealCars.corpus
        val changed = mutableListOf<String>()
        val lost = mutableListOf<String>()
        val contradictions = mutableListOf<String>()
        val med17BinaryJudgments = mutableListOf<String>()
        for (pair in pairs) {
            val family = EcuPlatform.entries.single { it.name.equals(pair.platform, ignoreCase = true) }
            val definitions = if (pair.isKp) CarDefinitions(kp = pair.xdf.absolutePath)
                else CarDefinitions(xdf = pair.xdf.absolutePath)
            val car = Car(
                id = "audit", customerId = "audit", name = pair.label, family = family,
                definitions = definitions, workingBin = pair.bin.absolutePath, createdAt = "",
            )
            val detected = ProjectPlatforms.resolve(car)
            if (family == EcuPlatform.MED17) med17BinaryJudgments += "${pair.label}: ${detected.pair.binary}"
            if (family == EcuPlatform.ME7 && detected.pair.binary == CalibrationPlatform.CANNOT_TELL) {
                val tables = if (pair.isKp) KpDefinitionAdapter.toTableDefinitions(KpHintParser.parseFileDefinitions(pair.xdf))
                    else pair.xdf.inputStream().use { XdfParser.parseToList(it).second }
                val withoutMapSlope = tables.filterNot { it.tableName.contains("DSLGRAD", ignoreCase = true) }
                if (tables.size != withoutMapSlope.size &&
                    CalibrationPlatformService.binary(family, pair.bin, withoutMapSlope) == CalibrationPlatform.STOCK
                ) contradictions += pair.label
            }
            if (RealCars.isBig(pair)) {
                assertEquals(CalibrationPlatform.STOCK, detected.pair.definition, "${pair.label} definition")
            }
            // Inventory rows are imported into fresh car.json files without manually changing
            // the old ME7 toggle or the old MED17 strategy selection.
            val (before, after) = when (family) {
                EcuPlatform.ME7 -> CalibrationPlatform.STOCK to if (detected.hack5120) CalibrationPlatform.ME7_5120 else CalibrationPlatform.STOCK
                EcuPlatform.MED17 -> CalibrationPlatform.MED17_DS1 to detected.effectiveMed17Binary
                else -> CalibrationPlatform.CANNOT_TELL to detected.pair.binary
            }
            if (after != before) changed += "$family ${pair.label}: $before → $after"
            if (family == EcuPlatform.MED17 && detected.effectiveMed17Binary == CalibrationPlatform.STOCK &&
                detected.pair.definition == CalibrationPlatform.MED17_DS1
            ) lost += "$family ${pair.label}: DS1 switch writes"
        }
        println("Platform corpus rows: ${pairs.size}")
        println("Platform changes (${changed.size}):")
        changed.forEach(::println)
        println("ME7 rows with stock pressure maps and halved DSLGRAD (${contradictions.size}):")
        contradictions.forEach(::println)
        println("Lost writes (${lost.size}):")
        lost.forEach(::println)
        println("MED17 binary judgments (${med17BinaryJudgments.size}):")
        med17BinaryJudgments.forEach(::println)
        assertTrue(BinSweepPairs.all.isNotEmpty() && RealCars.corpus.isNotEmpty())
    }
}
