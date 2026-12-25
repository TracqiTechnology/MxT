package data.logs

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarSetup
import ecu.api.EcuLogAdapter.LogConsumer
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogChannelCheckTest {

    private fun car(
        family: EcuPlatform = EcuPlatform.ME7,
        me7Headers: Map<String, String> = emptyMap(),
        med17Headers: Map<String, String> = emptyMap(),
    ): Car = Car(
        id = "car-1",
        customerId = "cust-1",
        name = "Test car",
        family = family,
        setup = CarSetup(
            settings = ConfigurationProfile(
                name = "test",
                ecuPlatform = family.name,
                logHeaders = me7Headers,
                med17LogHeaders = med17Headers,
            )
        ),
        createdAt = "2026-01-01T00:00:00Z",
    )

    private fun stored(kind: LogKind, signals: List<String>): StoredLog = StoredLog(
        carId = "car-1",
        revision = 0,
        file = File("R0/log.csv"),
        origin = LogOrigin.IMPORTED,
        originalName = "log.csv",
        addedAt = "2026-01-01T00:00:00Z",
        sha256 = "deadbeef",
        facts = LogFacts(kind = kind, signals = signals, rows = 100),
    )

    @Test
    fun `flags missing tans on ME7 and DS1 logs for LDRPID, INTAKE_TEMP, and OPTIMIZER`() {
        val me7NoTans = stored(LogKind.ME7LOGGER_CSV, listOf("TIME", "nmot", "wdkba", "ldtvm", "pssol_w", "pvdks_w", "pus_w", "rlsol_w", "rl_w"))
        val me7Car = car(EcuPlatform.ME7)
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(me7Car, LogConsumer.LDRPID, me7NoTans))
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(me7Car, LogConsumer.INTAKE_TEMP, me7NoTans))
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(me7Car, LogConsumer.OPTIMIZER, me7NoTans))

        val ds1NoTans = stored(
            LogKind.DS1_CSV,
            listOf(
                "Time(s)",
                "Eng spd(nmot_w) (1/min)",
                "Throttle(wdkba) (%)",
                "WG(tvldste_w) (%)",
                "Pre-throttle(pvdg1_w) (hPa)",
                "Baro(pu_w) (hPa)",
                "Load(rl_w) (%)",
            ),
        )
        val med17Car = car(EcuPlatform.MED17)
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(med17Car, LogConsumer.LDRPID, ds1NoTans))
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(med17Car, LogConsumer.INTAKE_TEMP, ds1NoTans))
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(med17Car, LogConsumer.OPTIMIZER, ds1NoTans))
        assertEquals(emptyList(), LogChannelCheck.missingChannels(med17Car, LogConsumer.PLSOL, ds1NoTans))
    }

    @Test
    fun `WDKUGDN respects custom INTAKE_CAM_ANGLE_HEADER override`() {
        val defaultCar = car(EcuPlatform.ME7)
        val logWithWnwi = stored(LogKind.ME7LOGGER_CSV, listOf("TIME", "nmot", "wdkba", "wnwi_w"))
        assertEquals(listOf("wnwsrm_w"), LogChannelCheck.missingChannels(defaultCar, LogConsumer.WDKUGDN, logWithWnwi))

        val customCar = car(
            EcuPlatform.ME7,
            me7Headers = mapOf(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.name to "wnwi_w"),
        )
        assertEquals(emptyList(), LogChannelCheck.missingChannels(customCar, LogConsumer.WDKUGDN, logWithWnwi))

        val logWithoutCam = stored(LogKind.ME7LOGGER_CSV, listOf("TIME", "nmot", "wdkba"))
        assertEquals(listOf("wnwi_w"), LogChannelCheck.missingChannels(customCar, LogConsumer.WDKUGDN, logWithoutCam))
    }

    @Test
    fun `real MED9 ldrpid_log csv with nmot_w has zero false flags on boost tools`() {
        val file = File("example/med9/logs/ldrpid_log.csv")
        assertTrue(file.isFile, "Missing fixture: ${file.path}")
        val facts = LogDetector.inspect(file)
        val med9Car = car(
            EcuPlatform.MED9,
            me7Headers = mapOf(Me7LogFileContract.Header.RPM_COLUMN_HEADER.name to "nmot_w"),
        )
        val log = StoredLog("car-1", 0, file, LogOrigin.IMPORTED, file.name, null, "sha", facts)
        for (consumer in listOf(LogConsumer.LDRPID, LogConsumer.PLSOL, LogConsumer.KFVPDKSD, LogConsumer.INTAKE_TEMP)) {
            assertEquals(emptyList(), LogChannelCheck.missingChannels(med9Car, consumer, log), "Unexpected missing channel for $consumer")
        }
        // This log has plsol_w and no pssol_w, so the Optimizer's parser cannot read it.
        assertEquals(listOf("pssol_w"), LogChannelCheck.missingChannels(med9Car, LogConsumer.OPTIMIZER, log))
        // Also works even with default ME7 header config because nmot_w is accepted as an alias for nmot.
        assertEquals(emptyList(), LogChannelCheck.missingChannels(LogHeaderConfig.DEFAULT, LogConsumer.LDRPID, facts.kind, facts.signals))
    }

    @Test
    fun `an ME7 log without the setpoint and requested load the Optimizer reads is flagged for it`() {
        // log_typical_20190714_085416 logs plsol and rl_w, not pssol_w: the Optimizer cannot read it.
        val log = stored(
            LogKind.ME7LOGGER_CSV,
            listOf("TimeStamp", "nmot", "wdkba", "ldtvm", "plsol", "pvdks_w", "pus_w", "rl", "rl_w", "rlsol_w", "tans"),
        )

        assertEquals(listOf("pssol_w"), LogChannelCheck.missingChannels(car(EcuPlatform.ME7), LogConsumer.OPTIMIZER, log))

        val bare = stored(LogKind.ME7LOGGER_CSV, listOf("TimeStamp", "nmot", "wdkba", "pssol_w", "pvdks_w", "pus_w", "rl_w", "tans"))
        assertEquals(listOf("ldtvm", "rlsol_w"), LogChannelCheck.missingChannels(car(EcuPlatform.ME7), LogConsumer.OPTIMIZER, bare))
    }
}
