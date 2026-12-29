package ecu

import data.parser.a2l.A2lParser
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import support.PrivateTestData
import kotlin.test.assertEquals

/** #473: the MED9 boost gains are per 100 hPa. The simulator's law reads them as such. */
class Med9BoostGainUnitsTest {

    @Test
    @Tag("private-a2l")
    fun `the MED9 A2L gives KFLDRQ0, Q1 and Q2 in percent per 100 hPa`() {
        val definitions = A2lParser.parse(PrivateTestData.file("example/med9/a2l/D915A_N43J050.A2L")).toTableDefinitions()
        for (name in listOf("KFLDRQ0", "KFLDRQ1", "KFLDRQ2")) {
            val unit = definitions.single { it.tableName == name }.zAxis.unit
            assertEquals("%/100hPa", unit.filterNot { it.isWhitespace() }, name)
        }
    }
}
