package domain.model.sharedaxis

import data.adapter.FileBinWriteGateway
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.med17.Med17Checksum
import domain.model.med17.Med17ChecksumTest
import domain.model.range.RangeAnchorAxis
import domain.model.range.RangeAxes
import domain.model.range.RangeMapKind
import domain.model.range.RangeSpec
import domain.model.range.RangeSyntheticBin.Companion.kindByName
import domain.model.range.RangeSyntheticBin.Companion.row
import domain.model.range.RangeWritePlan
import domain.model.range.RangeWritePlanner
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A family in a full read, which carries its own checksums: a synthetic 2 MB image with an ignition map and the two
 * copies no definition lists in its calibration area. The maps are 2 rows of 8 16-bit cells, 0x20 bytes.
 */
class AxisFamilyFullReadTest {

    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val stretched = listOf(10, 20, 30, 40, 60, 80, 90, 100)
    private val ignition = listOf(0, 2, 4, 6, 8, 10, 12, 14)
    private val between = listOf(1, 3, 5, 7, 9, 11, 13, 15)
    private val ignitionAfter = listOf(0, 2, 4, 6, 10, 14, 16, 18)
    private val betweenAfter = listOf(1, 3, 5, 7, 11, 15, 17, 19)

    private val axisX = 0x1A0000
    private val axisY = 0x1A0040

    private fun axis(address: Int, size: Int) = AxisDefinition(
        id = "x", type = 0, address = address, indexCount = size, sizeBits = 16, rowCount = 1, columnCount = size,
        unit = "%", equation = "X", varId = "X", axisValues = emptyList(),
    )

    private fun ignitionMap(address: Int, axisOffset: Int = 0) = TableDefinition(
        "IGN main", "IGN main", axis(axisX - axisOffset, 8), axis(axisY - axisOffset, 2),
        AxisDefinition(
            id = "z", type = 1, address = address, indexCount = 16, sizeBits = 16, rowCount = 2, columnCount = 8,
            unit = "Grad KW", equation = "X", varId = "X", axisValues = emptyList(),
        ),
    )

    private fun ByteArray.put(address: Int, values: List<Int>) = values.forEachIndexed { i, value ->
        this[address + 2 * i] = (value and 0xFF).toByte()
        this[address + 2 * i + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun ByteArray.values(address: Int, size: Int): List<Int> = List(size) { i ->
        (this[address + 2 * i + 1].toInt() shl 8) or (this[address + 2 * i].toInt() and 0xFF)
    }

    /** The full read, with valid checksums, the map at [map] and two slots after it, the second a copy of it. */
    private fun fullRead(map: Int): File {
        val image = Med17ChecksumTest.buildSyntheticFullFlashMed17()
        image.put(axisX, oneToEight)
        image.put(axisY, listOf(1000, 2000))
        image.put(map, ignition + ignition)
        image.put(map + 0x20, between + between)
        image.put(map + 0x40, ignition + ignition)
        return File.createTempFile("mxt-full-read", ".bin").apply {
            deleteOnExit()
            writeBytes(Med17Checksum.fix(image, preserveCvn = false).bytes)
        }
    }

    private fun parse(file: File, definitions: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        BinParser.parseToList(ByteArrayInputStream(file.readBytes()), definitions)

    private class Stretch(val plan: RangeWritePlan, val gateway: FileBinWriteGateway, val mapsOnAxis: Int)

    private fun stretch(file: File, inUse: List<TableDefinition>): Stretch {
        val families = AxisFamilies(
            inUse = parse(file, inUse),
            bytes = file.readBytes(),
            hasUnlistedCopies = { kindByName(it) == RangeMapKind.IGNITION },
            isIgnition = { kindByName(it) == RangeMapKind.IGNITION },
        )
        val axes = RangeAxes.find(
            RangeSpec(listOf(row("load", RangeAnchorAxis.X, "IGN main")), ::kindByName),
            inUse, parse(file, inUse), families,
        )
        val gateway = FileBinWriteGateway(
            writeTargetFlow = MutableStateFlow(WriteTarget.ToDraft(Draft("car", 1, 0, file, Instant.EPOCH))),
            knownDefinitionsProvider = { inUse },
        )
        val calibration = CalibrationState(
            tables = parse(file, inUse), tableDefinitions = inUse, binFile = file, axisFamilies = families,
        )
        val choices = mapOf("load" to mapOf(axes.single().storages.single().key to stretched.map { it.toDouble() }))
        return Stretch(RangeWritePlanner.plan(axes, choices, calibration, gateway), gateway, axes.single().mapsOnAxis)
    }

    @Test
    fun `a listed map and its copies are re-spaced in a full read, and its checksums stay valid`() {
        val map = 0x1A0100
        val file = fullRead(map)
        val before = file.readBytes()

        val stretch = stretch(file, listOf(ignitionMap(map)))

        assertEquals(3, stretch.mapsOnAxis)
        assertNull(stretch.plan.refusal)
        assertEquals(BinWriteOutcome.Success, stretch.gateway.writeBatchToDraft(stretch.plan.batch))
        val after = file.readBytes()
        assertEquals(stretched, after.values(axisX, 8))
        assertEquals(ignitionAfter + ignitionAfter, after.values(map, 16))
        assertEquals(betweenAfter + betweenAfter, after.values(map + 0x20, 16))
        assertEquals(ignitionAfter + ignitionAfter, after.values(map + 0x40, 16))
        assertTrue(Med17Checksum.verify(after).allValid)
        val slots = Med17Checksum.checksumByteRanges(after)
        val family = listOf(axisX until axisX + 16, map until map + 0x60)
        val outside = before.indices.filter { at ->
            before[at] != after[at] && family.none { at in it } && slots.none { at in it }
        }
        assertEquals(emptyList(), outside.take(5))
    }

    @Test
    fun `a copy over a checksum slot is refused and the draft keeps its bytes`() {
        // The ADD16 sum of the image's second block ends at 0x1833FF, inside the first slot after this map.
        val map = 0x1833C0
        val file = fullRead(map)
        val before = file.readBytes()
        val stretch = stretch(file, listOf(ignitionMap(map)))
        assertEquals(3, stretch.mapsOnAxis)

        val outcome = stretch.gateway.writeBatchToDraft(stretch.plan.batch)

        // The copy is not a map the gateway knows, so the readback check is what catches the sum written over it.
        assertTrue(outcome is BinWriteOutcome.Error && "Round-trip validation failed" in outcome.message, "$outcome")
        assertContentEquals(before, file.readBytes())
    }

    @Test
    fun `a definition of the calibration slice adds nothing to a full read and is named`() {
        val map = 0x1A0100
        val file = fullRead(map)
        // The slice starts at 0x180000 of the whole flash, so its definition places the same maps lower.
        val slice = ignitionMap(map - 0x180000, axisOffset = 0x180000)
        val inUse = listOf(ignitionMap(map))

        val family = AxisFamilies(
            inUse = parse(file, inUse),
            others = listOf(DefinitionTables("ds1", "DS1", parse(file, listOf(slice)))),
            bytes = file.readBytes(),
        ).on(inUse.single().xAxis!!)

        assertEquals(listOf(map), family.maps.map { it.definition.zAxis.address })
        assertEquals("DS1", family.leftOut.single().name)
    }
}
