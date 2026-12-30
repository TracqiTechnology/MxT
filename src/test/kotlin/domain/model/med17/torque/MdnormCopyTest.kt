package domain.model.med17.torque

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.range.RangeSyntheticBin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MdnormCopyTest {
    @Test
    fun `finds all three normalization scalars by Bosch title or description`() {
        for (boschTitle in listOf(true, false)) {
            val bin = RangeSyntheticBin()
            val x = bin.axis("x", 0x20, listOf(0))
            val y = bin.axis("y", 0x22, listOf(0))
            fun scalar(label: String, address: Int): TableDefinition = bin.map(
                if (boschTitle) label else "Synthetic normalization scalar",
                address, x, y, listOf(listOf(500)), unit = "Nm", description = "($label)",
            )
            scalar("MoX_trqNorm_C", 0x204)
            scalar("MoF_trqNorm_C", 0x202)
            scalar("MDNORM", 0x200)
            scalar("MDNORM_OLD", 0x206)
            val copies: List<Pair<TableDefinition, Map3d>> = Kfmiop.findAllMdnormMaps(bin.tables())
            assertEquals(0x200, copies.first().first.zAxis.address)
            assertEquals(setOf(0x200, 0x202, 0x204), copies.map { it.first.zAxis.address }.toSet())
        }
    }

    @Test
    fun `legacy display-only normalization scalars and pedal stay in a Max Load batch`() {
        val bin = RangeSyntheticBin()
        val x = bin.axis("x", 0x20, listOf(0))
        val y = bin.axis("y", 0x22, listOf(0))
        val legacyTitle = "Test: Max indexed eng tq for tq NORMALIZATION"
        val copies = List(3) { index ->
            bin.map(legacyTitle, 0x200 + index * 2, x, y, listOf(listOf(500)), unit = "Nm")
        }
        val pedal = bin.map("AccPed_trqEng1_MAP", 0x220,
            bin.axis("x", 0x30, listOf(0, 100)), bin.axis("y", 0x40, listOf(2000, 4000)),
            listOf(listOf(0, 400), listOf(0, 380)), unit = "Nm")
        val tables = bin.tables()
        val gateway = bin.gateway()

        assertEquals(copies.first(), Kfmiop.findMdnormMap(tables)?.first, "the first legacy scalar is the primary")
        val stored = Med17TorquePlanner.normalizationTarget(Kfmiop.findAllMdnormMaps(tables), 200.0, 220.0, gateway)
        assertEquals(550.0, stored)
        val batch = Med17TorquePlanner.followers(tables, null, 220.0, true, stored, null, false, null, gateway)
        assertEquals(copies, batch.normalization.map { it.first })
        assertEquals(List(3) { 550.0 }, batch.normalization.map { it.second.zAxis.single().single() })
        assertEquals(pedal, batch.pedals.single().first)
        assertEquals(440.0, batch.pedals.single().second.zAxis[0][1])
    }
}
