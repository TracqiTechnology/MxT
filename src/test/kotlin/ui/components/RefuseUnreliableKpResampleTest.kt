package ui.components

import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The "(AR …)" note on the 2019 KP as the screens get it, and the refusal built on it. Names and z addresses are
 * the rows of WinOLS's CSV export of this KP: "KFZWMS (AR 12147)" at 0x11BB0; "KFZW" at 0x11C72, "KFZW2" at
 * 0x11D32 and "KFZW 16" carry no note.
 */
class RefuseUnreliableKpResampleTest {

    private val definitions: List<TableDefinition> = KpDefinitionAdapter.toTableDefinitions(
        KpHintParser.parseFileDefinitions(File("example/me7/kp/8D0907551M-20190711.kp"))
    )

    private fun kp(name: String, z: Int? = null): TableDefinition =
        definitions.single { it.tableName == name && (z == null || it.zAxis.address == z) }

    private fun entry(definition: TableDefinition) = definition to Map3d()

    @Test
    fun `only the maps the KP names with an AR note carry it`() {
        assertTrue(kp("KFZWMS", 0x11BB0).kpAddressNote, "KFZWMS (AR 12147)")
        assertFalse(kp("KFZW", 0x11C72).kpAddressNote, "KFZW")
        assertFalse(kp("KFZW2", 0x11D32).kpAddressNote, "KFZW2")
        assertFalse(kp("KFZW 16").kpAddressNote, "KFZW 16")
    }

    @Test
    fun `a batch that resamples a noted map is refused naming that map only`() {
        val batch = listOf(entry(kp("KFZW", 0x11C72)), entry(kp("KFZW2", 0x11D32)), entry(kp("KFZWMS", 0x11BB0)))
        val refusal = assertFailsWith<IllegalArgumentException> {
            refuseUnreliableKpResample(batch, listOf(kp("KFZW", 0x11C72)))
        }
        assertEquals(
            "Refusing to write 'KFZW': it would resample 'KFZWMS' onto the new breakpoints. " +
                "MxT can't yet read this KP map's layout reliably; waits on #138",
            refusal.message
        )
    }

    @Test
    fun `a batch of maps without the note, or of the noted map itself, is handed on unchanged`() {
        val plain = listOf(entry(kp("KFZW", 0x11C72)), entry(kp("KFZW2", 0x11D32)))
        assertEquals(plain, refuseUnreliableKpResample(plain, listOf(kp("KFZW", 0x11C72))))
        val own = listOf(entry(kp("KFZWMS", 0x11BB0)))
        assertEquals(own, refuseUnreliableKpResample(own, listOf(kp("KFZWMS", 0x11BB0))))
    }
}
