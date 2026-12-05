package data.profile

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Bug: where the definition file has no "... (MAIN) Gasoline 0" table, the name-prefix tiers took the table named
 * like the part in front of the qualifier, which is another map. A reference naming "(MAIN)" or a fuel map
 * ("Gasoline N" / "Ethanol N") must not resolve to a table that lacks it; the slot stays Undefined.
 */
class ProfileResolverQualifierTest {

    private companion object {
        const val STD = "Ignition GDI ex cam control/std valve lift"
        const val PFI_MAIN = "Ignition GDI+-PFI ex cam control/std valve lift (MAIN) Gasoline 0"
        const val PFI_SHARE = "PFI share normal op HOM avg temp"
    }

    private fun table(name: String): TableDefinition {
        val z = AxisDefinition(
            id = "z", type = 0, address = 0x100, indexCount = 1, sizeBits = 8, rowCount = 1, columnCount = 1,
            unit = "Grad KW", equation = "X", varId = "X", axisValues = emptyList()
        )
        return TableDefinition(name, "table_$name", null, null, z)
    }

    private fun resolve(ref: String, vararg tables: String): String? =
        ProfileManager.resolveMapRef(MapDefinitionRef(ref, "profile_identifier", "Grad KW"), tables.map(::table))
            ?.tableName

    @Test
    fun `a MAIN reference does not resolve to the table named like it without MAIN`() {
        assertNull(resolve("$STD (MAIN) Gasoline 0", STD, PFI_MAIN))
        assertNull(resolve("$STD (MAIN)", STD))
        assertNull(resolve("$STD (main)", STD))
    }

    @Test
    fun `a fuel map reference does not resolve to a table without that fuel map`() {
        assertNull(resolve("$STD (MAIN) Gasoline 0", "$STD (MAIN)"))
        assertNull(resolve("$STD Ethanol 2", STD))
        assertNull(resolve("$STD gasoline 12", STD))
    }

    @Test
    fun `a reference with another suffix still resolves to the table named like its start`() {
        assertEquals("KFZW", resolve("KFZW (16-bit load)", "KFZW", "KFZW2"))
        assertEquals(PFI_SHARE, resolve("$PFI_SHARE (Collapsed into X)", PFI_SHARE, "$PFI_SHARE Ethanol 0"))
    }

    @Test
    fun `a qualified reference resolves to its own table, and a bare one to the first qualified table`() {
        assertEquals("$STD (MAIN) Gasoline 0", resolve("$STD (MAIN) Gasoline 0", STD, "$STD (MAIN) Gasoline 0"))
        assertEquals("KFZW (MAIN) Gasoline 0", resolve("KFZW", "KFZW (MAIN) Gasoline 0"))
    }
}
