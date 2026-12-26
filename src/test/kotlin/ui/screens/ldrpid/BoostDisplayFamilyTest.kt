package ui.screens.ldrpid

import data.model.EcuPlatform
import ecu.registry.EcuModules
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which pressure each family's Boost Control reads boost in: its workflow says, no screen asks for the family. */
class BoostDisplayFamilyTest {

    private fun absolute(platform: EcuPlatform) =
        EcuModules.forPlatform(platform).workflow.capabilities.displaysAbsoluteBoostMbar

    @Test
    fun `only MED17 reads boost in mbar absolute`() {
        assertEquals(false, absolute(EcuPlatform.ME7))
        assertEquals(false, absolute(EcuPlatform.MED9))
        assertEquals(true, absolute(EcuPlatform.MED17))
        assertEquals(false, absolute(EcuPlatform.MOTRONIC))
    }
}
