package ui.components

import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.kp.LegacyKpFixtures
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The legacy-scan `kpAddressNote` flag and the shared-axis resample refusal built on it.
 *
 * Changed by #138 (and #340): on the 2019 KP (`example/me7/kp/8D0907551M-20190711.kp`), `"KFZWMS (AR 12147)"` at
 * `0x11BB0` and `"KFFLLDE (RS4 1E0F2, AR 280A6)"` at `0x1DA52` are now read from counted v2 records whose axes match
 * WinOLS's CSV export, so they carry `kpAddressNote == false` alongside `"KFZW"` (`0x11C72`), `"KFZW2"` (`0x11D32`),
 * and `"KFZW 16"`. Only a record that still falls back to the legacy heuristic scan ([LegacyKpFixtures.legacyKfzwms])
 * carries `kpAddressNote == true` and triggers [refuseUnreliableKpResample].
 */
class RefuseUnreliableKpResampleTest {

    private val kpFile = File("example/me7/kp/8D0907551M-20190711.kp")

    private val countedDefinitions: List<TableDefinition> = KpDefinitionAdapter.toTableDefinitions(
        KpHintParser.parseFileDefinitions(kpFile)
    )

    private val legacyKfzwmsDefinitions: List<TableDefinition> by lazy {
        KpDefinitionAdapter.toTableDefinitions(
            KpHintParser.parseFileDefinitions(LegacyKpFixtures.legacyKfzwms(kpFile))
        )
    }

    private fun kp(name: String, z: Int? = null, defs: List<TableDefinition> = countedDefinitions): TableDefinition =
        defs.single { it.tableName == name && (z == null || it.zAxis.address == z) }

    private fun entry(definition: TableDefinition) = definition to Map3d()

    @Test
    fun `only the maps the KP names with an AR note carry it`() {
        // #138 / #340: counted-read AR and RS4+AR maps clear kpAddressNote.
        assertFalse(kp("KFZWMS", 0x11BB0).kpAddressNote, "counted KFZWMS (AR 12147)")
        assertFalse(kp("KFFLLDE", 0x1DA52).kpAddressNote, "counted KFFLLDE (RS4 1E0F2, AR 280A6)")
        assertFalse(kp("KFZW", 0x11C72).kpAddressNote, "KFZW")
        assertFalse(kp("KFZW2", 0x11D32).kpAddressNote, "KFZW2")
        assertFalse(kp("KFZW 16").kpAddressNote, "KFZW 16")

        // A map read by the legacy heuristic scan still carries kpAddressNote.
        assertTrue(kp("KFZWMS", 0x11BB0, legacyKfzwmsDefinitions).kpAddressNote, "legacy-read KFZWMS")
        assertFalse(kp("KFZW", 0x11C72, legacyKfzwmsDefinitions).kpAddressNote, "KFZW stays counted-read")
        assertFalse(kp("KFZW2", 0x11D32, legacyKfzwmsDefinitions).kpAddressNote, "KFZW2 stays counted-read")
    }

    @Test
    fun `a batch that resamples a noted map is refused naming that map only`() {
        // #138: on the counted-read 2019 KP, resampling KFZWMS is now allowed.
        val countedBatch = listOf(entry(kp("KFZW", 0x11C72)), entry(kp("KFZW2", 0x11D32)), entry(kp("KFZWMS", 0x11BB0)))
        assertEquals(countedBatch, refuseUnreliableKpResample(countedBatch, listOf(kp("KFZW", 0x11C72))))

        // When KFZWMS comes from the legacy heuristic scan, resampling it is still refused naming 'KFZWMS' only.
        val legacyBatch = listOf(
            entry(kp("KFZW", 0x11C72, legacyKfzwmsDefinitions)),
            entry(kp("KFZW2", 0x11D32, legacyKfzwmsDefinitions)),
            entry(kp("KFZWMS", 0x11BB0, legacyKfzwmsDefinitions))
        )
        val refusal = assertFailsWith<IllegalArgumentException> {
            refuseUnreliableKpResample(legacyBatch, listOf(kp("KFZW", 0x11C72, legacyKfzwmsDefinitions)))
        }
        assertEquals(
            "Refusing to write 'KFZW': it would resample 'KFZWMS' onto the new breakpoints. " +
                "MxT reads that KP map only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted",
            refusal.message
        )
    }

    @Test
    fun `a batch of maps without the note, or of the noted map itself, is handed on unchanged`() {
        val plain = listOf(entry(kp("KFZW", 0x11C72)), entry(kp("KFZW2", 0x11D32)))
        assertEquals(plain, refuseUnreliableKpResample(plain, listOf(kp("KFZW", 0x11C72))))
        val legacyKfzwms = kp("KFZWMS", 0x11BB0, legacyKfzwmsDefinitions)
        val own = listOf(entry(legacyKfzwms))
        assertEquals(own, refuseUnreliableKpResample(own, listOf(legacyKfzwms)))
    }
}
