package domain.model.drivetrain

import data.adapter.ParserLogSessionRepository
import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.logs.LogChannelCheck
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarSetup
import ecu.api.EcuLogAdapter.LogConsumer
import data.parser.me7log.GearLogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7settings.Me7Settings
import domain.model.me7settings.Me7SettingsFixture
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WheelsGearsTest {

    @TempDir
    lateinit var tempDir: File

    private val page = EcuModules.forPlatform(EcuPlatform.ME7).workflow.settingsPages
        .first { it.step == CalibrationStepId.WHEELS_GEARS }

    private fun syntheticCwggvfzgDef(address: Int = 0x1F000): TableDefinition = TableDefinition(
        tableName = "CWGGVFZG",
        tableDescription = "Road speed source codeword",
        xAxis = null,
        yAxis = null,
        zAxis = AxisDefinition(
            id = "z",
            type = 0,
            address = address,
            indexCount = 1,
            sizeBits = 8,
            rowCount = 1,
            columnCount = 1,
            unit = "-",
            equation = "X",
            varId = "X",
            axisValues = emptyList(),
        ),
    )

    private fun stateWithCwggvfzg(base: CalibrationState, byteValue: Int): CalibrationState {
        val def = syntheticCwggvfzgDef()
        val map = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(byteValue.toDouble())))
        return base.copy(
            tables = base.tables + (def to map),
            tableDefinitions = base.tableDefinitions + def,
        )
    }

    @Test
    fun `tyre scaling from 225-45 R17 to 245-40 R18 writes AB 0F at 0x12A56 and blank or invalid leaves AIMVM alone`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val bin = Me7SettingsFixture.copy(before)
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        // Blank / equal / invalid tyres leave AIMVM alone.
        for (edits in listOf(
            WheelsGearsEdits(),
            WheelsGearsEdits(fileTyre = "225/45 R17", fittedTyre = "225/45 R17"),
            WheelsGearsEdits(fileTyre = "225/45 R17", fittedTyre = "nonsense"),
            WheelsGearsEdits(fileTyre = "nonsense", fittedTyre = "245/40 R18"),
        )) {
            val noOp = WheelsGears.plan(snap, edits, savedFileTyre = null, logInputs = emptyList(), gateway = gw)
            assertTrue(snap.prepare(noOp.values, bin, gw).getOrThrow().isEmpty(), "Expected no-op for $edits")
        }

        // 225/45 R17 -> d = 17*25.4 + 2*225*0.45 = 634.3 mm
        // 245/40 R18 -> d = 18*25.4 + 2*245*0.40 = 653.2 mm
        // 4131 * 634.3 / 653.2 = 4011.4649... -> round = 4011 = 0x0FAB -> LE bytes AB 0F at 0x12A56
        val plan = WheelsGears.plan(
            snap,
            WheelsGearsEdits(fileTyre = "225/45 R17", fittedTyre = "245/40 R18"),
            savedFileTyre = null,
            logInputs = emptyList(),
            gateway = gw,
        )
        assertEquals(PI * 634.3, plan.fileCircumferenceMm!!, 1e-3)
        assertEquals(PI * 653.2, plan.fittedCircumferenceMm!!, 1e-3)
        assertEquals(4.131 * 634.3 / 653.2, plan.proposedAimvm!!, 1e-6)

        val batch = snap.prepare(plan.values, bin, gw).getOrThrow()
        assertEquals(listOf("AIMVM"), batch.map { it.first.tableName })
        gw.writeBatchToFile(bin, batch)

        val after = bin.readBytes()
        assertEquals(
            Me7SettingsFixture.expect(before, 0x12A56 to "AB 0F"),
            Me7SettingsFixture.changes(before, after),
        )
        val readback = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)
        assertEquals(4.011, readback.value("AIMVM")!!, 1e-6)
    }

    @Test
    fun `CWGGVFZG selector distinguishes pulses, CAN cluster, CAN ABS, conditional CAN, and unknown`() {
        val bin = Me7SettingsFixture.copy()
        val base = Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin)

        // Bundled XDF lacks CWGGVFZG -> UNKNOWN
        assertEquals(RoadSpeedSource.UNKNOWN, WheelsGears.roadSpeedSource(Me7Settings.read(base, page)))

        val expected = mapOf(
            0x00 to RoadSpeedSource.PULSES,
            0x08 to RoadSpeedSource.PULSES,
            0x01 to RoadSpeedSource.CAN_CLUSTER,
            0x03 to RoadSpeedSource.CAN_CLUSTER,
            0x05 to RoadSpeedSource.CAN_CLUSTER,
            0x07 to RoadSpeedSource.CAN_CLUSTER,
            0x02 to RoadSpeedSource.CAN_ABS,
            0x06 to RoadSpeedSource.CAN_CLUSTER_OR_ABS,
            0x04 to RoadSpeedSource.CAN_CONDITIONAL,
        )
        for ((byteVal, source) in expected) {
            val snap = Me7Settings.read(stateWithCwggvfzg(base, byteVal), page)
            assertEquals(source, WheelsGears.roadSpeedSource(snap), "CWGGVFZG=0x${byteVal.toString(16)}")
        }
    }

    @Test
    fun `real ME7 log produces exact 5344 endpoints and six gear medians`() {
        val log = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
        assertTrue(log.exists(), "Public ME7 log missing: ${log.path}")

        val rows = GearLogParser.parse(log)
        assertTrue(rows.isNotEmpty())

        val bin = Me7SettingsFixture.copy()
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)
        val plan = WheelsGears.plan(
            snap,
            WheelsGearsEdits(),
            savedFileTyre = null,
            logInputs = listOf(GearLogInput(rows, revisionAimvm = null)),
            gateway = gw,
        )

        assertEquals(5344, plan.detection.endpointCount)
        val expectedMedians = listOf(132.035, 69.162, 44.258, 34.204, 28.283, 23.976)
        for (g in 0 until 6) {
            val actual = assertNotNull(plan.detection.logged[g], "Gear ${g + 1} median missing")
            assertEquals(expectedMedians[g], actual, 0.001, "Gear ${g + 1} median mismatch")
        }
        assertTrue(plan.detection.disputedGears.isEmpty())
    }

    @Test
    fun `GearLogParser handles preambles, decimal commas, priority, partial rows, gaps, and ignores gangi`() {
        val csv = File(tempDir, "euro.csv").apply {
            writeText(
                """
                # preamble mentioning nmot
                Logfile created by ME7-Logger
                TimeStamp;nmot;nmot_w;vfzg;vfil_w;vfzg_w;gangi
                s;rpm;rpm;km/h;km/h;km/h;gear
                0,0;3000,0;9999,0;10,0;20,0;60,0;6
                0,1;3000,0;9999,0;10,0;20,0;60,0;6
                0,2;3000,0;9999,0;10,0;20,0
                0,3;3000,0;9999,0;10,0;20,0;0,0;6
                0,4;3000,0;9999,0;10,0;20,0;60,0;1
                """.trimIndent(),
                Charsets.ISO_8859_1,
            )
        }
        val rows = GearLogParser.parse(csv)
        // Row 1 is units (skipped), row 2 & 3 valid, row 4 short (skipped), row 5 speed=0 (skipped), row 6 valid
        assertEquals(3, rows.size)
        assertEquals(GearRow(3000.0, 60.0, 2), rows[0])
        assertEquals(GearRow(3000.0, 60.0, 3), rows[1])
        assertEquals(GearRow(3000.0, 60.0, 6), rows[2]) // gap from 3 to 6!

        // Configured RPM header overrides nmot, and speed falls back to vfil_w then vfzg.
        val custom = File(tempDir, "custom.csv").apply {
            writeText(
                """
                Time,custom_rpm,nmot,vfil_w,vfzg
                0.0,4000,1500,80,40
                """.trimIndent(),
            )
        }
        val customRows = GearLogParser.parse(
            custom,
            mapOf(Me7LogFileContract.Header.RPM_COLUMN_HEADER to "custom_rpm"),
        )
        assertEquals(listOf(GearRow(4000.0, 80.0, 1)), customRows)

        val vfzgOnly = File(tempDir, "vfzg.csv").apply {
            writeText("Time,nmot_w,vfzg\n0.0,2400,60\n")
        }
        assertEquals(listOf(GearRow(2400.0, 60.0, 1)), GearLogParser.parse(vfzgOnly))
    }

    @Test
    fun `ParserLogSessionRepository loadGearRows returns empty, wraps I-O errors, and propagates cancellation`() {
        val dispatchers = object : DispatcherProvider {
            override val io: CoroutineDispatcher = Dispatchers.Unconfined
            override val default: CoroutineDispatcher = Dispatchers.Unconfined
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
        }
        val repo = ParserLogSessionRepository(dispatchers = dispatchers, headersProvider = { LogHeaderConfig.DEFAULT })
        val noSpeed = File(tempDir, "nospeed.csv").apply { writeText("TimeStamp,nmot\n0.0,3000\n") }
        val missing = File(tempDir, "does-not-exist.csv")

        runBlocking {
            assertEquals(emptyList(), repo.loadGearRows(noSpeed).getOrThrow())
            assertTrue(repo.loadGearRows(missing).isFailure)
        }

        assertFailsWith<CancellationException> {
            runBlocking {
                cancel()
                repo.loadGearRows(noSpeed)
            }
        }
    }

    private fun steadyBlock(quotient: Double, endpoints: Int, startRow: Int = 1): List<GearRow> {
        val totalRows = endpoints + 5
        val speed = 60.0
        val rpm = quotient * speed
        return (0 until totalRows).map { i -> GearRow(rpm = rpm, speedKmh = speed, rowNumber = startRow + i) }
    }

    @Test
    fun `geometric middle +-3 percent, outer edges only when crossed, stray peaks, four gears, ambiguity, and gaps`() {
        val bin = Me7SettingsFixture.copy()
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        // 1. Six synthetic gears outside bands (1st=260 > 250, 2nd=100, 3rd=64, 4th=41, 5th=34, 6th=18 < 19)
        // plus a stray weak peak (10 endpoints < 12) and a duplicate shoulder within 1.10 and a 7th weak peak (14 rows vs 25).
        var cursor = 1
        val rows = mutableListOf<GearRow>()
        fun addBlock(q: Double, eps: Int) {
            rows += steadyBlock(q, eps, cursor)
            cursor += eps + 20 // leave a gap between blocks!
        }
        addBlock(260.0, 25)
        addBlock(100.0, 25)
        addBlock(108.0, 15) // duplicate shoulder outside 1.06 window but within factor 1.10 suppression radius of 100
        addBlock(64.0, 25)
        addBlock(41.0, 25)
        addBlock(34.0, 25)
        addBlock(18.0, 25)
        addBlock(52.0, 14) // 7th weaker stray peak -> dropped when top 6 kept
        addBlock(80.0, 9)  // below min 12 -> ignored

        val plan = WheelsGears.plan(snap, WheelsGearsEdits(), null, listOf(GearLogInput(rows, null)), gw)
        listOf(260.0, 100.0, 64.0, 41.0, 34.0, 18.0).forEachIndexed { idx, expected ->
            assertEquals(expected, assertNotNull(plan.detection.logged[idx], "gear ${idx + 1}"), 1e-6)
        }
        assertTrue(plan.outsideCount >= 3)

        // Geometric middle between 100 and 64 is 80 -> lower 77.6, upper 82.4
        assertEquals(77.6, plan.gears[1].calculatedLower!!, 1e-6)
        assertEquals(82.4, plan.gears[2].calculatedUpper!!, 1e-6)
        // Outer edges crossed -> extended enough to include after encoding!
        assertTrue(gw.storedValue(snap.definition("NVQUOT1O")!!.zAxis, plan.gears[0].calculatedUpper!!) >= 260.0)
        assertTrue(gw.storedValue(snap.definition("NVQUOT6U")!!.zAxis, plan.gears[5].calculatedLower!!) <= 18.0)

        // 2. Four gears (2nd..5th): 1st and 6th stay blank, never recalculate across gaps.
        cursor = 1
        val fourRows = mutableListOf<GearRow>()
        fun add4(q: Double) {
            fourRows += steadyBlock(q, 25, cursor)
            cursor += 50
        }
        add4(70.0)  // 2nd
        add4(52.0)  // 3rd (outside stock [38, 50]!)
        add4(35.0)  // 4th
        add4(29.0)  // 5th
        val plan4 = WheelsGears.plan(snap, WheelsGearsEdits(), null, listOf(GearLogInput(fourRows, null)), gw)
        assertNull(plan4.detection.logged[0])
        assertEquals(70.0, assertNotNull(plan4.detection.logged[1]), 1e-6)
        assertEquals(52.0, assertNotNull(plan4.detection.logged[2]), 1e-6)
        assertEquals(35.0, assertNotNull(plan4.detection.logged[3]), 1e-6)
        assertEquals(29.0, assertNotNull(plan4.detection.logged[4]), 1e-6)
        assertNull(plan4.detection.logged[5])
        // Gap at 1st/6th: NVQUOT1O, NVQUOT1U, NVQUOT2O, NVQUOT5U, NVQUOT6O, NVQUOT6U untouched!
        assertEquals(plan4.gears[0].fileLower, plan4.gears[0].calculatedLower)
        assertEquals(plan4.gears[1].fileUpper, plan4.gears[1].calculatedUpper)
        assertEquals(plan4.gears[4].fileLower, plan4.gears[4].calculatedLower)
        assertEquals(plan4.gears[5].fileUpper, plan4.gears[5].calculatedUpper)

        // 3. Ambiguous peak equidistant between 4th (center ~35.65) and 5th (center ~29.29) -> geometric mid ~32.31
        val mid45 = kotlin.math.sqrt(
            kotlin.math.sqrt(plan.gears[3].fileUpper!! * plan.gears[3].fileLower!!) *
                kotlin.math.sqrt(plan.gears[4].fileUpper!! * plan.gears[4].fileLower!!)
        )
        val ambigPlan = WheelsGears.plan(
            snap,
            WheelsGearsEdits(),
            null,
            listOf(GearLogInput(steadyBlock(mid45, 25, 1), null)),
            gw,
        )
        assertTrue(3 in ambigPlan.detection.disputedGears && 4 in ambigPlan.detection.disputedGears)
        assertNull(ambigPlan.detection.logged[3])
        assertNull(ambigPlan.detection.logged[4])

        // 4. Gaps break 6-consecutive-row windows (5 rows + gap + 5 rows = 0 endpoints)
        val gapped = (1..5).map { GearRow(4000.0, 50.0, it) } + (7..11).map { GearRow(4000.0, 50.0, it) }
        val gappedPlan = WheelsGears.plan(snap, WheelsGearsEdits(), null, listOf(GearLogInput(gapped, null)), gw)
        assertEquals(0, gappedPlan.detection.endpointCount)
    }

    @Test
    fun `pulses scale logged quotients by finalStoredAimvm over revisionAimvm while CAN and unknown stay unscaled`() {
        val bin = Me7SettingsFixture.copy()
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val base = Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin)

        // Two logs: one recorded at AIMVM=4.500 (quotient=50 -> scaled to final 4.011 -> 50 * 4.011 / 4.500 = 44.5667),
        // one with missing revision AIMVM (fallback to pre-edit 4.131 -> 35 * 4.011 / 4.131 = 33.9833).
        val inputs = listOf(
            GearLogInput(steadyBlock(50.0, 25, 1), revisionAimvm = 4.500),
            GearLogInput(steadyBlock(35.0, 25, 1), revisionAimvm = null),
        )
        val edits = WheelsGearsEdits(fileTyre = "225/45 R17", fittedTyre = "245/40 R18")

        val pulsesSnap = Me7Settings.read(stateWithCwggvfzg(base, 0x00), page)
        val pulsesPlan = WheelsGears.plan(pulsesSnap, edits, null, inputs, gw)
        assertEquals(4.011, pulsesPlan.finalStoredAimvm!!, 1e-6)
        assertEquals(50.0 * 4.011 / 4.500, pulsesPlan.detection.logged[2]!!, 1e-3)
        assertEquals(35.0 * 4.011 / 4.131, pulsesPlan.detection.logged[3]!!, 1e-3)

        // CAN cluster (0x01) and unknown (CWGGVFZG absent) stay unscaled!
        for (snap in listOf(Me7Settings.read(stateWithCwggvfzg(base, 0x01), page), Me7Settings.read(base, page))) {
            val unscaled = WheelsGears.plan(snap, edits, null, inputs, gw)
            assertEquals(50.0, unscaled.detection.logged[2]!!, 1e-3)
            assertEquals(35.0, unscaled.detection.logged[3]!!, 1e-3)
        }
    }

    @Test
    fun `joint AIMVM and NVQUOT write stores exact bytes and settles on reread, while 20190711 keeps Wheels usable`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val bin = Me7SettingsFixture.copy(before)
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        // Single typed threshold + tyre change
        val plan = WheelsGears.plan(
            snap,
            WheelsGearsEdits(
                fileTyre = "225/45 R17",
                fittedTyre = "245/40 R18",
                thresholds = mapOf("NVQUOT6U" to 18.0),
            ),
            savedFileTyre = null,
            logInputs = emptyList(),
            gateway = gw,
        )
        val batch = snap.prepare(plan.values, bin, gw).getOrThrow()
        assertEquals(listOf("AIMVM", "NVQUOT6U"), batch.map { it.first.tableName })
        gw.writeBatchToFile(bin, batch)

        val after = bin.readBytes()
        // NVQUOT6U at 0x13BD8: round(18.0 / 0.007813) = round(2303.8525) = 2304 = 0x0900 -> LE 00 09
        assertEquals(
            Me7SettingsFixture.expect(before, 0x12A56 to "AB 0F", 0x13BD8 to "00 09"),
            Me7SettingsFixture.changes(before, after),
        )
        val reread = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)
        val settled = WheelsGears.plan(reread, WheelsGearsEdits(), savedFileTyre = "245/40 R18", logInputs = emptyList(), gateway = gw)
        assertTrue(reread.prepare(settled.values, bin, gw).getOrThrow().isEmpty())

        // 20190711 XDF lacks all 12 NVQUOT thresholds but AIMVM still writes cleanly.
        val bin2019 = Me7SettingsFixture.copy(before)
        val gw2019 = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf)
        val snap2019 = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf, bin2019), page)
        val plan2019 = WheelsGears.plan(
            snap2019,
            WheelsGearsEdits(fileTyre = "225/45 R17", fittedTyre = "245/40 R18"),
            savedFileTyre = null,
            logInputs = emptyList(),
            gateway = gw2019,
        )
        assertFalse(plan2019.hasAnyGearThresholds)
        assertEquals(12, plan2019.missingGearThresholds.size)
        val batch2019 = snap2019.prepare(plan2019.values, bin2019, gw2019).getOrThrow()
        assertEquals(listOf("AIMVM"), batch2019.map { it.first.tableName })
    }

    @Test
    fun `inverted gear threshold band is refused by name with no partial write`() {
        val bin = Me7SettingsFixture.copy()
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        val inverted = WheelsGears.plan(
            snap,
            WheelsGearsEdits(
                fileTyre = "225/45 R17",
                fittedTyre = "245/40 R18",
                thresholds = mapOf("NVQUOT3U" to 55.0),
            ),
            savedFileTyre = null,
            logInputs = emptyList(),
            gateway = gw,
        )
        assertNotNull(inverted.refusal)
        assertTrue(inverted.refusal!!.contains("NVQUOT3U"), "Expected NVQUOT3U in refusal: ${inverted.refusal}")
        assertTrue(inverted.refusal!!.contains("NVQUOT3O"), "Expected NVQUOT3O in refusal: ${inverted.refusal}")
        assertTrue(inverted.values.isEmpty(), "Refused plan must not emit partial writes")
    }

    @Test
    fun `only ME7 supports GEARS logs and LogChannelCheck flags missing rpm or road speed on ME7`() {
        assertTrue(EcuModules.forPlatform(EcuPlatform.ME7).logs.supportsConsumer(LogConsumer.GEARS))
        assertFalse(EcuModules.forPlatform(EcuPlatform.MED17).logs.supportsConsumer(LogConsumer.GEARS))
        assertFalse(EcuModules.forPlatform(EcuPlatform.MED9).logs.supportsConsumer(LogConsumer.GEARS))
        assertFalse(EcuModules.forPlatform(EcuPlatform.MOTRONIC).logs.supportsConsumer(LogConsumer.GEARS))

        val me7Car = Car(
            id = "c1",
            customerId = "u1",
            name = "S4",
            family = EcuPlatform.ME7,
            setup = CarSetup(settings = ConfigurationProfile(name = "p", ecuPlatform = "ME7")),
            createdAt = "2026-01-01T00:00:00Z",
        )
        fun stored(kind: LogKind, vararg signals: String) = StoredLog(
            "c1", 0, File("log.csv"), LogOrigin.IMPORTED, "log.csv", null, "sha",
            LogFacts(kind = kind, signals = signals.toList(), rows = 50),
        )

        assertEquals(emptyList(), LogChannelCheck.missingChannels(me7Car, LogConsumer.GEARS, stored(LogKind.ME7LOGGER_CSV, "nmot", "vfil_w"), LogChannelCheck.headerConfigFor(me7Car.setup.settings)))
        assertEquals(emptyList(), LogChannelCheck.missingChannels(me7Car, LogConsumer.GEARS, stored(LogKind.ME7LOGGER_CSV, "nmot_w", "vfzg"), LogChannelCheck.headerConfigFor(me7Car.setup.settings)))
        assertEquals(listOf("vfzg_w"), LogChannelCheck.missingChannels(me7Car, LogConsumer.GEARS, stored(LogKind.ME7LOGGER_CSV, "nmot"), LogChannelCheck.headerConfigFor(me7Car.setup.settings)))
        assertEquals(listOf("nmot"), LogChannelCheck.missingChannels(me7Car, LogConsumer.GEARS, stored(LogKind.ME7LOGGER_CSV, "vfzg_w"), LogChannelCheck.headerConfigFor(me7Car.setup.settings)))

        val med17Car = me7Car.copy(family = EcuPlatform.MED17, setup = CarSetup(settings = ConfigurationProfile(name = "p", ecuPlatform = "MED17")))
        assertEquals(emptyList(), LogChannelCheck.missingChannels(med17Car, LogConsumer.GEARS, stored(LogKind.DS1_CSV, "Time(s)"), LogChannelCheck.headerConfigFor(med17Car.setup.settings)))
    }
}
