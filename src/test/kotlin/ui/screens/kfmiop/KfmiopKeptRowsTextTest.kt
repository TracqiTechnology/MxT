package ui.screens.kfmiop

import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals

class KfmiopKeptRowsTextTest {

    private fun keptAt(vararg rpm: Double) =
        KfmiopHandoff(map = Map3d(), source = Map3d(), keptRpm = rpm.toList(), maximum = 100.006, logs = "")

    private val why = "the file's torque: the load asked is above KFMIOP's maximum of 100.006 %"

    @Test
    fun `one kept row keeps, two or more keep`() {
        assertEquals("3520 rpm keeps $why", keptRowsText(keptAt(3520.0), "KFMIOP"))
        assertEquals("3520, 6520 rpm keep $why", keptRowsText(keptAt(3520.0, 6520.0), "KFMIOP"))
    }
}
