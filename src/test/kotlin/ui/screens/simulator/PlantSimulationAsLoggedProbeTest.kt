package ui.screens.simulator

import data.contract.LogHeaderConfig
import data.adapter.PlantSimulationGateway
import data.model.EcuPlatform
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.SimulationRunRequest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlantSimulationAsLoggedProbeTest {

    private val gateway = PlantSimulationGateway()

    private fun request(
        platform: EcuPlatform = EcuPlatform.MED17,
        tables: List<Pair<data.parser.xdf.TableDefinition, Map3d>> = emptyList(),
        gear: Int = 0,
        ds1MapSwitchLabel: String = "Gasoline 0",
        ds1SwitchAutoDetect: Boolean = true,
    ) = SimulationRunRequest(
        logHeaders = LogHeaderConfig.DEFAULT,
        platform = platform,
        hack5120 = false,
        hasOpenCar = true,
        openCarProfileName = null,
        allProfiles = emptyList(),
        primaryDisplacementLiters = 2.5,
        primaryNumCylinders = 5,
        activeBinFile = null,
        activeTables = tables,
        activeDefinitions = tables.map { it.first },
        baseChoice = null,
        candidateChoice = null,
        baseRevisionNumber = 0,
        effectiveLogs = emptyList(),
        useCarHistory = false,
        sameEcuLogsByRevision = emptyMap(),
        baroOverrideMbar = null,
        iatOverrideC = null,
        injectorFlowRatio = 1.0,
        targetLoadOverridePct = null,
        gear = gear,
        ds1MapSwitchLabel = ds1MapSwitchLabel,
        ds1SwitchAutoDetect = ds1SwitchAutoDetect,
    )

    @Test
    fun `hand-picked DS1 slot on a map-switching calibration without logged slot is not asLogged`() {
        assertTrue(
            gateway.runComparison(request(ds1MapSwitchLabel = "Gasoline 0", ds1SwitchAutoDetect = true)).asLogged,
            "Auto-detected default slot must be asLogged",
        )
        assertFalse(
            gateway.runComparison(request(ds1MapSwitchLabel = "Gasoline 3", ds1SwitchAutoDetect = false)).asLogged,
            "Hand-picked Gasoline 3 when logs carry no DS1 slot must not be treated asLogged",
        )
        assertFalse(
            gateway.runComparison(request(ds1MapSwitchLabel = "Ethanol 0", ds1SwitchAutoDetect = false)).asLogged,
            "Hand-picked Ethanol bank when logs carry no ethanol/slot must not be treated asLogged",
        )
        assertTrue(
            gateway.runComparison(request(ds1MapSwitchLabel = "Gasoline 0", ds1SwitchAutoDetect = false)).asLogged,
            "Returning to default Gasoline 0 restores asLogged",
        )
    }

    @Test
    fun `hand-picked DS1 slot on a calibration without switched maps remains asLogged unless gear differs`() {
        val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 2, cols = 2, xUnit = "%", yUnit = "1/min")
        val drl = Map3d(arrayOf(20.0, 80.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(20.0, 80.0), arrayOf(25.0, 85.0)))
        val unswitched = listOf(drlDef to drl)

        assertTrue(
            gateway.runComparison(
                request(tables = unswitched, ds1MapSwitchLabel = "Gasoline 3", ds1SwitchAutoDetect = false)
            ).asLogged,
            "Where no map is switched by slot, a hand-picked DS1 slot changes nothing and stays asLogged",
        )
        assertFalse(
            gateway.runComparison(
                request(tables = unswitched, gear = 4, ds1MapSwitchLabel = "Gasoline 3", ds1SwitchAutoDetect = false)
            ).asLogged,
            "A gear override different from dominantGear (3) must mark asLogged false",
        )
    }
}
