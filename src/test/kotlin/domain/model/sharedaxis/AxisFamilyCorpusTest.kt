package domain.model.sharedaxis

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.range.RangeAxes
import ecu.registry.EcuModules
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How many maps go with the ignition and the lambda target load axis on the private MED17 stock files, with the DS1
 * definition alone: the handoff's counts. The names of the gaps the copy rule rejects are printed, not asserted.
 */
@RequiresPrivateTestData
class AxisFamilyCorpusTest {

    private val workflow = EcuModules.forPlatform(EcuPlatform.MED17).workflow

    private fun definitions(folder: String): List<TableDefinition> =
        FileInputStream(PrivateTestData.file("example/med17/$folder/${folder}_normal.xdf"))
            .use { XdfParser.parseToList(it).second }

    private fun stock(folder: String): File = PrivateTestData.file("example/med17/$folder/MED17_1_62_STOCK.bin")

    private fun tables(bin: File, definitions: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        FileInputStream(bin).use { BinParser.parseToList(it, definitions) }

    private fun families(bin: File, inUse: List<TableDefinition>, others: List<DefinitionTables> = emptyList()) =
        AxisFamilies(
            inUse = tables(bin, inUse),
            others = others,
            bytes = bin.readBytes(),
            hasUnlistedCopies = workflow.unlistedCopiesOf!!,
        )

    /** The storage of the Range row [id] as the definition in use has it. */
    private fun axis(bin: File, definitions: List<TableDefinition>, id: String): AxisDefinition =
        RangeAxes.find(workflow.range!!, definitions, tables(bin, definitions))
            .single { it.spec.id == id }.storages.single().axis

    private fun AxisFamily.found() = maps.count { it.source is AxisMapSource.FoundCopy }

    private fun assertCounts(folder: String, ignitionListed: Int, ignitionFound: Int, lambda: Int) {
        val bin = stock(folder)
        val definitions = definitions(folder)
        val families = families(bin, definitions)

        val ignition = families.on(axis(bin, definitions, "ignition-load"))
        val target = families.on(axis(bin, definitions, "lambda-target-load"))

        println("$folder rejected gaps: ${ignition.gaps.map { "after '${it.after.tableName}' at 0x${it.address.toString(16)}" }}")
        val listing = { family: AxisFamily ->
            family.maps.joinToString("\n") { "${it.definition.tableName} 0x${it.definition.zAxis.address.toString(16)} ${it.source.javaClass.simpleName}" }
        }
        assertEquals(ignitionListed + ignitionFound, ignition.mapCount, "$folder ignition\n${listing(ignition)}")
        assertEquals(ignitionFound, ignition.found(), "$folder found ignition\n${listing(ignition)}")
        assertEquals(lambda, target.mapCount, "$folder lambda target\n${listing(target)}")
        assertEquals(0, target.found(), "$folder lambda target copies")
    }

    @Test
    fun `404E counts 88 ignition maps, 20 of them found, and 24 lambda target maps`() = assertCounts("404E", 68, 20, 24)

    @Test
    fun `404H counts 64 ignition maps, 12 of them found, and 32 lambda target maps`() = assertCounts("404H", 52, 12, 32)

    @Test
    fun `the definition of other software adds no map and is named`() {
        val bin = stock("404E")
        val own = definitions("404E")
        val other = DefinitionTables("404H", "404H", tables(bin, definitions("404H")))

        val alone = families(bin, own)
        val beside = families(bin, own, listOf(other))

        for (id in listOf("ignition-load", "lambda-target-load")) {
            val storage = axis(bin, own, id)
            val family = beside.on(storage)
            assertEquals(
                alone.on(storage).maps.map { it.definition.zAxis.address },
                family.maps.map { it.definition.zAxis.address },
                id,
            )
            assertEquals(listOf("404H"), family.leftOut.map { it.name }, "$id: ${family.leftOut}")
        }
    }
}
