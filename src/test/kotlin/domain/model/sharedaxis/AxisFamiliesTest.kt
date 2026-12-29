package domain.model.sharedaxis

import data.adapter.FileBinWriteGateway
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeAxes
import domain.model.range.RangeAxis
import domain.model.range.RangeMapKind
import domain.model.range.RangeSpec
import domain.model.range.RangeSyntheticBin
import domain.model.range.RangeSyntheticBin.Companion.kindByName
import domain.model.range.RangeSyntheticBin.Companion.row
import domain.model.range.planSharedAxisRows
import domain.port.CalibrationState
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A load axis at 0x100 with maps in two definitions and two copies no definition lists. Every map is 2 rows of 8
 * 16-bit cells, 0x20 bytes.
 */
class AxisFamiliesTest {

    private val bin = RangeSyntheticBin()
    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val load = bin.axis("x", 0x100, oneToEight)
    private val rpm = bin.axis("y", 0x300, listOf(1000, 2000))

    private val fuel = listOf(0, 10, 20, 30, 40, 60, 80, 100)
    private val ignition = listOf(0, 2, 4, 6, 8, 10, 12, 14)
    private val between = listOf(1, 3, 5, 7, 9, 11, 13, 15)

    /** 10..40, 60, 80, 90, 100: the old 80 is the sixth breakpoint, two are past the old top. */
    private val stretched = listOf(10, 20, 30, 40, 60, 80, 90, 100)
    private val fuelAfter = listOf(0, 10, 20, 30, 60, 100, 120, 140)
    private val ignitionAfter = listOf(0, 2, 4, 6, 10, 14, 16, 18)
    private val betweenAfter = listOf(1, 3, 5, 7, 11, 15, 17, 19)

    private val fuelA = map("FUEL a", 0x1000, fuel)
    private val ignitionB = map("IGN b", 0x1200, ignition, unit = "Grad KW")
    private val fuelC = map("FUEL c", 0x1100, fuel)

    private fun map(name: String, address: Int, cells: List<Int>, unit: String = "-") =
        bin.map(name, address, load, rpm, listOf(cells, cells), unit = unit)

    /** Writes [cells] where no definition lists a map. */
    private fun unlisted(address: Int, cells: List<Int>) {
        map("unlisted", address, cells)
        bin.definitions.removeLast()
    }

    private fun copiesOfIgnition(at: Int = 0x1220, last: List<Int> = ignition) {
        unlisted(at, between)
        unlisted(at + 0x20, last)
    }

