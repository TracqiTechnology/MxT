package replay

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectPlatforms
import domain.model.platform.CalibrationPlatform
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
        for (pair in pairs) {
            val family = EcuPlatform.entries.single { it.name.equals(pair.platform, ignoreCase = true) }
            val definitions = if (pair.isKp) CarDefinitions(kp = pair.xdf.absolutePath)
                else CarDefinitions(xdf = pair.xdf.absolutePath)
            val car = Car(
                id = "audit", customerId = "audit", name = pair.label, family = family,
                definitions = definitions, workingBin = pair.bin.absolutePath, createdAt = "",
            )
            val detected = ProjectPlatforms.resolve(car)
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
        println("Lost writes (${lost.size}):")
        lost.forEach(::println)
        assertTrue(BinSweepPairs.all.isNotEmpty() && RealCars.corpus.isNotEmpty())
    }
}
