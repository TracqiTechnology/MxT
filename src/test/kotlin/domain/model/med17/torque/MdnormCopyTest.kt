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
}
