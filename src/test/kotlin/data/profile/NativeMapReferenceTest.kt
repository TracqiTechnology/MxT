package data.profile

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.port.CalibrationMapSlot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NativeMapReferenceTest {
    private val reference = MapDefinitionRef("Optimal engine torque", "KFMIOP rlmdzs_w(%) vs nmot_w(1/min) = %", "%")

    private fun table(address: Int): TableDefinition = TableDefinition(
        tableName = "MDBAS KFMIOP",
        tableDescription = reference.tableDescription,
        xAxis = null,
        yAxis = null,
        zAxis = AxisDefinition(
            id = "z", type = 0, address = address, indexCount = 16, sizeBits = 16,
            rowCount = 4, columnCount = 4, unit = "%", equation = "X", varId = "X",
            axisValues = emptyList(),
        ),
    )

    @Test
    fun `a description symbol shared by same titled maps at distinct addresses is unresolved`() {
        val tables = listOf(table(0x200), table(0x300))
        val profile = ConfigurationProfile(name = "Native MED17", mapDefinitions = mapOf("KFMIOP" to reference))

        assertNull(ProfileCatalog.resolveMapRef(reference, tables))
        val resolved = ProfileCatalog.resolveProfileMaps(profile, tables)
        assertEquals(mapOf(CalibrationMapSlot.KFMIOP.storageKey to reference), resolved.unresolvedMapsBySlotId)
        assertEquals(emptyMap(), resolved.resolvedMaps)
    }

    @Test
    fun `one address resolved by description symbol remains selected`() {
        val expected = table(0x200)
        assertEquals(expected, ProfileCatalog.resolveMapRef(reference, listOf(expected)))
        assertEquals(expected, ProfileCatalog.resolveMapRef(reference, listOf(expected, table(0x200))))
    }
}
