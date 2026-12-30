package domain.model.kfzw

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.model.med17.rows.CamPosition
import domain.model.med17.rows.FlapPosition
import domain.model.med17.rows.StockBaseMap
import domain.model.med17.rows.ValveLift
import domain.model.sharedaxis.AxisFamilies
import ecu.registry.EcuModules
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The stock base ignition maps of the DAZA and DNWA full definitions. At full load, both cams at target and the flap
 * open, DAZA has one map in each of five injection modes and three markets, DNWA in three modes.
 */
@Tag("internal-fixture")
@RequiresPrivateTestData
class Med17StockIgnitionCorpusTest {

    private val module = EcuModules.forPlatform(EcuPlatform.MED17)

    private class Found(val all: Int, val fullLoadFirstLift: Int, val fullLoadSpecialLift: Int, val states: Int)

    private fun found(variant: String, listed: (TableDefinition) -> Boolean = { true }): Pair<Found, StockIgnitionMaps> {
        val xdf = File(System.getProperty("mxt.internal.fixtures"), "med17/Big XDF/${variant}_big.xdf")
        val bin = PrivateTestData.file("example/med17/$variant/MED17_1_62_STOCK.bin")
        val definitions = FileInputStream(xdf).use { XdfParser.parseToList(it).second }.filter(listed)
        val tables = FileInputStream(bin).use { BinParser.parseToList(it, definitions) }
        val families = AxisFamilies(
            inUse = tables, others = emptyList(), bytes = bin.readBytes(),
            hasUnlistedCopies = module.workflow.unlistedCopiesOf!!,
        )
        val stock = assertNotNull(Med17StockIgnition.discover(module.writeTargetPolicy, tables, families))
        fun fullLoad(lift: ValveLift) = stock.maps.count {
            it.state == StockBaseMap(CamPosition.TARGET, CamPosition.TARGET, FlapPosition.OPEN, lift)
        }
        return Found(stock.maps.size, fullLoad(ValveLift.FIRST), fullLoad(ValveLift.SECOND), stock.maps.map { it.state }.toSet().size) to stock
    }

    private fun assertMaps(variant: String, all: Int, fullLoad: Int) {
        val (found, _) = found(variant)
        assertEquals(16, found.states, "$variant cam, flap and lift states")
        assertEquals(fullLoad, found.fullLoadFirstLift, "$variant full load, first lift")
        assertEquals(fullLoad, found.fullLoadSpecialLift, "$variant full load, special lift")
        assertEquals(all, found.all, "$variant maps")
    }

    @Test
    fun `DAZA holds 68 base maps, 15 of them at full load for each lift`() = assertMaps("404E", all = 68, fullLoad = 15)

    @Test
    fun `DNWA holds 44 base maps, 9 of them at full load for each lift`() = assertMaps("404H", all = 44, fullLoad = 9)

    /**
     * In the 404E stock BIN the third market map holds what the first does, and the second differs from it. With only
     * the first listed, the third is found and written, and the second is left alone and counted.
     */
    @Test
    fun `a market copy a definition leaves out is taken only where the file holds it like the listed map`() {
        val secondOrThirdMarket = Regex("""_GM\[[12]\]""")
        val (found, stock) = found("404E") { !secondOrThirdMarket.containsMatchIn(it.tableName + " " + it.tableDescription) }

        val copies = stock.maps.filter { it.copyOf != null }
        assertEquals(10, copies.size, "five injection modes, both lifts")
        assertEquals(setOf("[2]"), copies.map { it.name.takeLast(3) }.toSet())
        assertEquals(10, stock.missingCopies)
        assertEquals(10, found.fullLoadFirstLift)
        assertEquals(58, found.all)
    }
}
