package ui.screens.configuration

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import support.runComposeUiTest
import support.runDesktopComposeUiTest
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #638: real-wiring Compose tests for [AutoApplyProfile] and Setup's cleared direct injector size.
 */
@OptIn(ExperimentalTestApi::class)
class AutoApplyPreservesSettingsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun writeUnmatchedXdfAndBin(
        dir: File,
        prefix: String,
        tableTitle: String = "UNRELATED_CALIBRATION_TABLE",
        tableDesc: String = "No profile maps resolve against this table",
        unit: String = "deg",
        binBytes: ByteArray = ByteArray(64),
    ): Pair<File, File> {
        val xdf = File(dir, "${prefix}_unmatched.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFTABLE uniqueid="0x1">
                    <title>$tableTitle</title>
                    <description>$tableDesc</description>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0x04" mmedelementsizebits="16" mmedtypeflags="0x02" mmedrowcount="1" mmedcolcount="1"/>
                      <units>$unit</units>
                      <MATH equation="0.1 * X"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent(),
            )
        }
        val bin = File(dir, "${prefix}_stock.bin").apply {
            writeBytes(binBytes)
        }
        return xdf to bin
    }

    @Test
    fun `cleared DNWA direct injector size stays cleared after closing and reopening with no resolved maps`(
        @TempDir dir: File,
    ) {
        val storeDir = File(dir, "store")
        // A port-injector latency table tells Setup the file has port injection (showing the DNWA/DAZA picker),
        // while matching none of DNWA's map definitions so configuredMapCount stays 0.
        val (xdf, bin) = writeUnmatchedXdfAndBin(
            dir = dir,
            prefix = "dnwa",
            tableTitle = "Port injector dead time (TVUB)",
            tableDesc = "PFI latency",
            unit = "ms",
        )
        val carId: String
        val settingsBeforeClose: data.profile.ConfigurationProfile?
        val hardwareBeforeClose: data.project.CarHardware

        TestCarFixture.unconfined(root = storeDir, deleteRootOnClose = false).use { fixture ->
            val dnwa = fixture.controller.defaultProfiles.value.single {
                it.ecuPlatform == EcuPlatform.MED17.name && it.name.contains("DNWA")
            }
            val customer = fixture.ensureCustomer("Shop")
            val created = fixture.controller.createCar(
                customerId = customer.id,
                name = "RS3 DNWA",
                family = EcuPlatform.MED17,
                stockBin = bin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = dnwa.name,
                partNumber = null,
                workingBin = bin,
                profileSource = Car.BUNDLED_PROFILE,
            )
            carId = created.id
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(carId)
            fixture.awaitTables()

            runDesktopComposeUiTest(width = 1440, height = 4000) {
                setContent {
                    MxTTheme {
                        fixture.ProvideKoin {
                            ConfigurationScreen(NavigationState())
                        }
                    }
                }
                waitForIdle()

                assertEquals(0, fixture.workspace.configuredMapCount(fixture.tables))
                assertNull(fixture.settings.hardware.value.directCcMinAt100Bar)
                assertEquals(1333.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
                onNodeWithTag("setup-direct-injectors").assertTextEquals("DNWA original")

                onNodeWithTag("setup-direct-injectors").performScrollTo().performClick()
                waitForIdle()
                onNodeWithTag("setup-direct-injectors-option-Unspecified", useUnmergedTree = true).performClick()
                waitForIdle()

                onNodeWithTag("setup-direct-injectors").assertTextEquals("Unspecified")
                assertNull(fixture.settings.hardware.value.directCcMinAt100Bar)
                assertEquals(1077.0, fixture.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
            }

            val savedBeforeClose = fixture.openCar!!
            settingsBeforeClose = savedBeforeClose.setup.settings
            hardwareBeforeClose = savedBeforeClose.setup.hardware
            assertNotNull(settingsBeforeClose)
        }

        // Reopen on the same ProjectStore with real wiring and real AutoApplyProfile inside Setup.
        TestCarFixture.unconfined(root = storeDir, deleteRootOnClose = false).use { reopened ->
            reopened.controller.openCar(carId)
            reopened.awaitTables()

            runDesktopComposeUiTest(width = 1440, height = 4000) {
                setContent {
                    MxTTheme {
                        reopened.ProvideKoin {
                            ConfigurationScreen(NavigationState())
                        }
                    }
                }
                waitForIdle()

                assertEquals(0, reopened.workspace.configuredMapCount(reopened.tables))
                onNodeWithTag("setup-direct-injectors").assertTextEquals("Unspecified")
            }

            val carAfterReopen = reopened.openCar!!
            assertEquals(settingsBeforeClose, carAfterReopen.setup.settings)
            assertEquals(hardwareBeforeClose, carAfterReopen.setup.hardware)
            assertNotEquals(1333.0, reopened.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
            assertEquals(1077.0, reopened.settings.loadDualInjectionSettings().directInjectorFlowRateCcMin)
        }
    }

    @Test
    fun `unprofiled car on Setup keeps typed settings across two table loads and brings first bundled profile once when empty`(
        @TempDir dir: File,
    ) {
        // Case A: profileName == null, settings present before tables load -> typed values and defaults around them survive two table loads.
        val storeA = File(dir, "store-a")
        val (xdfA, binA) = writeUnmatchedXdfAndBin(dir, "unprofiled_a")
        val carAId: String
        val expectedSettingsA: data.profile.ConfigurationProfile

        TestCarFixture.unconfined(root = storeA, deleteRootOnClose = false).use { fixture ->
            val customer = fixture.ensureCustomer("Shop")
            val car = fixture.controller.createCar(
                customerId = customer.id,
                name = "S4 Unprofiled Typed",
                family = EcuPlatform.ME7,
                stockBin = binA,
                definitions = CarDefinitions(),
                profileName = null,
                partNumber = null,
                workingBin = binA,
            )
            carAId = car.id
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(carAId)

            fixture.settings.savePlsolSettings(fixture.settings.loadPlsolSettings().copy(kfurl = 0.131))
            fixture.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "typed_rpm_col")

            fixture.workspace.selectXdfFile(xdfA)
            fixture.awaitTables()
            expectedSettingsA = fixture.openCar!!.setup.settings!!

            // First table load on Setup's AutoApplyProfile (onlyWhenRecorded = false).
            runComposeUiTest {
                setContent {
                    fixture.ProvideKoin {
                        AutoApplyProfile(navState = NavigationState())
                    }
                }
                waitForIdle()
            }
            assertEquals(expectedSettingsA, fixture.openCar!!.setup.settings)
        }

        // Second table load on reopen.
        TestCarFixture.unconfined(root = storeA, deleteRootOnClose = false).use { reopened ->
            reopened.controller.openCar(carAId)
            reopened.awaitTables()

            runComposeUiTest {
                setContent {
                    reopened.ProvideKoin {
                        AutoApplyProfile(navState = NavigationState())
                    }
                }
                waitForIdle()
            }

            val afterTwoLoads = reopened.openCar!!.setup.settings!!
            assertEquals(expectedSettingsA, afterTwoLoads)
            assertEquals(0.131, afterTwoLoads.plsol.kfurl, 1e-6)
            assertEquals("typed_rpm_col", afterTwoLoads.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER.name])
            // D3: defaults around the typed value stayed app defaults (not overlaid by MBox's 2.7).
            assertEquals(2.6976, afterTwoLoads.primaryFueling.displacement, 1e-6)
        }

        // Case B: profileName == null, no settings -> first bundled ME7 profile (MBox) arrives once, then a typed change survives.
        val storeB = File(dir, "store-b")
        val (xdfB, binB) = writeUnmatchedXdfAndBin(dir, "unprofiled_b")
        val carBId: String
        val expectedAfterEditB: data.profile.ConfigurationProfile

        TestCarFixture.unconfined(root = storeB, deleteRootOnClose = false).use { fixture ->
            val customer = fixture.ensureCustomer("Shop")
            val car = fixture.controller.createCar(
                customerId = customer.id,
                name = "S4 Unprofiled Empty",
                family = EcuPlatform.ME7,
                stockBin = binB,
                definitions = CarDefinitions(xdf = xdfB.absolutePath),
                profileName = null,
                partNumber = null,
                workingBin = binB,
            )
            carBId = car.id
            assertNull(car.setup.settings)
            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(carBId)
            fixture.awaitTables()

            runComposeUiTest {
                setContent {
                    fixture.ProvideKoin {
                        AutoApplyProfile(navState = NavigationState())
                    }
                }
                waitForIdle()
            }

            // First bundled ME7 profile in profiles/index.txt is MBox (displacement 2.7, RPM header "nmot").
            val firstBrought = assertNotNull(fixture.openCar!!.setup.settings)
            assertEquals(2.7, firstBrought.primaryFueling.displacement, 1e-6)
            assertEquals("nmot", firstBrought.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER.name])

            // Now change a value and verify a second table load does not overwrite it.
            fixture.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "after_first_rpm")
            fixture.settings.savePlsolSettings(fixture.settings.loadPlsolSettings().copy(kfurl = 0.142))
            expectedAfterEditB = fixture.openCar!!.setup.settings!!
        }

        TestCarFixture.unconfined(root = storeB, deleteRootOnClose = false).use { reopened ->
            reopened.controller.openCar(carBId)
            reopened.awaitTables()

            runComposeUiTest {
                setContent {
                    reopened.ProvideKoin {
                        AutoApplyProfile(navState = NavigationState())
                    }
                }
                waitForIdle()
            }

            val afterSecondLoad = reopened.openCar!!.setup.settings!!
            assertEquals(expectedAfterEditB, afterSecondLoad)
            assertEquals("after_first_rpm", afterSecondLoad.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER.name])
            assertEquals(0.142, afterSecondLoad.plsol.kfurl, 1e-6)
        }
    }

    @Test
    fun `new MED17 car with null profile and unrecognised BIN marks engine unset through Setup auto-apply while EA855 BIN keeps flags false`(
        @TempDir dir: File,
    ) {
        // 1. New MED17 car, profileName = null, BIN without EA855 part number -> both flags true, and still true after Setup's AutoApplyProfile.
        val storeDir = File(dir, "store-null-med17")
        val (xdf, unknownBin) = writeUnmatchedXdfAndBin(dir, "med17_unknown", binBytes = ByteArray(128))
        TestCarFixture.unconfined(root = storeDir).use { fixture ->
            val customer = fixture.ensureCustomer("Shop")
            val created = fixture.controller.createCar(
                customerId = customer.id,
                name = "MED17 Unknown",
                family = EcuPlatform.MED17,
                stockBin = unknownBin,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = null,
                partNumber = null,
                workingBin = unknownBin,
            )
            assertTrue(created.setup.hardware.displacementUnset, "null-profile non-EA855 MED17 must mark displacement unset")
            assertTrue(created.setup.hardware.cylindersUnset, "null-profile non-EA855 MED17 must mark cylinders unset")

            fixture.controller.openCustomer(customer.id)
            fixture.controller.openCar(created.id)
            fixture.awaitTables()

            runComposeUiTest {
                setContent {
                    fixture.ProvideKoin {
                        AutoApplyProfile(navState = NavigationState())
                    }
                }
                waitForIdle()
            }

            val afterSetup = fixture.openCar!!
            assertTrue(afterSetup.setup.hardware.displacementUnset, "displacementUnset must stay true after Setup auto-apply")
            assertTrue(afterSetup.setup.hardware.cylindersUnset, "cylindersUnset must stay true after Setup auto-apply")

            // 2. Recognised EA855 BIN with profileName = null keeps both flags false.
            val ea855Bytes = ByteArray(128).also { buf ->
                val pn = "8S0907404".toByteArray(Charsets.ISO_8859_1)
                pn.copyInto(buf, destinationOffset = 16)
            }
            val (_, ea855Bin) = writeUnmatchedXdfAndBin(dir, "med17_ea855", binBytes = ea855Bytes)
            val ea855Car = fixture.controller.createCar(
                customerId = customer.id,
                name = "MED17 EA855",
                family = EcuPlatform.MED17,
                stockBin = ea855Bin,
                definitions = CarDefinitions(),
                profileName = null,
                partNumber = null,
                workingBin = ea855Bin,
            )
            assertFalse(ea855Car.setup.hardware.displacementUnset, "recognised EA855 BIN must keep displacementUnset false")
            assertFalse(ea855Car.setup.hardware.cylindersUnset, "recognised EA855 BIN must keep cylindersUnset false")
            assertEquals(2.48, ea855Car.setup.settings!!.primaryFueling.displacement, 1e-6)
            assertEquals(5, ea855Car.setup.settings!!.primaryFueling.numCylinders)

            // 3. Other families (ME7) with profileName = null are unchanged.
            val me7Car = fixture.controller.createCar(
                customerId = customer.id,
                name = "ME7 Null Profile",
                family = EcuPlatform.ME7,
                stockBin = unknownBin,
                definitions = CarDefinitions(),
                profileName = null,
                partNumber = null,
                workingBin = unknownBin,
            )
            assertNull(me7Car.setup.settings)
            assertFalse(me7Car.setup.hardware.displacementUnset)
            assertFalse(me7Car.setup.hardware.cylindersUnset)
        }

        // 4. An already-saved MED17 car with profileName = null and flags false keeps them false when reopened.
        val legacyStoreDir = File(dir, "store-saved-med17")
        val legacyCustomer = ProjectStore(legacyStoreDir).addCustomer("Shop")
        val savedId = "saved-null-med17"
        val savedJson = """
            {
              "id": "$savedId",
              "customerId": "${legacyCustomer.id}",
              "name": "Saved Null MED17",
              "family": "MED17",
              "setup": {
                "maps": {},
                "kfzwSwitchMaps": [],
                "settings": {
                  "name": "Saved",
                  "ecuPlatform": "MED17",
                  "primaryFueling": { "displacement": 2.0, "numCylinders": 4 }
                },
                "hardware": {
                  "displacementUnset": false,
                  "cylindersUnset": false
                }
              },
              "revisions": [],
              "createdAt": "2025-01-01T00:00:00Z"
            }
        """.trimIndent()
        File(legacyStoreDir, "cars/$savedId").mkdirs()
        File(legacyStoreDir, "cars/$savedId/car.json").writeText(savedJson)
        val expectedSaved = json.decodeFromString(Car.serializer(), savedJson)

        TestCarFixture.unconfined(root = legacyStoreDir).use { reopened ->
            reopened.controller.openCar(savedId)
            val loaded = reopened.openCar!!
            assertFalse(loaded.setup.hardware.displacementUnset)
            assertFalse(loaded.setup.hardware.cylindersUnset)
            assertEquals(expectedSaved.setup.settings, loaded.setup.settings)
        }
    }
}
