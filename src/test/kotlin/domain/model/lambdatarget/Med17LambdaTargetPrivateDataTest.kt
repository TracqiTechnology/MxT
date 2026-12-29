package domain.model.lambdatarget

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.model.platform.CalibrationPlatform
import domain.model.platform.PlatformPair
import domain.port.CalibrationState
import ecu.registry.EcuModules
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.ByteArrayInputStream

@RequiresPrivateTestData
class Med17LambdaTargetPrivateDataTest {

    private val med17Resolver: LambdaTargetResolver =
        requireNotNull(EcuModules.forPlatform(EcuPlatform.MED17).workflow.lambdaTarget)

    private fun loadState(
        xdfRel: String,
        binRel: String,
        pair: PlatformPair,
        hasSwitches: Boolean,
    ): CalibrationState {
        val xdf = PrivateTestData.file(xdfRel)
        val bin = PrivateTestData.file(binRel)
        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
        val tables = BinParser.parseToList(ByteArrayInputStream(bin.readBytes()), defs)
        return CalibrationState(
            tables = tables,
            tableDefinitions = defs,
            binFile = bin,
            platformPair = pair,
            hasMed17Switches = hasSwitches,
        )
    }

    @Test
    fun `DAZA DS1 resolves 20 switch tables, KLTAIKRBTS threshold, and CoEng_ratLamHomMin_Crv`() {
        val state = loadState(
            "example/med17/404E/404E_normal.xdf",
            "example/med17/404E/MED17_1_62_STOCK.bin",
            PlatformPair(CalibrationPlatform.MED17_DS1, CalibrationPlatform.MED17_DS1),
            hasSwitches = true,
        )
        val file = med17Resolver.resolve(state, false)
        assertEquals(LambdaTargetMode.MED17_DS1, file.mode)
        assertEquals(20, file.tables.size)
        assertEquals(0, file.missingCount)
        assertNotNull(file.threshold)
        assertNotNull(file.richLimitCurve)
        assertEquals(21, file.ownedDefinitions.size)

        // Same tables under stock/OEM state stay native (4 stock states + threshold = 5 owned).
        val oemFile = med17Resolver.resolve(
            state.copy(
                hasMed17Switches = false,
                platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.STOCK),
            ),
            false,
        )
        assertEquals(LambdaTargetMode.MED17_STOCK, oemFile.mode)
        assertEquals(4, oemFile.tables.size)
        assertEquals(5, oemFile.ownedDefinitions.size)
    }

    @Test
    fun `DNWA DS1 resolves 20 switch tables, omits unverified threshold, and resolves both rich limits`() {
        val state = loadState(
            "example/med17/404H/404H_normal.xdf",
            "example/med17/404H/MED17_1_62_STOCK.bin",
            PlatformPair(CalibrationPlatform.MED17_DS1, CalibrationPlatform.MED17_DS1),
            hasSwitches = true,
        )
        val file = med17Resolver.resolve(state, false)
        assertEquals(LambdaTargetMode.MED17_DS1, file.mode)
        assertEquals(20, file.tables.size)
        assertEquals(0, file.missingCount)
        // DNWA lacks KLTAIKRBTS; ExhMgT_tWallMnfldCptProtn_T is intentionally omitted.
        assertNull(file.threshold)
        assertNotNull(file.richLimitCurve)
        assertNotNull(file.richLimitMap)
        assertEquals(20, file.ownedDefinitions.size)

        val oemFile = med17Resolver.resolve(
            state.copy(
                hasMed17Switches = false,
                platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.STOCK),
            ),
            false,
        )
        assertEquals(LambdaTargetMode.MED17_STOCK, oemFile.mode)
        assertEquals(4, oemFile.tables.size)
        assertNull(oemFile.threshold)
    }
}
