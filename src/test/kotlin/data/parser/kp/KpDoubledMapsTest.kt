package data.parser.kp

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The 2019 KP lists the pressure maps twice: as Bosch has them, and at twice the pressure per count for BINs that store
 * pressures halved to use a MAP sensor beyond 2560 hPa (the "5120" patch). MxT merges maps by name and used to offer
 * neither, so with this KP the boost sensor page had no DSLGRAD or DSLOFS to write.
 *
 * Expected: the stock copy. Addresses and factors are those of the XDF of the same BIN (`8D0907551M-20190711.xdf`),
 * which has both copies too and marks the other one "1/2" in its description.
 */
class KpDoubledMapsTest {
    private val defs by lazy { KpHintParser.parseFileDefinitions(File("example/me7/kp/8D0907551M-20190711.kp")).groupBy { it.name } }

    private fun assertOffered(name: String, address: Int, factor: Double) {
        val def = assertNotNull(defs[name], "$name is offered").single()
        assertEquals(address, def.zAddress, "$name: address")
        assertEquals(factor, def.scale, 1e-9, "$name: factor")
        assertNotNull(def.tableDefinition, "$name can be read and written")
    }

    @Test
    fun `the boost sensor's slope and offset are offered at the stock sensor's scale`() {
        assertOffered("DSLGRAD", 0x13DEC, 0.015625) // the KP lists the doubled 0.03125 first
        assertOffered("DSLOFS", 0x13DEE, 0.039063)
    }

    @Test
    fun `so are the other pressures`() {
        assertOffered("DIFFMAX", 0x168DC, 0.039063)
        assertOffered("PUSMAX", 0x168DE, 0.039063)
        assertOffered("DPVLMS", 0x168F0, 0.039063) // the doubled copy comes first
        assertOffered("PUMX", 0x1BE70, 0.0390625) // here too
    }

    @Test
    fun `a gain per pressure takes the larger factor`() {
        assertOffered("LDRQ1DY", 0x1D97A, 0.05) // %/100hPa: a halved pressure doubles the count, 0.025
    }

    @Test
    fun `maps whose copies differ in more than that are still withheld`() {
        // Two texts under one ID (RAMPASR, LDHIA), or two layouts (KFLAMKRL): nothing says which is meant.
        for (name in listOf("RAMPASR", "LDHIA", "KFLAMKRL")) assertNull(defs[name], "$name is not offered")
    }
}
