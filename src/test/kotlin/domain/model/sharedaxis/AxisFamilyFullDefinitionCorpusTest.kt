package domain.model.sharedaxis

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.range.RangeAxes
import domain.model.range.RangeStorageKey
import ecu.registry.EcuModules
import org.junit.jupiter.api.Tag
import java.io.File
import java.io.FileInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The families against the full definitions of the private corpus: on every BIN of a variant, the copies the rule
 * finds are exactly the maps only the full definition lists on the ignition axis.
 */
@Tag("internal-fixture")
class AxisFamilyFullDefinitionCorpusTest {

    private val root = File(System.getProperty("mxt.internal.fixtures"))
    private val workflow = EcuModules.forPlatform(EcuPlatform.MED17).workflow

    private fun definitions(xdf: File): List<TableDefinition> =
        FileInputStream(xdf).use { XdfParser.parseToList(it).second }

    private fun variant(folder: String) = File(root, "mxt-fixtures/med17-test-data/example/med17/$folder")

    private fun ds1(folder: String) = definitions(File(variant(folder), "${folder}_normal.xdf"))

    private fun full(folder: String) = definitions(File(root, "med17/Big XDF/${folder}_big.xdf"))

    private fun bins(folder: String): List<File> =
        variant(folder).walkTopDown().filter { it.isFile && it.extension.equals("bin", ignoreCase = true) }
            .sortedBy { it.name }.toList()

    private fun tables(bin: File, definitions: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        FileInputStream(bin).use { BinParser.parseToList(it, definitions) }

    /** The two Range storages as the DS1 definition has them. */
    private fun axes(bin: File, ds1: List<TableDefinition>): List<AxisDefinition> {
        val rows = RangeAxes.find(workflow.range!!, ds1, tables(bin, ds1)).associateBy { it.spec.id }
        return listOf("ignition-load", "lambda-target-load").map { rows.getValue(it).storages.single().axis }
    }

    private fun families(bin: File, inUse: List<TableDefinition>, other: List<TableDefinition>? = null) = AxisFamilies(
        inUse = tables(bin, inUse),
        others = listOfNotNull(other?.let { DefinitionTables("full", "full", tables(bin, it)) }),
        bytes = bin.readBytes(),
        hasUnlistedCopies = workflow.unlistedCopiesOf!!,
    )

    private fun AxisFamily.addresses() = maps.map { it.definition.zAxis.address }.toSet()

    private class Counts(val ignition: Int, val lambda: Int)

    private fun assertCounts(folder: String, withFull: Counts, fullAlone: Counts) {
        val ds1 = ds1(folder)
        val full = full(folder)
        val bins = bins(folder)
        assertTrue(bins.isNotEmpty(), "$folder has no BIN")
        for (bin in bins) {
            val (ignition, lambda) = axes(bin, ds1)
            val label = "$folder ${bin.name}"
            val union = families(bin, ds1, full)
            assertEquals(withFull.ignition, union.on(ignition).mapCount, "$label ignition, DS1 and full")
            assertEquals(withFull.lambda, union.on(lambda).mapCount, "$label lambda target, DS1 and full")

            val alone = families(bin, full)
            val key = { axis: AxisDefinition ->
                tables(bin, full).asSequence().flatMap { sequenceOf(it.first.xAxis, it.first.yAxis) }
                    .filterNotNull().first { RangeStorageKey(axis).matches(it) }
            }
            assertEquals(fullAlone.ignition, alone.on(key(ignition)).mapCount, "$label ignition, full alone")
            assertEquals(fullAlone.lambda, alone.on(key(lambda)).mapCount, "$label lambda target, full alone")

            assertFoundAreFullOnly(label, families(bin, ds1).on(ignition), union.on(ignition))
        }
    }

    private fun assertFoundAreFullOnly(label: String, ds1Alone: AxisFamily, union: AxisFamily) {
        val found = ds1Alone.maps.filter { it.source is AxisMapSource.FoundCopy }
            .map { it.definition.zAxis.address }.toSet()
        val fullOnly = union.maps.filter { it.source is AxisMapSource.Definition }
            .map { it.definition.zAxis.address }.toSet()
        assertEquals(fullOnly, found, "$label: found copies against the maps only the full definition lists")
    }

    @Test
    fun `404E counts 88 and 26 with the full definition, 68 and 6 by the full definition alone`() =
        assertCounts("404E", Counts(88, 26), Counts(68, 6))

    @Test
    fun `404H counts 64 and 32 with the full definition, 44 and 12 by the full definition alone`() =
        assertCounts("404H", Counts(64, 32), Counts(44, 12))

    @Test
    fun `on the other variants with a full definition the found copies are the maps only it lists`() {
        val failures = mutableListOf<String>()
        for (folder in listOf("404A", "404G", "404J")) {
            val ds1 = ds1(folder)
            val full = full(folder)
            for (bin in bins(folder)) {
                runCatching {
                    val (ignition, lambda) = axes(bin, ds1)
                    val alone = families(bin, ds1)
                    val union = families(bin, ds1, full)
                    println(
                        "$folder ${bin.name}: ignition ${alone.on(ignition).mapCount}/${union.on(ignition).mapCount}, " +
                            "lambda target ${alone.on(lambda).mapCount}/${union.on(lambda).mapCount} (DS1/with full)",
                    )
                    assertFoundAreFullOnly("$folder ${bin.name}", alone.on(ignition), union.on(ignition))
                }.onFailure { failures += "$folder ${bin.name}: ${it.message?.take(400)}" }
            }
        }
        assertEquals(emptyList(), failures)
    }
}