    private fun parse(definitions: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        BinParser.parseToList(ByteArrayInputStream(bin.file.readBytes()), definitions)

    private fun families(
        inUse: List<TableDefinition> = listOf(fuelA, ignitionB),
        other: List<TableDefinition> = listOf(fuelA, fuelC),
        refusal: (TableDefinition) -> String? = { null },
    ) = AxisFamilies(
        inUse = parse(inUse),
        others = listOf(DefinitionTables("2", "Full", parse(other))),
        bytes = bin.file.readBytes(),
        hasUnlistedCopies = { kindByName(it) == RangeMapKind.IGNITION },
        isIgnition = { kindByName(it) == RangeMapKind.IGNITION },
        refusal = refusal,
    )

    private fun AxisFamily.byAddress() = maps.associate { it.definition.zAxis.address to it.source }

    @Test
    fun `the maps of every definition are one family, each once and with where it comes from`() {
        val family = families().on(load)

        assertEquals(3, family.mapCount)
        assertEquals(
            mapOf(
                0x1000 to AxisMapSource.InUse,
                0x1200 to AxisMapSource.InUse,
                0x1100 to AxisMapSource.Definition("2", "Full"),
            ),
            family.byAddress(),
        )
        assertEquals(emptyList(), family.leftOut)
    }

    @Test
    fun `a definition that places none of the maps in use where they are adds nothing and is named`() {
        val elsewhere = map("FUEL elsewhere", 0x2000, fuel)

        val family = families(other = listOf(elsewhere)).on(load)

        assertEquals(setOf(0x1000, 0x1200), family.byAddress().keys)
        assertEquals(listOf("Full"), family.leftOut.map { it.name })
    }

    @Test
    fun `a map over part of a counted one is left out and named`() {
        val shifted = map("FUEL shifted", 0x1010, fuel)

        val family = families(other = listOf(fuelA, shifted)).on(load)

        assertEquals(setOf(0x1000, 0x1200), family.byAddress().keys)
        assertTrue("FUEL shifted" in family.leftOut.single().reason, family.leftOut.single().reason)
    }

    @Test
    fun `two unlisted slots whose second equals the listed map are its copies`() {
        copiesOfIgnition()

        val family = families().on(load)

        assertEquals(AxisMapSource.FoundCopy(ignitionB), family.byAddress()[0x1220])
        assertEquals(AxisMapSource.FoundCopy(ignitionB), family.byAddress()[0x1240])
        assertEquals(5, family.mapCount)
        assertEquals(emptyList(), family.gaps)
        assertEquals(
            between.map { it.toDouble() },
            family.maps.single { it.definition.zAxis.address == 0x1220 }.map.zAxis[0].toList(),
        )
    }

    @Test
    fun `a second slot that differs in one byte is a gap, not a copy`() {
        copiesOfIgnition(last = ignition.dropLast(1) + 15)

        val family = families().on(load)

        assertEquals(3, family.mapCount)
        assertEquals(listOf(AxisGap(ignitionB, 0x1220, 0x40)), family.gaps)
    }

    @Test
    fun `a slot another definition lists is not a copy`() {
        copiesOfIgnition()
        val listed = map("OTHER listed", 0x1220, between)

        val family = families(other = listOf(fuelA, fuelC, listed)).on(load)

        assertEquals(AxisMapSource.Definition("2", "Full"), family.byAddress()[0x1220])
        assertNull(family.byAddress()[0x1240])
        assertEquals(emptyList(), family.gaps)
    }

    @Test
    fun `blank flash has no copies`() {
        for ((address, byte) in listOf(0x2000 to 0x00, 0x3000 to 0xFF)) {
            val cell = if (byte == 0) 0 else -1
            val blank = map("IGN blank", address, List(8) { cell }, unit = "Grad KW")
            unlisted(address + 0x20, List(8) { cell })
            unlisted(address + 0x40, List(8) { cell })

            val family = families(inUse = listOf(blank), other = emptyList()).on(load)

            assertEquals(1, family.mapCount, "0x${byte.toString(16)}")
            assertEquals(listOf(AxisGap(blank, address + 0x20, 0x40)), family.gaps)
        }
    }

    @Test
    fun `a map the write would refuse is left out with the reason and not counted`() {
        copiesOfIgnition()

        val family = families(refusal = { "Read-only here." }).on(load)

        assertEquals(setOf(0x1000, 0x1200), family.byAddress().keys)
        assertEquals(2, family.mapCount)
        assertEquals(3, family.leftOut.size)
        assertTrue(family.leftOut.all { it.reason.endsWith("Read-only here.") })
    }

    // ── The write ─────────────────────────────────────────────────────

    private val inUse = listOf(fuelA, ignitionB)

    private fun rangeAxes(families: AxisFamilies): List<RangeAxis> = RangeAxes.find(
        RangeSpec(listOf(row("load", RangeAnchorAxis.X, "FUEL a")), ::kindByName), inUse, parse(inUse), families,
    )

    /** The shared-axis write, with only the definition in use known to the writer, as in the app. */
    private fun plan(families: AxisFamilies, axes: List<RangeAxis>, values: List<Int>): Pair<SharedAxisWritePlan, FileBinWriteGateway> {
        val gateway = FileBinWriteGateway(
            writeTargetFlow = MutableStateFlow(WriteTarget.Refused("test")),
            knownDefinitionsProvider = { inUse },
        )
        val calibration = CalibrationState(
            tables = parse(inUse), tableDefinitions = inUse, binFile = bin.file, axisFamilies = families,
        )
        val choices = mapOf("load" to mapOf(axes.single().storages.single().key to values.map { it.toDouble() }))
        return planSharedAxisRows(axes, choices, calibration, gateway) to gateway
    }

    @Test
    fun `one batch re-spaces the whole family and nothing else changes`() {
        copiesOfIgnition()
        val blank = map("OTHER blank", 0x1400, List(8) { 0 })
        val beside = map("FUEL beside", 0x1500, fuel)
        bin.definitions.remove(beside)
        val families = families(other = listOf(fuelA, fuelC, blank))
        val axes = rangeAxes(families)
        val before = bin.file.readBytes()

        val (plan, gateway) = plan(families, axes, stretched)

        assertEquals(6, axes.single().mapsOnAxis)
        val batch = plan.buildBatch()
        assertEquals(6, batch.size)
        gateway.checkBatch(bin.file, batch)
        gateway.writeBatchToFile(bin.file, batch)

        assertEquals(stretched, bin.counts(0x100, 8))
        assertEquals(fuelAfter + fuelAfter, bin.counts(0x1000, 16))
        assertEquals(fuelAfter + fuelAfter, bin.counts(0x1100, 16))
        assertEquals(ignitionAfter + ignitionAfter, bin.counts(0x1200, 16))
        assertEquals(betweenAfter + betweenAfter, bin.counts(0x1220, 16))
        assertEquals(ignitionAfter + ignitionAfter, bin.counts(0x1240, 16))
        assertEquals(List(16) { 0 }, bin.counts(0x1400, 16))

        val after = bin.file.readBytes()
        val moved = listOf(0x100 until 0x110, 0x1000 until 0x1020, 0x1100 until 0x1120, 0x1200 until 0x1260)
        val outside = before.indices.filter { at -> before[at] != after[at] && moved.none { at in it } }
        assertEquals(emptyList(), outside)
    }

    @Test
    fun `a family's rows equal to the file's write nothing`() {
        copiesOfIgnition()
        val families = families()
        val before = bin.file.readBytes()

        val (plan, _) = plan(families, rangeAxes(families), oneToEight)

        assertEquals(emptyList(), plan.buildBatch())
        assertContentEquals(before, bin.file.readBytes())
    }

    @Test
    fun `another page's write takes the family along, on each map's slope where the axis is load`() {
        copiesOfIgnition()
        val families = families()
        val current = parse(listOf(ignitionB)).single().second
        val moved = Map3d(stretched.map { it.toDouble() }.toTypedArray(), current.yAxis, current.zAxis)

        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = inUse,
            tables = parse(inUse),
            binFile = bin.file,
            primary = ignitionB to moved,
            currentPrimary = current,
            families = families,
            along = { domain.model.range.RangeQuantity.LOAD.takeIf { _ -> it == load } },
            checkBatch = { _, _ -> },
        )
        val batch = plan.buildBatch().associate { (definition, map) -> definition.zAxis.address to map.zAxis[0].toList() }

        assertEquals(setOf(0x1000, 0x1100, 0x1200, 0x1220, 0x1240), batch.keys)
        assertEquals(fuelAfter.map { it.toDouble() }, batch[0x1100])
        assertEquals(betweenAfter.map { it.toDouble() }, batch[0x1220])
        // The primary's own values stay the caller's.
        assertEquals(ignition.map { it.toDouble() }, batch[0x1200])
        assertEquals(setOf(0x1100, 0x1220, 0x1240), plan.familyMaps.map { it.definition.zAxis.address }.toSet())
        // The primary is written, not resampled: only its copies are listed under its title.
        assertEquals(
            listOf("FUEL a", "FUEL c", "IGN b (z 0x1220)", "IGN b (z 0x1240)"),
            plan.listEntries.sorted(),
        )
    }

    @Test
    fun `without families the write is the one of the definition in use`() {
        copiesOfIgnition()
        val current = parse(listOf(ignitionB)).single().second
        val moved = Map3d(stretched.map { it.toDouble() }.toTypedArray(), current.yAxis, current.zAxis)

        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = inUse,
            tables = parse(inUse),
            binFile = bin.file,
            primary = ignitionB to moved,
            currentPrimary = current,
            checkBatch = { _, _ -> },
        )
        val batch = plan.buildBatch().associate { (definition, map) -> definition.zAxis.address to map.zAxis[0].toList() }

        assertEquals(setOf(0x1000, 0x1200), batch.keys)
        // The last value holds past the old top.
        assertEquals(listOf(0.0, 10.0, 20.0, 30.0, 60.0, 100.0, 100.0, 100.0), batch[0x1000])
    }
}
