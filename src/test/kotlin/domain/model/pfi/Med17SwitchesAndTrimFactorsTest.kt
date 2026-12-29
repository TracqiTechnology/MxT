package domain.model.pfi

import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.profile.ProfileCatalog
import data.project.Car
import data.project.CarDefinitions
import data.project.CarHardware
import data.project.ProjectStore
import data.repository.AppProjectController
import di.FakeBinWriteGateway
import di.FakeCarSettingsRepository
import domain.math.map.Map3d
import domain.model.med17.rows.BlendCurve
import domain.model.med17.switches.Med17FuelBank
import domain.model.med17.switches.Med17FuelBankTrimFactor
import domain.model.med17.switches.Med17FuelSwitchSelection
import domain.model.med17.switches.Med17FuelTrimFactors
import domain.model.med17.switches.fuelSwitchSelection
import domain.model.med17.switches.saveFuelSwitchSelection
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import domain.session.mergeMed17PfiLogs
import domain.session.normalizeReferenceGdiPressureBar
import ui.screens.dualinjection.DualInjectionHelpers
import ui.screens.dualinjection.DualInjectionUiState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Unit tests for shared MED17 map-switch selection, DNWA Fuel Trim KRKATE factors,
 * raised-only average-temperature PFI share, multi-switch/blend row weighting,
 * legacy 240 bar GDI reference normalization, and new-car density / unset-engine rules.
 */
class Med17SwitchesAndTrimFactorsTest {

    private fun scalarDef(name: String, addr: Int) = TableDefinition(
        tableName = name,
        tableDescription = name,
        xAxis = AxisDefinition("x", 0, 0, 1, 16, 1, 1, "", "X", "X", emptyList()),
        yAxis = AxisDefinition("y", 0, 0, 1, 16, 1, 1, "", "X", "X", emptyList()),
        zAxis = AxisDefinition("z", 0, addr, 1, 16, 1, 1, "ms/%", "X / 96000", "X", emptyList()),
    )

