package data.logs

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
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
    fun `Logger percent trims satisfy the MED17 Fuel Trim step`() {
        val recording = stored(LogKind.MXT_LOGGER_CSV, listOf("Time", "nmot_w", "rl_w", "stft_pct", "ltft_pct"))
        assertEquals(emptyList(), LogChannelCheck.missingChannels(car(EcuPlatform.MED17), LogConsumer.FUEL_TRIM, recording, config = LogHeaderConfig.DEFAULT))
    }

    @Test
    fun `MED17 pages name the row channels for their definition`() {
        val med17 = car(EcuPlatform.MED17)
        val signals = listOf("Time(s)", "nmot_w", "rl_w", "dwkrz_0")
        val recording = stored(LogKind.MXT_LOGGER_CSV, signals)

        assertEquals(
            listOf("fwnwe", "fwnwa", "flb_w", "Ign_bVlvLExNxtIAs"),
            LogChannelCheck.missingChannels(med17, LogConsumer.KFZW_KNOCK, recording, platform = domain.model.platform.CalibrationPlatform.STOCK, config = LogChannelCheck.headerConfigFor(med17.setup.settings)),
        )
        assertEquals(
            listOf("map switch of a DS1 log", "ethanol content of a DS1 log", "ignition blend of a DS1 log"),
            LogChannelCheck.missingChannels(med17, LogConsumer.KFZW_KNOCK, recording, platform = domain.model.platform.CalibrationPlatform.MED17_DS1, config = LogChannelCheck.headerConfigFor(med17.setup.settings)),
        )
        val ds1 = stored(LogKind.DS1_CSV, signals + listOf("mapswitch", "ethanolpercent", "blendignition"))
        assertEquals(
            emptyList(),
            LogChannelCheck.missingChannels(med17, LogConsumer.KFZW_KNOCK, ds1, platform = domain.model.platform.CalibrationPlatform.MED17_DS1, config = LogChannelCheck.headerConfigFor(med17.setup.settings)),
        )
    }

    @Test
    fun `every column an ME7 page's parser cannot do without is flagged, and no other`() {
        val source = File("example/me7/logs/me7/log_typical_20200825_141742.csv")
        val dir = File.createTempFile("channels", "").apply { delete(); mkdirs() }
        val types = mapOf(
            LogConsumer.OPEN_LOOP to Me7LogParser.LogType.OPEN_LOOP,
            LogConsumer.CLOSED_LOOP to Me7LogParser.LogType.CLOSED_LOOP,
            LogConsumer.LDRPID to Me7LogParser.LogType.LDRPID,
            LogConsumer.KFVPDKSD to Me7LogParser.LogType.KFVPDKSD,
            LogConsumer.OPTIMIZER to Me7LogParser.LogType.OPTIMIZER,
            LogConsumer.PLSOL to Me7LogParser.LogType.PLSOL,
        )
        // The time column is in ME7Logger's alias row, and a file without one is not recognised as a log at all.
        val columns = Me7LogFileContract.Header.entries.filterNot {
            it == Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER || it == Me7LogFileContract.Header.START_TIME_HEADER
        }.map { it.defaultHeader }
        val me7Car = car()
        try {
            for (column in columns) {
                val file = File(dir, "without_$column.csv").apply { writeBytes(withoutColumn(source, column, required = false)) }
                val log = StoredLog("car-1", 0, file, LogOrigin.IMPORTED, file.name, null, "sha", LogDetector.inspect(file))
                for ((consumer, type) in types) {
                    val refused = Me7LogParser().parseLogFile(type, file)[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]
                        .isNullOrEmpty()
                    val flagged = LogChannelCheck.missingChannels(me7Car, consumer, log, config = LogChannelCheck.headerConfigFor(me7Car.setup.settings))
                    // tans is used by LDRPID and the Optimizer where logged; their parsers read a file without it.
                    val optionalTans = column == "tans" && (consumer == LogConsumer.LDRPID || consumer == LogConsumer.OPTIMIZER)
                    val expected = if (refused || optionalTans) listOf(column) else emptyList()
                    assertEquals(expected, flagged, "$consumer without $column")
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `every column a DS1 page's parser cannot do without is flagged, and no other`() {
        val signals = listOf(
            "nmot_w", "wdkba", "tvldste_w", "pu_w", "psrg_w", "rl_w", "rlsol_w", "pvds_w", "frm_w", "fra_w",
            "InjSys_facPrtnPfiTar", "tans",
        )
        val dir = File.createTempFile("ds1channels", "").apply { delete(); mkdirs() }
        val types = mapOf(
            LogConsumer.LDRPID to Med17LogParser.LogType.LDRPID,
            LogConsumer.OPTIMIZER to Med17LogParser.LogType.OPTIMIZER,
            LogConsumer.PLSOL to Med17LogParser.LogType.PLSOL,
            LogConsumer.FUEL_TRIM to Med17LogParser.LogType.FUEL_TRIM,
            LogConsumer.DUAL_INJECTION to Med17LogParser.LogType.PFI_SPLIT,
        )
        val med17 = car(EcuPlatform.MED17)
        try {
            for (removed in signals) {
                val kept = signals - removed
                val file = File(dir, "without_$removed.csv").apply {
                    writeText(
                        "DS1 firmware:1.0,WUAZZZ8V0JA900001,MED17_1_62,Modified,Last flash:/sd/a.bin\n" +
                            (listOf("Time(s)") + kept.map { "x($it)(-)" }).joinToString(",") + "\n" +
                            "0.0," + kept.joinToString(",") { "1.0" } + "\n",
                    )
                }
                val log = StoredLog("car-1", 0, file, LogOrigin.IMPORTED, file.name, null, "sha", LogDetector.inspect(file))
                for ((consumer, type) in types) {
                    val refused = runCatching { Med17LogParser().parseLogFile(type, file) }.isFailure
                    val flagged = LogChannelCheck.missingChannels(med17, consumer, log, config = LogChannelCheck.headerConfigFor(med17.setup.settings))
                    val optionalTans = removed == "tans" && (consumer == LogConsumer.LDRPID || consumer == LogConsumer.OPTIMIZER)
                    val expected = if (refused || optionalTans) 1 else 0
                    assertEquals(expected, flagged.size, "$consumer without $removed: $flagged")
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tools with readers of their own flag what those readers need`() {
        fun me7(vararg signals: String) = stored(LogKind.ME7LOGGER_CSV, signals.toList())
        val me7Car = car()
        // FKKVS reads nmot, an injection time and the short-term trim, and no load.
        assertEquals(emptyList(), LogChannelCheck.missingChannels(me7Car, LogConsumer.FKKVS, me7("TimeStamp", "nmot", "te_w", "frm_w"), config = LogChannelCheck.headerConfigFor(me7Car.setup.settings)))
        assertEquals(
            listOf("ti_b1"),
            LogChannelCheck.missingChannels(me7Car, LogConsumer.FKKVS, me7("TimeStamp", "nmot", "rl_w", "fr_w"), config = LogChannelCheck.headerConfigFor(me7Car.setup.settings)),
        )
        // The knock overlay reads ME7Logger's dwkrz or wkrdya columns.
        assertEquals(
            emptyList(),
            LogChannelCheck.missingChannels(me7Car, LogConsumer.KFZW_KNOCK, me7("TimeStamp", "nmot", "rl_w", "wkrdya_1"), config = LogChannelCheck.headerConfigFor(me7Car.setup.settings)),
        )
        // A MED17 car reads its MxT Logger recordings with the MED17 column names.
        val recording = stored(LogKind.MXT_LOGGER_CSV, listOf("TIME", "nmot_w", "rl_w", "frm_w", "fra_w"))
        assertEquals(emptyList(), LogChannelCheck.missingChannels(car(EcuPlatform.MED17), LogConsumer.FUEL_TRIM, recording, config = LogHeaderConfig.DEFAULT))
    }

    @Test
    fun `flags missing tans on ME7 and DS1 logs for LDRPID, INTAKE_TEMP, and OPTIMIZER`() {
        val me7NoTans = stored(LogKind.ME7LOGGER_CSV, listOf("TIME", "nmot", "wdkba", "ldtvm", "pssol_w", "pvdks_w", "pus_w", "rlsol_w", "rl_w", "gangi"))
        val me7Car = car(EcuPlatform.ME7)
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(me7Car, LogConsumer.LDRPID, me7NoTans, config = LogChannelCheck.headerConfigFor(me7Car.setup.settings)))
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(me7Car, LogConsumer.INTAKE_TEMP, me7NoTans, config = LogChannelCheck.headerConfigFor(me7Car.setup.settings)))
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(me7Car, LogConsumer.OPTIMIZER, me7NoTans, config = LogChannelCheck.headerConfigFor(me7Car.setup.settings)))

        val ds1NoTans = stored(
            LogKind.DS1_CSV,
            listOf(
                "Time(s)",
                "Eng spd(nmot_w) (1/min)",
                "Throttle(wdkba) (%)",
                "WG(tvldste_w) (%)",
                "Pre-throttle(pvdg1_w) (hPa)",
                "Boost(psrg_w) (hPa)",
                "Req boost(pvds_w) (hPa)",
                "Req load(rlsol_w) (%)",
                "Baro(pu_w) (hPa)",
                "Load(rl_w) (%)",
            ),
        )
        val med17Car = car(EcuPlatform.MED17)
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(med17Car, LogConsumer.LDRPID, ds1NoTans, config = LogChannelCheck.headerConfigFor(med17Car.setup.settings)))
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(med17Car, LogConsumer.INTAKE_TEMP, ds1NoTans, config = LogChannelCheck.headerConfigFor(med17Car.setup.settings)))
        assertEquals(listOf("tans"), LogChannelCheck.missingChannels(med17Car, LogConsumer.OPTIMIZER, ds1NoTans, config = LogChannelCheck.headerConfigFor(med17Car.setup.settings)))
        assertEquals(emptyList(), LogChannelCheck.missingChannels(med17Car, LogConsumer.PLSOL, ds1NoTans, config = LogChannelCheck.headerConfigFor(med17Car.setup.settings)))
    }

    @Test
    fun `MED17 UDS recordings with tanslin satisfy intake air temperature in LogChannelCheck and Med17LogParser`() {
        val med17Car = car(EcuPlatform.MED17)
        val udsLogWithTanslin = stored(
            LogKind.MXT_LOGGER_CSV,
            listOf(
                "TimeStamp", "nmot_w", "wdkba", "ldtvm_w", "pvdg1_w", "psrg_w",
                "pvds_w", "rlsol_w", "pu_w", "rl_w", "tanslin",
            ),
        )
        assertEquals(emptyList(), LogChannelCheck.missingChannels(med17Car, LogConsumer.LDRPID, udsLogWithTanslin, config = LogChannelCheck.headerConfigFor(med17Car.setup.settings)))
        assertEquals(emptyList(), LogChannelCheck.missingChannels(med17Car, LogConsumer.OPTIMIZER, udsLogWithTanslin, config = LogChannelCheck.headerConfigFor(med17Car.setup.settings)))
        assertEquals(emptyList(), LogChannelCheck.missingChannels(med17Car, LogConsumer.INTAKE_TEMP, udsLogWithTanslin, config = LogChannelCheck.headerConfigFor(med17Car.setup.settings)))

        val csv = File.createTempFile("med17_tanslin_", ".csv")
        try {
            csv.writeText(
                """
                ; MxT Logger Export
                TimeStamp, nmot_w, wdkba, ldtvm_w, pvdg1_w, psrg_w, pvds_w, rlsol_w, pu_w, rl_w, tanslin
                sec.ms, rpm, %, %, mbar, mbar, mbar, %, mbar, %, C
                "TIME","EngineSpeed","ThrottlePlateAngle","WastegateDutyCycle","PreThrottlePressureActual","ManifoldPressureActualB1","BoostPressureSpecified","RequestedEngineLoad","BaroPressureSensor","AbsoluteEngineLoad","IntakeAirTemperatureLinear"
                0.100, 3500.0, 99.6, 68.0, 2150.0, 2120.0, 2160.0, 175.0, 1006.1, 173.5, 28.5
                """.trimIndent() + "\n",
            )
            val parser = Med17LogParser()
            val opt = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, csv)
            assertEquals(listOf(28.5), opt.getValue( data.contract.Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER))
            val ldr = parser.parseLogFile(Med17LogParser.LogType.LDRPID, csv)
            assertEquals(listOf(28.5), ldr.getValue(data.contract.Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER))
            val plsol = parser.parseLogFile(Med17LogParser.LogType.PLSOL, csv)
            assertEquals(listOf(28.5), plsol.getValue(data.contract.Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER))
        } finally {
            csv.delete()
        }
    }

    @Test
    fun `WDKUGDN respects custom INTAKE_CAM_ANGLE_HEADER override`() {
        val defaultCar = car(EcuPlatform.ME7)
        val logWithWnwi = stored(LogKind.ME7LOGGER_CSV, listOf("TIME", "nmot", "wdkba", "wnwi_w"))
        assertEquals(listOf("wnwsrm_w"), LogChannelCheck.missingChannels(defaultCar, LogConsumer.WDKUGDN, logWithWnwi, config = LogChannelCheck.headerConfigFor(defaultCar.setup.settings)))

        val customCar = car(
            EcuPlatform.ME7,
            me7Headers = mapOf(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.name to "wnwi_w"),
        )
        assertEquals(emptyList(), LogChannelCheck.missingChannels(customCar, LogConsumer.WDKUGDN, logWithWnwi, config = LogChannelCheck.headerConfigFor(customCar.setup.settings)))

        val logWithoutCam = stored(LogKind.ME7LOGGER_CSV, listOf("TIME", "nmot", "wdkba"))
        assertEquals(listOf("wnwi_w"), LogChannelCheck.missingChannels(customCar, LogConsumer.WDKUGDN, logWithoutCam, config = LogChannelCheck.headerConfigFor(customCar.setup.settings)))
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
            assertEquals(emptyList(), LogChannelCheck.missingChannels(med9Car, consumer, log, config = LogChannelCheck.headerConfigFor(med9Car.setup.settings)), "Unexpected missing channel for $consumer")
        }
        // This log has plsol_w and no pssol_w, so the Optimizer's parser cannot read it.
        assertEquals(listOf("pssol_w"), LogChannelCheck.missingChannels(med9Car, LogConsumer.OPTIMIZER, log, config = LogChannelCheck.headerConfigFor(med9Car.setup.settings)))
        // Without the profile the LDRPID parser looks for nmot and reads no row of this file.
        assertEquals(listOf("nmot"), LogChannelCheck.missingChannels(LogHeaderConfig.DEFAULT, LogConsumer.LDRPID, facts.kind, facts.signals))
        assertTrue(
            Me7LogParser().parseLogFile(Me7LogParser.LogType.LDRPID, file)[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]
                .isNullOrEmpty(),
        )
    }

    @Test
    fun `an ME7 log without the setpoint and requested load the Optimizer reads is flagged for it`() {
        // log_typical_20190714_085416 logs plsol and rl_w, not pssol_w: the Optimizer cannot read it.
        val log = stored(
            LogKind.ME7LOGGER_CSV,
            listOf("TimeStamp", "nmot", "wdkba", "ldtvm", "plsol", "pvdks_w", "pus_w", "rl", "rl_w", "rlsol_w", "tans"),
        )

        assertEquals(listOf("pssol_w"), LogChannelCheck.missingChannels(car(EcuPlatform.ME7), LogConsumer.OPTIMIZER, log, config = LogHeaderConfig.DEFAULT))

        val bare = stored(LogKind.ME7LOGGER_CSV, listOf("TimeStamp", "nmot", "wdkba", "pssol_w", "pvdks_w", "pus_w", "rl_w", "tans"))
        assertEquals(listOf("ldtvm", "rlsol_w"), LogChannelCheck.missingChannels(car(EcuPlatform.ME7), LogConsumer.OPTIMIZER, bare, config = LogHeaderConfig.DEFAULT))
    }
}