    private fun scalarMap(v: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(v)))

    @Test
    fun `shared fuel switch selection defaults to all switches and persists subset on CarHardware`() {
        val available = (0..9).toList()
        val defaultSel = Med17FuelSwitchSelection()
        assertTrue(defaultSel.all)
        assertEquals(available, defaultSel.targetSwitches(available))

        val subset = Med17FuelSwitchSelection(all = false, selected = setOf(2, 5))
        assertEquals(listOf(2, 5), subset.targetSwitches(available))
        assertEquals(setOf(2, 5), subset.pickerSwitches(available))

        // Empty intersection falls back to logged switch, then first available
        val stale = Med17FuelSwitchSelection(all = false, selected = setOf(99))
        assertEquals(setOf(3), stale.pickerSwitches(available, loggedFallback = setOf(3)))
        assertEquals(setOf(0), stale.pickerSwitches(available))

        val repo = FakeCarSettingsRepository()
        assertEquals(Med17FuelSwitchSelection(all = true), repo.fuelSwitchSelection())
        repo.saveFuelSwitchSelection(subset)
        assertEquals(subset, repo.fuelSwitchSelection())
    }

    @Test
    fun `DNWA fuel trim factor compounds across passes and deactivates when BIN reverts`() {
        val settings = FakeCarSettingsRepository()
        val binWriter = FakeBinWriteGateway()
        val eth0 = scalarDef("KRKATE Ethanol 0", 0x70FFA)
        val stockValue = 0.040648
        val pass1Value = stockValue * 1.031
        val pass2Value = pass1Value * 1.020

        Med17FuelTrimFactors.recordTrimWrite(
            settings = settings,
            binWriter = binWriter,
            tables = listOf(eth0 to scalarMap(stockValue)),
            bank = Med17FuelBank.ETHANOL,
            appliedMultiplier = 1.031,
            writtenScalars = listOf(eth0 to pass1Value),
        )
        val afterPass1 = settings.hardware.value.dnwaFuelTrimFactors
        assertEquals(1.031, afterPass1.activeFactor(Med17FuelBank.ETHANOL, listOf(eth0 to scalarMap(pass1Value))), 1e-6)
        assertEquals(1.0, afterPass1.activeFactor(Med17FuelBank.GASOLINE, listOf(eth0 to scalarMap(pass1Value))), 1e-6)

        // Discarding draft back to stock BIN value deactivates the factor automatically
        assertEquals(1.0, afterPass1.activeFactor(Med17FuelBank.ETHANOL, listOf(eth0 to scalarMap(stockValue))), 1e-6)

        // Second pass on top of pass 1 compounds (1.031 * 1.020)
        Med17FuelTrimFactors.recordTrimWrite(
            settings = settings,
            binWriter = binWriter,
            tables = listOf(eth0 to scalarMap(pass1Value)),
            bank = Med17FuelBank.ETHANOL,
            appliedMultiplier = 1.020,
            writtenScalars = listOf(eth0 to pass2Value),
        )
        val afterPass2 = settings.hardware.value.dnwaFuelTrimFactors
        assertEquals(1.031 * 1.020, afterPass2.activeFactor(Med17FuelBank.ETHANOL, listOf(eth0 to scalarMap(pass2Value))), 1e-6)

        // Invalid non-positive factor is rejected by CarHardware.validated()
        assertThrows(IllegalArgumentException::class.java) {
            CarHardware(
                dnwaFuelTrimFactors = Med17FuelTrimFactors(e100 = Med17FuelBankTrimFactor(factor = 0.0)),
            ).validated()
        }
    }

    @Test
    fun `average-temperature PFI share resampling raises only and preserves higher existing cells`() {
        val currentMap = Map3d(
            arrayOf(100.0, 200.0, 300.0),
            arrayOf(3000.0, 6000.0),
            arrayOf(
                arrayOf(0.40, 0.30, 0.10),
                arrayOf(0.35, 0.25, 0.15),
            ),
        )
        val reverse = ReversePfiResult(
            rpmAxis = doubleArrayOf(3000.0, 6000.0),
            loadAxis = doubleArrayOf(100.0, 200.0, 300.0),
            suggestedPfiShare = arrayOf(
                doubleArrayOf(0.0, 20.0, 50.0),
                doubleArrayOf(10.0, 40.0, 60.0),
            ),
            constraintFlags = arrayOf(
                arrayOf(InjectorStatus.OK, InjectorStatus.OK, InjectorStatus.OK),
                arrayOf(InjectorStatus.OK, InjectorStatus.OK, InjectorStatus.OK),
            ),
        )
        val avgOut = PfiShareCalculator.resampleForAvgTempPfiSplitMap(reverse, currentMap, zOnly = true)
        assertEquals(0.40, avgOut.zAxis[0][0], 1e-9, "higher existing cell 0.40 preserved")
        assertEquals(0.30, avgOut.zAxis[0][1], 1e-9, "higher existing cell 0.30 preserved")
        assertEquals(0.50, avgOut.zAxis[0][2], 1e-9, "cell 0.10 raised to 0.50")
        assertEquals(0.35, avgOut.zAxis[1][0], 1e-9, "higher existing cell 0.35 preserved")
        assertEquals(0.40, avgOut.zAxis[1][1], 1e-9, "cell 0.25 raised to 0.40")
        assertEquals(0.60, avgOut.zAxis[1][2], 1e-9, "cell 0.15 raised to 0.60")
    }

    @Test
    fun `autoTunePfiFromLog weights rows by map switch and fuel blend and scales totalDiEquiv`() {
        val logFile0 = mapOf(
            Header.RPM_COLUMN_HEADER to listOf(6000.0, 6000.0),
            Header.ENGINE_LOAD_HEADER to listOf(300.0, 300.0),
            Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0, 0.0),
            Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(8.0, 8.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0),
            Header.MAP_SWITCH_HEADER to listOf(0.0, Double.NaN),
            Header.ETHANOL_CONTENT_HEADER to listOf(50.0, 50.0),
        )
        val logFile1 = mapOf(
            Header.RPM_COLUMN_HEADER to listOf(6000.0),
            Header.ENGINE_LOAD_HEADER to listOf(300.0),
            Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0),
            Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(12.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0),
            Header.MAP_SWITCH_HEADER to listOf(1.0),
            Header.ETHANOL_CONTENT_HEADER to listOf(100.0),
        )
        val merged = mergeMed17PfiLogs(listOf(logFile0, logFile1))
        val curve = BlendCurve(listOf(0.0, 100.0), listOf(0.0, 100.0))
        val gdiGas = 0.032
        val gdiEth = 0.048
        // For E50 (50% gas, 50% eth), blended GDI = 0.040.
        // Gasoline target scales 8.0 ms * (0.032 / 0.040) = 6.4 ms -> PFI share for 6.0 ms target = 1 - 6.0 / 6.4 = 6.25 %.
        // Switch 1 row (12.0 ms) must not pollute switch 0.
        val gasSw0 = PfiShareCalculator.autoTunePfiFromLog(
            logData = merged,
            targetDiOnTimeMs = 6.0,
            rpmBins = doubleArrayOf(6000.0),
            loadBins = doubleArrayOf(300.0),
            portKrkte = 0.24,
            directKrkte = gdiGas,
            targetMapSwitch = 0,
            targetFuelBank = Med17FuelBank.GASOLINE,
            fuelBlendCurve = curve,
            gdiGasKrkate = gdiGas,
            gdiEthKrkate = gdiEth,
        )
        assertEquals(6.25, gasSw0.reverseResult.suggestedPfiShare[0][0], 0.05)
        // maxLoggedDiMs must report the actual logged DI on-time (8.0 ms), not the fuel-scaled 6.4 ms
        assertEquals(8.0, gasSw0.maxLoggedDiMs, 0.05)

        // Ethanol target on switch 0 scales 8.0 ms * (0.048 / 0.040) = 9.6 ms -> PFI share = 1 - 6.0 / 9.6 = 37.5 %.
        val ethSw0 = PfiShareCalculator.autoTunePfiFromLog(
            logData = merged,
            targetDiOnTimeMs = 6.0,
            rpmBins = doubleArrayOf(6000.0),
            loadBins = doubleArrayOf(300.0),
            portKrkte = 0.36,
            directKrkte = gdiEth,
            targetMapSwitch = 0,
            targetFuelBank = Med17FuelBank.ETHANOL,
            fuelBlendCurve = curve,
            gdiGasKrkate = gdiGas,
            gdiEthKrkate = gdiEth,
        )
        assertEquals(37.5, ethSw0.reverseResult.suggestedPfiShare[0][0], 0.05)
    }

    @Test
    fun `normalizeReferenceGdiPressureBar migrates legacy 240 bar default to 100 bar`() {
        assertEquals(100.0, normalizeReferenceGdiPressureBar(240.0), 1e-9)
        assertEquals(100.0, normalizeReferenceGdiPressureBar(0.0), 1e-9)
        assertEquals(100.0, normalizeReferenceGdiPressureBar(100.0), 1e-9)
        assertEquals(150.0, normalizeReferenceGdiPressureBar(150.0), 1e-9)
    }

    @Test
    fun `new MED17 car uses 0_7135 gasoline density and leaves non-EA855 unprofiled engine unset`(@TempDir tmp: File) {
        val store = ProjectStore(tmp)
        val customer = store.addCustomer("Tuner")
        val dummyBin = File(tmp, "4_0t.bin").apply { writeBytes(ByteArray(4096)) }

        val unprofiledNonEa855 = store.createCar(
            customerId = customer.id,
            name = "RS6 4.0T",
            family = EcuPlatform.MED17,
            stockBin = dummyBin,
            definitions = CarDefinitions(),
            profileName = Car.NO_PROFILE,
            partNumber = null,
        )
        assertEquals(0.7135, unprofiledNonEa855.setup.settings?.primaryFueling?.gasolineGramsPerCcm)
        assertEquals(0.7135, unprofiledNonEa855.setup.settings?.primaryFueling?.e0Density)
        assertTrue(unprofiledNonEa855.setup.hardware.displacementUnset)
        assertTrue(unprofiledNonEa855.setup.hardware.cylindersUnset)

        val bundledDaza = store.createCar(
            customerId = customer.id,
            name = "RS3 DAZA",
            family = EcuPlatform.MED17,
            stockBin = dummyBin,
            definitions = CarDefinitions(),
            profileName = "Audi RS3 / TTRS 2.5T DAZA — MED17.1.62 (DS1)",
            partNumber = null,
        )
        assertEquals(0.7135, bundledDaza.setup.settings?.primaryFueling?.gasolineGramsPerCcm)
        assertEquals(0.7135, bundledDaza.setup.settings?.primaryFueling?.e0Density)
        assertFalse(bundledDaza.setup.hardware.displacementUnset)
        assertFalse(bundledDaza.setup.hardware.cylindersUnset)
    }

    @Test
    fun `profile apply keeps stored gasoline densities in all three fields for bundled or auto-apply while user profile brings its own`(@TempDir tmp: File) {
        val store = ProjectStore(tmp)
        val controller = AppProjectController(store)
        try {
            val customer = store.addCustomer("Tuner")
            val dummyBin = File(tmp, "daza.bin").apply { writeBytes(ByteArray(4096)) }
            val bundledProfile = controller.defaultProfiles.value
                .first { it.ecuPlatform == EcuPlatform.MED17.name && it.name.contains("DAZA") }
            val userProfileSameName = bundledProfile.copy(
                primaryFueling = bundledProfile.primaryFueling.copy(
                    e0Density = 0.74,
                    gasolineGramsPerCcm = 0.74,
                ),
                openLoopFueling = bundledProfile.openLoopFueling.copy(
                    gasolineGramsPerCcm = 0.74,
                ),
            )
            val userProfileCustom = userProfileSameName.copy(name = "Tuner Custom E10")

            fun assertAllThreeDensities(expected: Double, carId: String, label: String) {
                val s = store.cars.value.first { it.id == carId }.setup.settings!!
                assertEquals(expected, s.primaryFueling.e0Density, 1e-6, "$label: primaryFueling.e0Density")
                assertEquals(expected, s.primaryFueling.gasolineGramsPerCcm, 1e-6, "$label: primaryFueling.gasolineGramsPerCcm")
                assertEquals(expected, s.openLoopFueling.gasolineGramsPerCcm, 1e-6, "$label: openLoopFueling.gasolineGramsPerCcm")
            }

            // 1. New MED17 car with bundled profile, auto-applied -> 0.7135 in all three fields
            val carNew = store.createCar(
                customerId = customer.id,
                name = "New DAZA",
                family = EcuPlatform.MED17,
                stockBin = dummyBin,
                definitions = CarDefinitions(),
                profileName = bundledProfile.name,
                partNumber = null,
                profileSource = Car.BUNDLED_PROFILE,
            )
            controller.openCar(carNew.id)
            controller.autoApplyProfileForCar(carNew.id, bundledProfile, emptyList())
            assertAllThreeDensities(0.7135, carNew.id, "new bundled auto-applied")

            // 2. Existing car with 0.755 -> unchanged on auto-apply AND when bundled profile is picked by hand
            val car755 = store.createCar(
                customerId = customer.id,
                name = "Legacy 0.755",
                family = EcuPlatform.MED17,
                stockBin = dummyBin,
                definitions = CarDefinitions(),
                profileName = bundledProfile.name,
                partNumber = null,
            )
            controller.openCar(car755.id)
            controller.updateCarSetup(car755.id) { setup ->
                val cur = setup.settings ?: bundledProfile
                setup.copy(
                    settings = cur.copy(
                        primaryFueling = cur.primaryFueling.copy(e0Density = 0.755, gasolineGramsPerCcm = 0.755),
                        openLoopFueling = cur.openLoopFueling.copy(gasolineGramsPerCcm = 0.755),
                    ),
                )
            }
            controller.autoApplyProfileForCar(car755.id, bundledProfile, emptyList())
            assertAllThreeDensities(0.755, car755.id, "existing 0.755 auto-applied")
            controller.applyProfile(bundledProfile, emptyList())
            assertAllThreeDensities(0.755, car755.id, "existing 0.755 bundled picked by hand")

            // 3. Existing car with 0.74 -> unchanged on auto-apply AND when bundled profile is picked by hand
            val car74 = store.createCar(
                customerId = customer.id,
                name = "Custom 0.74",
                family = EcuPlatform.MED17,
                stockBin = dummyBin,
                definitions = CarDefinitions(),
                profileName = bundledProfile.name,
                partNumber = null,
            )
            controller.openCar(car74.id)
            controller.updateCarSetup(car74.id) { setup ->
                val cur = setup.settings ?: bundledProfile
                setup.copy(
                    settings = cur.copy(
                        primaryFueling = cur.primaryFueling.copy(e0Density = 0.74, gasolineGramsPerCcm = 0.74),
                        openLoopFueling = cur.openLoopFueling.copy(gasolineGramsPerCcm = 0.74),
                    ),
                )
            }
            controller.autoApplyProfileForCar(car74.id, bundledProfile, emptyList())
            assertAllThreeDensities(0.74, car74.id, "existing 0.74 auto-applied")
            controller.applyProfile(bundledProfile, emptyList())
            assertAllThreeDensities(0.74, car74.id, "existing 0.74 bundled picked by hand")

            // 4. Tuner's own profile with 0.74 picked by hand -> brings 0.74 to all three fields
            controller.openCar(carNew.id)
            controller.applyProfile(userProfileCustom, emptyList())
            assertAllThreeDensities(0.74, carNew.id, "user profile picked by hand")

            // 5. New car with a tuner's profile named like a bundled one (#331) -> brings tuner's 0.74
            val carUserSameName = store.createCar(
                customerId = customer.id,
                name = "User Profile Same Name",
                family = EcuPlatform.MED17,
                stockBin = dummyBin,
                definitions = CarDefinitions(),
                profileName = userProfileSameName.name,
                partNumber = null,
                profileSource = Car.USER_PROFILE,
            )
            controller.openCar(carUserSameName.id)
            controller.autoApplyProfileForCar(carUserSameName.id, userProfileSameName, emptyList())
            assertAllThreeDensities(0.74, carUserSameName.id, "new car with user profile sharing bundled name")

            // 6. ME7 car is unchanged: bundled profile picked by hand applies its own density
            val bundledMe7 = controller.defaultProfiles.value
                .first { it.ecuPlatform == EcuPlatform.ME7.name }
            val carMe7 = store.createCar(
                customerId = customer.id,
                name = "ME7 S4",
                family = EcuPlatform.ME7,
                stockBin = dummyBin,
                definitions = CarDefinitions(),
                profileName = bundledMe7.name,
                partNumber = null,
            )
            controller.openCar(carMe7.id)
            controller.updateCarSetup(carMe7.id) { setup ->
                val cur = setup.settings ?: bundledMe7
                setup.copy(
                    settings = cur.copy(
                        primaryFueling = cur.primaryFueling.copy(gasolineGramsPerCcm = 0.74),
                        openLoopFueling = cur.openLoopFueling.copy(gasolineGramsPerCcm = 0.74),
                    ),
                )
            }
            controller.applyProfile(bundledMe7, emptyList())
            val me7Settings = store.cars.value.first { it.id == carMe7.id }.setup.settings!!
            assertEquals(bundledMe7.primaryFueling.gasolineGramsPerCcm, me7Settings.primaryFueling.gasolineGramsPerCcm, 1e-6)
            assertEquals(bundledMe7.openLoopFueling.gasolineGramsPerCcm, me7Settings.openLoopFueling.gasolineGramsPerCcm, 1e-6)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `legacy 240 bar car settings flow through applySettings and default reverseCalculate to 7_326 ms and 18_1 pct`() {
        val legacyDual = DualInjectionSettings(
            referenceDirectPressureBarAbsolute = 240.0,
            directInjectorFuelPressureBar = 240.0,
            referencePortDifferentialPressureBar = 3.0,
            portInjectorFuelPressureBar = 4.0,
            operatingManifoldPressureBarGauge = 0.0,
        )
        val uiState = DualInjectionHelpers.applySettings(
            state = DualInjectionUiState(),
            primary = PrimaryFuelingSettings(),
            dual = legacyDual,
        )
        assertEquals(100.0, uiState.split.referenceGdiPressure.toDouble(), 1e-6)
        val pressureCtx = DualInjectionHelpers.buildPressureContext(uiState.split)
        val onTime = PfiShareCalculator.calculateInjectionOnTime(
            rpm = 6000.0,
            loadPercent = 300.0,
            pfiSharePercent = 0.0,
            portKrkte = 0.238396,
            directKrkte = 0.032156,
            pressureContext = pressureCtx,
            targetLambda = 0.85,
        )
        assertEquals(7.326, onTime.directOnTimeMs, 0.02)

        val reverse = PfiShareCalculator.reverseCalculate(
            targetDiOnTimeMs = 6.0,
            rpmBins = doubleArrayOf(6000.0),
            loadBins = doubleArrayOf(300.0),
            portKrkte = 0.238396,
            directKrkte = 0.032156,
            pressureContext = null,
            targetLambda = 0.85,
        )
        assertEquals(18.1, reverse.suggestedPfiShare[0][0], 0.2)
    }

    @Test
    fun `resolvePfiShareWriteBatchOrThrow rejects invalid input instead of returning missing-map empty batch`() {
        val invalid = DualInjectionUiState(
            split = ui.screens.dualinjection.SplitCalculatorTabState(
                targetDiOnTimeMs = "not-a-number",
                portKrkte = "0.238396",
                diKrkte = "0.032156",
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            DualInjectionHelpers.resolvePfiShareWriteBatchOrThrow(
                state = invalid,
                tables = emptyList(),
                policy = ecu.registry.EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy,
                loadedLogData = null,
            )
        }
    }
}
