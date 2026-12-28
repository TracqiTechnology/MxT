package data.logger.uds

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logger.ConnectionType
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logger.UdsLoggingMethod
import data.logger.protocol.ProtocolConstants
import data.model.EcuPlatform
import data.parser.a2l.EcuEntry
import data.project.Car
import data.project.CarContext
import data.writer.EcuWriter
import di.FakeLoggerGateway
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runComposeUiTest
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.screens.logger.ConnectionTab
import ui.screens.logger.LoggerViewModel
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Files

class UdsNativeLoggerTest {

    @Test
    fun `connect with valid ecu file`() = runBlocking {
        val fakeCan = FakeCanTransport()
        val logger = UdsNativeLogger(fakeCan)

        val config = LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = "example/med9/MED9_0261S02469.ecu",
            cfgFile = "example/med9/MED9_0261S02469_basic.cfg",
            comPort = "SLCAN0"
        )

        logger.connect(config)
        assertEquals(LoggerStatus.CONNECTED, logger.status.value)
        assertTrue(logger.variables.value.isNotEmpty())
    }

    @Test
    fun `connect with missing ecu file errors`() = runBlocking {
        val fakeCan = FakeCanTransport()
        val logger = UdsNativeLogger(fakeCan)

        val config = LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = "/nonexistent/test.ecu",
            comPort = "SLCAN0"
        )

        logger.connect(config)
        assertEquals(LoggerStatus.ERROR, logger.status.value)
        assertTrue(logger.statusMessage.value.contains("not found"))
    }

    @Test
    fun `disconnect resets state`() = runBlocking {
        val fakeCan = FakeCanTransport()
        val logger = UdsNativeLogger(fakeCan)

        val config = LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = "example/med9/MED9_0261S02469.ecu",
            cfgFile = "example/med9/MED9_0261S02469_basic.cfg",
            comPort = "SLCAN0"
        )

        logger.connect(config)
        assertEquals(LoggerStatus.CONNECTED, logger.status.value)

        logger.disconnect()
        assertEquals(LoggerStatus.DISCONNECTED, logger.status.value)
        assertTrue(logger.variables.value.isEmpty())
    }

    @Test
    fun `UDS CAN bitrate ignores K-line baudRate when overrideBaudRate is false`() = runBlocking {
        val fakeCan = FakeCanTransport()
        val logger = UdsNativeLogger(fakeCan, littleEndian = true)

        val config = LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            canAdapterType = CanAdapterType.PCAN,
            pcanChannel = PcanChannel.USB1.id,
            canBitrate = 500_000,
            baudRate = 125_000,
            overrideBaudRate = false,
            udsLoggingMethod = UdsLoggingMethod.STANDARD_DID
        )

        logger.probeEcu(config)
        assertEquals(
            500_000,
            fakeCan.openConfig?.bitrate,
            "PCAN CAN bitrate must stay 500000 and never be hijacked by an inactive K-line baudRate (125000)"
        )
    }
}

/**
 * End-to-end integration test for the full UDS logging pipeline.
 * Simulates a MED17 ECU using FakeCanTransport with pre-queued responses
 * to verify: session start → DID definition → data polling → physical
 * value conversion → sample emission → session stop.
 */
class UdsLoggingE2ETest {

    /**
     * Helper: queue a single-frame ISO-TP response on the fake transport.
     * SF format: [PCI=length, data...] padded to 8 bytes.
     */
    private fun queueSingleFrame(fake: FakeCanTransport, rxId: Int, data: ByteArray) {
        val frame = ByteArray(8)
        frame[0] = data.size.toByte() // PCI: single frame, length = data.size
        data.copyInto(frame, 1)
        fake.queueResponse(CanFrame(rxId, frame))
    }

    /**
     * Helper: queue a multi-frame ISO-TP response (FF + CFs).
     * The ISO-TP layer will send Flow Control after receiving FF.
     * FC goes to sentFrames, so it doesn't consume queued responses.
     */
    private fun queueMultiFrame(fake: FakeCanTransport, rxId: Int, data: ByteArray) {
        val totalLen = data.size
        // First Frame: [0x1L_hi, L_lo, first 6 bytes of data]
        val ff = ByteArray(8)
        ff[0] = (0x10 or ((totalLen shr 8) and 0x0F)).toByte()
        ff[1] = (totalLen and 0xFF).toByte()
        val ffDataLen = minOf(6, data.size)
        data.copyInto(ff, 2, 0, ffDataLen)
        fake.queueResponse(CanFrame(rxId, ff))

        // Consecutive Frames
        var offset = ffDataLen
        var seq = 1
        while (offset < data.size) {
            val cf = ByteArray(8)
            cf[0] = (0x20 or (seq and 0x0F)).toByte()
            val cfDataLen = minOf(7, data.size - offset)
            data.copyInto(cf, 1, offset, offset + cfDataLen)
            fake.queueResponse(CanFrame(rxId, cf))
            offset += cfDataLen
            seq++
        }
    }

    /**
     * Create a minimal .ecu file with known variables for deterministic testing.
     *
     * Variables:
     *   rpm_w:  addr=0x1000, size=2, factor=0.25, offset=0  → phys = 0.25 * raw
     *   load_w: addr=0x1002, size=2, factor=0.1,  offset=0  → phys = 0.1 * raw
     *   temp:   addr=0x1004, size=1, factor=1.0,  offset=40 → phys = 1.0 * raw - 40
     */
    private fun createTestEcuFile(): File {
        val content = """
;
; Minimal test ECU file for E2E integration testing
;

[Version]
Version           = 1.10

[Communication]
Connect           = SLOW-0x01
Communicate       = HM0
LogSpeed          = 500000

[Identification]
HWNumber          = {TEST_HW}
SWNumber          = {TEST_SW}
PartNumber        = {TEST_PART}
SWVersion         = {0001}
EngineId          = {2.5L R5 TFSI}

[Measurements]
rpm_w,            {RPM},       0x001000, 2, 0xFFFF, {RPM},  0, 0, 0.25, 0,  {Engine speed}
load_w,           {Load},      0x001002, 2, 0xFFFF, {%},    0, 0, 0.1,  0,  {Engine load}
temp,             {CoolTemp},  0x001004, 1, 0xFF,   {C},    0, 0, 1.0,  40, {Coolant temperature}
""".trimIndent()
        return File.createTempFile("e2e_test", ".ecu").apply {
            writeText(content)
            deleteOnExit()
        }
    }

    /**
     * Create a .cfg file that selects all 3 test variables.
     */
    private fun createTestCfgFile(ecuFileName: String): File {
        val content = """
[Configuration]
ECUCharacteristics = $ecuFileName
SamplesPerSecond   = 50

[LogVariables]
rpm_w    ;{RPM}        ;{Engine speed}
load_w   ;{Load}       ;{Engine load}
temp     ;{CoolTemp}   ;{Coolant temperature}
""".trimIndent()
        return File.createTempFile("e2e_test", ".cfg").apply {
            writeText(content)
            deleteOnExit()
        }
    }

    /**
     * Helper: queue a Flow Control frame (ECU telling tester to Continue To Send).
     * Used when the tester sends multi-frame data (e.g., DID define with >7 bytes).
     */
    private fun queueFlowControl(fake: FakeCanTransport, rxId: Int) {
        val fc = ByteArray(8)
        fc[0] = 0x30 // PCI: Flow Control, CTS (continue to send)
        fc[1] = 0x00 // Block size: 0 = no limit
        fc[2] = 0x00 // STmin: 0 = no delay
        fake.queueResponse(CanFrame(rxId, fc))
    }

    @Test
    fun `define by memory address encodes the UDS request in cfg order`(@TempDir tempDir: File) = runBlocking {
        val ecuFile = File(tempDir, "synthetic.ecu")
        val cfgFile = File(tempDir, "synthetic.cfg")
        EcuWriter.writeEcuFile(
            entries = listOf(
                EcuEntry("short", "Short", 0xD0005678L, 1, 0, "", 0, 0, 1.0, 0.0, ""),
                EcuEntry("word", "Word", 0xD0001234L, 2, 0, "", 0, 0, 1.0, 0.0, "")
            ),
            outputFile = ecuFile
        )
        EcuWriter.writeCfgFile(cfgFile, ecuFile.name, listOf(
            Triple("word", "Word", ""),
            Triple("short", "Short", "")
        ))

        val fakeCan = FakeCanTransport()
        val logger = UdsNativeLogger(fakeCan)
        logger.connect(LoggerConfig(ecuFile = ecuFile.absolutePath, cfgFile = cfgFile.absolutePath))
        assertEquals(LoggerStatus.CONNECTED, logger.status.value)

        queueSingleFrame(fakeCan, 0x7E8, byteArrayOf(0x50, 0x03, 0x00, 0x19, 0x01, 0xF4.toByte()))
        queueFlowControl(fakeCan, 0x7E8)
        queueSingleFrame(fakeCan, 0x7E8, byteArrayOf(0x6C, 0x02, 0xF2.toByte(), 0x00))

        try {
            logger.startLogging()
            assertNotNull(logger.session.value, "The fake ECU should accept the dynamic DID")
        } finally {
            logger.disconnect()
        }

        val request = reconstructIsoTpMessages(fakeCan.sentFrames).single {
            it.size >= 2 && it[0] == 0x2C.toByte() && it[1] == 0x02.toByte()
        }
        assertArrayEquals(
            byteArrayOf(
                0x2C, 0x02, 0xF2.toByte(), 0x00, 0x14,
                0xD0.toByte(), 0x00, 0x12, 0x34, 0x02,
                0xD0.toByte(), 0x00, 0x56, 0x78, 0x01
            ),
            request
        )
    }

    @Test
    fun `full UDS session - connect, define DIDs, poll data, stop`() = runBlocking {
        val fakeCan = FakeCanTransport()
        val logger = UdsNativeLogger(fakeCan)

        // Create test fixtures
        val ecuFile = createTestEcuFile()
        val cfgFile = createTestCfgFile(ecuFile.name)

        // ── Phase 1: Connect (ECU file parsing only, no CAN) ────────────
        logger.connect(LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = ecuFile.absolutePath,
            cfgFile = cfgFile.absolutePath,
            comPort = "TEST0",
            baudRate = 500_000
        ))

        assertEquals(LoggerStatus.CONNECTED, logger.status.value)
        assertEquals(3, logger.variables.value.size)
        assertEquals("rpm_w", logger.variables.value[0].name)
        assertEquals("RPM", logger.variables.value[0].alias)
        assertEquals("load_w", logger.variables.value[1].name)
        assertEquals("temp", logger.variables.value[2].name)

        // ── Phase 2: Queue CAN responses for startLogging ───────────────
        //
        // ISO-TP frame ordering:
        // 1. Session start request [0x10, 0x03] = 2 bytes → single frame TX, needs SF response
        // 2. DID define request [0x2C, 0x02, 0xF2, 0x00, 0x14, ...vars...] = 20 bytes → multi-frame TX
        //    ISO-TP sends First Frame, then waits for Flow Control from ECU,
        //    then sends Consecutive Frames, then waits for UDS response
        // 3. Poll requests [0x22, 0xF2, 0x00] = 3 bytes → single frame TX, needs MF response

        // 2a. DiagnosticSessionControl response: [0x50, 0x03, P2=0x0019, P2*=0x01F4]
        queueSingleFrame(fakeCan, 0x7E8, byteArrayOf(
            0x50, 0x03, 0x00, 0x19, 0x01, 0xF4.toByte()
        ))

        // 2b. Flow Control for DID define multi-frame TX (ECU → tester)
        queueFlowControl(fakeCan, 0x7E8)

        // 2c. DynamicallyDefineDataIdentifier positive response for DID 0xF200
        queueSingleFrame(fakeCan, 0x7E8, byteArrayOf(
            0x6C, 0x02, 0xF2.toByte(), 0x00
        ))

        // 2d. ReadDataByIdentifier poll responses (multi-frame RX)
        //     3 vars: rpm(2 bytes) + load(2 bytes) + temp(1 byte) = 5 data bytes
        //     Full response: [0x62, 0xF2, 0x00, rpm_hi, rpm_lo, load_hi, load_lo, temp] = 8 bytes
        //     8 bytes > 7 (single frame max) → multi-frame ISO-TP
        //     For multi-frame RX, ISO-TP sends FC automatically (goes to sentFrames, not rxQueue)

        // Sample 1: RPM=3000 (0x0BB8), Load=800 (0x0320), Temp=112 (0x70)
        //   Expected phys: RPM=0.25*3000=750, Load=0.1*800=80, Temp=1.0*112-40=72
        queueMultiFrame(fakeCan, 0x7E8, byteArrayOf(
            0x62, 0xF2.toByte(), 0x00,           // ReadDataByID positive response, DID 0xF200
            0x0B, 0xB8.toByte(),                  // rpm_w = 3000
            0x03, 0x20,                            // load_w = 800
            0x70                                   // temp = 112
        ))

        // Sample 2: RPM=6000 (0x1770), Load=950 (0x03B6), Temp=105 (0x69)
        //   Expected phys: RPM=0.25*6000=1500, Load=0.1*950=95, Temp=1.0*105-40=65
        queueMultiFrame(fakeCan, 0x7E8, byteArrayOf(
            0x62, 0xF2.toByte(), 0x00,
            0x17, 0x70,                            // rpm_w = 6000
            0x03, 0xB6.toByte(),                   // load_w = 950
            0x69                                   // temp = 105
        ))

        // Sample 3: RPM=1000 (0x03E8), Load=200 (0x00C8), Temp=130 (0x82)
        //   Expected phys: RPM=0.25*1000=250, Load=0.1*200=20, Temp=1.0*130-40=90
        queueMultiFrame(fakeCan, 0x7E8, byteArrayOf(
            0x62, 0xF2.toByte(), 0x00,
            0x03, 0xE8.toByte(),                   // rpm_w = 1000
            0x00, 0xC8.toByte(),                   // load_w = 200
            0x82.toByte()                          // temp = 130
        ))

        // ── Phase 3: Start logging ──────────────────────────────────────
        logger.startLogging()

        // Allow polling loop time to process all 3 queued responses.
        // After the 3rd sample, the poll loop will try a 4th read, get null from
        // the empty queue, and transition to ERROR. This is expected behavior
        // with FakeCanTransport — a real ECU always responds.
        delay(500)

        // ── Phase 4: Verify samples ─────────────────────────────────────
        val session = logger.session.value
        assertNotNull(session, "Session should be active")

        // Poll loop consumed 3 responses then errored on the 4th — expect 3 samples
        assertTrue(session!!.samples.size >= 1,
            "Should have collected at least 1 sample, got ${session.samples.size}")

        // Verify first sample physical values
        val s1 = session.samples[0]
        assertEquals(750.0, s1.values[1], 0.5, "RPM: 0.25 * 3000 = 750")
        assertEquals(80.0, s1.values[2], 0.5, "Load: 0.1 * 800 = 80")
        assertEquals(72.0, s1.values[3], 0.5, "Temp: 1.0 * 112 - 40 = 72")

        // Verify second sample
        if (session.samples.size >= 2) {
            val s2 = session.samples[1]
            assertEquals(1500.0, s2.values[1], 0.5, "RPM: 0.25 * 6000 = 1500")
            assertEquals(95.0, s2.values[2], 0.5, "Load: 0.1 * 950 = 95")
            assertEquals(65.0, s2.values[3], 0.5, "Temp: 1.0 * 105 - 40 = 65")
        }

        // Verify third sample
        if (session.samples.size >= 3) {
            val s3 = session.samples[2]
            assertEquals(250.0, s3.values[1], 0.5, "RPM: 0.25 * 1000 = 250")
            assertEquals(20.0, s3.values[2], 0.5, "Load: 0.1 * 200 = 20")
            assertEquals(90.0, s3.values[3], 0.5, "Temp: 1.0 * 130 - 40 = 90")
        }

        // ── Phase 5: Stop logging ───────────────────────────────────────
        // Poll loop already errored (empty queue), so stopLogging() will:
        // - Cancel pollJob (already complete)
        // - Try clear DID + stop session (best effort, exception-safe)
        // - Set status to CONNECTED

        // Queue stop responses so cleanup succeeds cleanly
        queueSingleFrame(fakeCan, 0x7E8, byteArrayOf(
            0x6C, 0x03, 0xF2.toByte(), 0x00
        ))
        queueSingleFrame(fakeCan, 0x7E8, byteArrayOf(
            0x50, 0x01, 0x00, 0x19, 0x01, 0xF4.toByte()
        ))

        logger.stopLogging()
        assertEquals(LoggerStatus.CONNECTED, logger.status.value)
        assertTrue(session.sampleCount >= 1, "Session should report collected samples")

        // ── Phase 6: Verify CAN protocol correctness ────────────────────
        assertTrue(fakeCan.sentFrames.isNotEmpty(), "Should have sent CAN frames")

        // First CAN frame: ISO-TP SF containing DiagnosticSessionControl
        val firstFrame = fakeCan.sentFrames[0]
        assertEquals(0x7E0, firstFrame.id, "TX should use 0x7E0")
        assertEquals(0x02.toByte(), firstFrame.data[0], "PCI: SF, len=2")
        assertEquals(0x10.toByte(), firstFrame.data[1], "SID: DiagnosticSessionControl")
        assertEquals(0x03.toByte(), firstFrame.data[2], "Sub: extended session")

        // Second frame: DID definition multi-frame FF (20 bytes → FF + CFs)
        val secondFrame = fakeCan.sentFrames[1]
        assertEquals(0x7E0, secondFrame.id)
        val secondPci = (secondFrame.data[0].toInt() and 0xF0) shr 4
        assertEquals(1, secondPci, "DID define should be multi-frame (FF, PCI=1)")
        assertEquals(0x2C.toByte(), secondFrame.data[2],
            "FF data starts at byte 2: service 0x2C (DynamicallyDefineDataIdentifier)")

        // ── Phase 7: Disconnect and cleanup ─────────────────────────────
        logger.disconnect()
        assertEquals(LoggerStatus.DISCONNECTED, logger.status.value)
        assertTrue(logger.variables.value.isEmpty())
        assertFalse(fakeCan.isOpen, "CAN transport should be closed")
    }

    @Test
    fun `startLogging fails gracefully when session rejected`() = runBlocking {
        val fakeCan = FakeCanTransport()
        val logger = UdsNativeLogger(fakeCan)

        val ecuFile = createTestEcuFile()
        logger.connect(LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = ecuFile.absolutePath,
            comPort = "TEST0",
            baudRate = 500_000
        ))
        assertEquals(LoggerStatus.CONNECTED, logger.status.value)

        // Queue a negative response for session start:
        // [0x7F, 0x10, 0x22] = conditionsNotCorrect
        queueSingleFrame(fakeCan, 0x7E8, byteArrayOf(
            0x7F, 0x10, 0x22
        ))

        logger.startLogging()
        // Allow time for error handling
        delay(200)

        assertEquals(LoggerStatus.ERROR, logger.status.value,
            "Should be ERROR after negative response. Message: ${logger.statusMessage.value}")
        assertTrue(logger.statusMessage.value.contains("Start failed"),
            "Status should explain failure: ${logger.statusMessage.value}")
    }

    @Test
    fun `variables resolve from CFG file subset`() = runBlocking {
        val fakeCan = FakeCanTransport()
        val logger = UdsNativeLogger(fakeCan)

        val ecuFile = createTestEcuFile()
        // CFG that only selects 2 of 3 variables
        val partialCfg = File.createTempFile("partial", ".cfg").apply {
            writeText("""
[Configuration]
ECUCharacteristics = ${ecuFile.name}
SamplesPerSecond   = 10

[LogVariables]
rpm_w    ;{RPM}
temp     ;{CoolTemp}
""".trimIndent())
            deleteOnExit()
        }

        logger.connect(LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = ecuFile.absolutePath,
            cfgFile = partialCfg.absolutePath,
            comPort = "TEST0"
        ))

        assertEquals(LoggerStatus.CONNECTED, logger.status.value)
        assertEquals(2, logger.variables.value.size, "CFG selects 2 of 3 vars")
        assertEquals("rpm_w", logger.variables.value[0].name)
        assertEquals("temp", logger.variables.value[1].name)
    }
}

/**
 * End-to-end integration test for the SLCAN transport path.
 * Exercises the full stack: SlcanTransport → ISO-TP → UDS → poll loop
 * using FakeSerialPortWrapper to simulate a CANable/USBtin SLCAN adapter.
 *
 * Verifies:
 * - SLCAN open sequence (C → S6 → O)
 * - Frame hex encoding/decoding through serial layer
 * - Full UDS session through SLCAN (session start, DID define, poll, stop)
 * - Physical value conversion end-to-end
 * - Transmitted SLCAN command correctness
 */
class SlcanLoggingE2ETest {

    /**
     * Encode a CAN frame as an SLCAN ASCII string (with \r terminator).
     * Standard (11-bit ID): tIIILDD..\r
     * Extended (29-bit ID): TIIIIIIIILDD..\r
     */
    private fun encodeSlcan(frame: CanFrame): String = buildString {
        if (frame.id > 0x7FF) {
            append('T')
            append(String.format("%08X", frame.id))
        } else {
            append('t')
            append(String.format("%03X", frame.id))
        }
        append(frame.data.size)
        for (b in frame.data) {
            append(String.format("%02X", b.toInt() and 0xFF))
        }
        append('\r')
    }

    /**
     * Queue a single-frame ISO-TP CAN response as SLCAN bytes.
     */
    private fun queueSlcanSingleFrame(port: data.logger.protocol.FakeSerialPortWrapper, rxId: Int, data: ByteArray) {
        val frame = ByteArray(8)
        frame[0] = data.size.toByte()
        data.copyInto(frame, 1)
        val slcan = encodeSlcan(CanFrame(rxId, frame))
        port.queueResponseBytes(slcan.toByteArray(Charsets.US_ASCII))
    }

    /**
     * Queue a multi-frame ISO-TP CAN response as SLCAN bytes (FF + CFs).
     */
    private fun queueSlcanMultiFrame(port: data.logger.protocol.FakeSerialPortWrapper, rxId: Int, data: ByteArray) {
        val totalLen = data.size

        // First Frame
        val ff = ByteArray(8)
        ff[0] = (0x10 or ((totalLen shr 8) and 0x0F)).toByte()
        ff[1] = (totalLen and 0xFF).toByte()
        val ffDataLen = minOf(6, data.size)
        data.copyInto(ff, 2, 0, ffDataLen)
        port.queueResponseBytes(encodeSlcan(CanFrame(rxId, ff)).toByteArray(Charsets.US_ASCII))

        // Consecutive Frames
        var offset = ffDataLen
        var seq = 1
        while (offset < data.size) {
            val cf = ByteArray(8)
            cf[0] = (0x20 or (seq and 0x0F)).toByte()
            val cfDataLen = minOf(7, data.size - offset)
            data.copyInto(cf, 1, offset, offset + cfDataLen)
            port.queueResponseBytes(encodeSlcan(CanFrame(rxId, cf)).toByteArray(Charsets.US_ASCII))
            offset += cfDataLen
            seq++
        }
    }

    /**
     * Queue a Flow Control frame as SLCAN bytes.
     */
    private fun queueSlcanFlowControl(port: data.logger.protocol.FakeSerialPortWrapper, rxId: Int) {
        val fc = ByteArray(8)
        fc[0] = 0x30 // FC: CTS
        fc[1] = 0x00 // BS=0 (unlimited)
        fc[2] = 0x00 // STmin=0
        port.queueResponseBytes(encodeSlcan(CanFrame(rxId, fc)).toByteArray(Charsets.US_ASCII))
    }

    private fun createTestEcuFile(): File {
        val content = """
;
; Minimal test ECU file for SLCAN E2E testing
;

[Version]
Version           = 1.10

[Communication]
Connect           = SLOW-0x01
Communicate       = HM0
LogSpeed          = 500000

[Identification]
HWNumber          = {TEST_HW}
SWNumber          = {TEST_SW}
PartNumber        = {TEST_PART}
SWVersion         = {0001}
EngineId          = {2.5L R5 TFSI}

[Measurements]
rpm_w,            {RPM},       0x001000, 2, 0xFFFF, {RPM},  0, 0, 0.25, 0,  {Engine speed}
load_w,           {Load},      0x001002, 2, 0xFFFF, {%},    0, 0, 0.1,  0,  {Engine load}
temp,             {CoolTemp},  0x001004, 1, 0xFF,   {C},    0, 0, 1.0,  40, {Coolant temperature}
""".trimIndent()
        return File.createTempFile("slcan_e2e", ".ecu").apply {
            writeText(content)
            deleteOnExit()
        }
    }

    private fun createTestCfgFile(ecuFileName: String): File {
        val content = """
[Configuration]
ECUCharacteristics = $ecuFileName
SamplesPerSecond   = 50

[LogVariables]
rpm_w    ;{RPM}        ;{Engine speed}
load_w   ;{Load}       ;{Engine load}
temp     ;{CoolTemp}   ;{Coolant temperature}
""".trimIndent()
        return File.createTempFile("slcan_e2e", ".cfg").apply {
            writeText(content)
            deleteOnExit()
        }
    }

    @Test
    fun `full UDS session over SLCAN - open, session, define DIDs, poll, stop`() = runBlocking {
        // ── Setup: create fake serial port simulating SLCAN adapter ──────
        val fakePort = data.logger.protocol.FakeSerialPortWrapper("SLCAN_TEST0")
        val provider = data.logger.protocol.FakeSerialPortProvider(mapOf("SLCAN_TEST0" to fakePort))
        val slcanTransport = SlcanTransport(provider)
        val logger = UdsNativeLogger(slcanTransport)

        val ecuFile = createTestEcuFile()
        val cfgFile = createTestCfgFile(ecuFile.name)

        // ── Phase 1: Connect (ECU file parsing, no serial I/O) ──────────
        logger.connect(LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = ecuFile.absolutePath,
            cfgFile = cfgFile.absolutePath,
            comPort = "SLCAN_TEST0",
            baudRate = 500_000
        ))

        assertEquals(LoggerStatus.CONNECTED, logger.status.value)
        assertEquals(3, logger.variables.value.size)

        // ── Phase 2: Queue SLCAN-encoded CAN responses ──────────────────
        //
        // Frame ordering (same as FakeCanTransport E2E but through serial):
        // 1. Session start response (SF)
        // 2. Flow Control for DID define multi-frame TX
        // 3. DID define positive response (SF)
        // 4. Poll responses (MF each: 8 bytes UDS data)

        // Session start: [0x50, 0x03, 0x00, 0x19, 0x01, 0xF4]
        queueSlcanSingleFrame(fakePort, 0x7E8, byteArrayOf(
            0x50, 0x03, 0x00, 0x19, 0x01, 0xF4.toByte()
        ))

        // Flow Control for DID define (19-byte request → multi-frame TX)
        queueSlcanFlowControl(fakePort, 0x7E8)

        // DID define positive: [0x6C, 0x02, 0xF2, 0x00]
        queueSlcanSingleFrame(fakePort, 0x7E8, byteArrayOf(
            0x6C, 0x02, 0xF2.toByte(), 0x00
        ))

        // Poll response 1: RPM=3000, Load=800, Temp=112
        // Expected physical: RPM=750, Load=80, Temp=72
        queueSlcanMultiFrame(fakePort, 0x7E8, byteArrayOf(
            0x62, 0xF2.toByte(), 0x00,
            0x0B, 0xB8.toByte(),     // rpm_w = 3000
            0x03, 0x20,               // load_w = 800
            0x70                      // temp = 112
        ))

        // Poll response 2: RPM=6000, Load=950, Temp=105
        // Expected physical: RPM=1500, Load=95, Temp=65
        queueSlcanMultiFrame(fakePort, 0x7E8, byteArrayOf(
            0x62, 0xF2.toByte(), 0x00,
            0x17, 0x70,               // rpm_w = 6000
            0x03, 0xB6.toByte(),      // load_w = 950
            0x69                      // temp = 105
        ))

        // ── Phase 3: Start logging ──────────────────────────────────────
        logger.startLogging()
        delay(500)

        // ── Phase 4: Verify SLCAN open sequence was transmitted ─────────
        val transmitted = String(fakePort.transmitted.toByteArray(), Charsets.US_ASCII)

        // Should see: C\r (reset), S6\r (500kbps), O\r (open channel)
        assertTrue(transmitted.contains("C\r"), "Should send close command")
        assertTrue(transmitted.contains("S6\r"), "Should set 500kbps bitrate")
        assertTrue(transmitted.contains("O\r"), "Should open CAN channel")

        // Verify the open sequence order: C comes before S6, S6 before O
        val closeIdx = transmitted.indexOf("C\r")
        val bitrateIdx = transmitted.indexOf("S6\r")
        val openIdx = transmitted.indexOf("O\r")
        assertTrue(closeIdx < bitrateIdx, "Close should come before bitrate set")
        assertTrue(bitrateIdx < openIdx, "Bitrate set should come before open")

        // ── Phase 5: Verify SLCAN frame format ──────────────────────────
        // After open sequence, next transmitted data should be CAN frames
        // Session start request: t7E08 02 10 03 00 00 00 00 00 \r
        assertTrue(transmitted.contains("t7E0"),
            "Should transmit standard CAN frames with ID 0x7E0")

        // ── Phase 6: Verify samples ─────────────────────────────────────
        val session = logger.session.value
        assertNotNull(session, "Session should be active")
        assertTrue(session!!.samples.size >= 1,
            "Should have collected at least 1 sample via SLCAN, got ${session.samples.size}")

        val s1 = session.samples[0]
        assertEquals(750.0, s1.values[1], 0.5, "RPM: 0.25 * 3000 = 750")
        assertEquals(80.0, s1.values[2], 0.5, "Load: 0.1 * 800 = 80")
        assertEquals(72.0, s1.values[3], 0.5, "Temp: 1.0 * 112 - 40 = 72")

        if (session.samples.size >= 2) {
            val s2 = session.samples[1]
            assertEquals(1500.0, s2.values[1], 0.5, "RPM: 0.25 * 6000 = 1500")
            assertEquals(95.0, s2.values[2], 0.5, "Load: 0.1 * 950 = 95")
            assertEquals(65.0, s2.values[3], 0.5, "Temp: 1.0 * 105 - 40 = 65")
        }

        // ── Phase 7: Stop and disconnect ────────────────────────────────
        // Queue stop responses (best effort)
        queueSlcanSingleFrame(fakePort, 0x7E8, byteArrayOf(
            0x6C, 0x03, 0xF2.toByte(), 0x00
        ))
        queueSlcanSingleFrame(fakePort, 0x7E8, byteArrayOf(
            0x50, 0x01, 0x00, 0x19, 0x01, 0xF4.toByte()
        ))

        logger.stopLogging()
        assertEquals(LoggerStatus.CONNECTED, logger.status.value)

        logger.disconnect()
        assertEquals(LoggerStatus.DISCONNECTED, logger.status.value)

        // Verify close command was sent during cleanup
        val finalTransmitted = String(fakePort.transmitted.toByteArray(), Charsets.US_ASCII)
        // Count 'C\r' occurrences: should be at least 2 (open reset + close cleanup)
        val closeCount = "C\r".toRegex().findAll(finalTransmitted).count()
        assertTrue(closeCount >= 2,
            "Should send C\\r at open (reset) and close (cleanup). Found $closeCount")
    }

    @Test
    fun `SLCAN open sequence with different bitrate`() = runBlocking {
        val fakePort = data.logger.protocol.FakeSerialPortWrapper("CAN_250K")
        val provider = data.logger.protocol.FakeSerialPortProvider(mapOf("CAN_250K" to fakePort))
        val slcanTransport = SlcanTransport(provider)
        val logger = UdsNativeLogger(slcanTransport)

        val ecuFile = createTestEcuFile()

        logger.connect(LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = ecuFile.absolutePath,
            comPort = "CAN_250K",
            canBitrate = 250_000
        ))

        assertEquals(LoggerStatus.CONNECTED, logger.status.value)

        // Queue session start — will fail after this since no DID response,
        // but we just want to verify the open sequence with 250kbps
        queueSlcanSingleFrame(fakePort, 0x7E8, byteArrayOf(
            0x50, 0x03, 0x00, 0x19, 0x01, 0xF4.toByte()
        ))

        // Let startLogging() attempt (it will error on DID define, which is expected)
        logger.startLogging()
        delay(200)

        val transmitted = String(fakePort.transmitted.toByteArray(), Charsets.US_ASCII)

        // Verify 250kbps bitrate command
        assertTrue(transmitted.contains("S5\r"),
            "Should set 250kbps (S5). Transmitted: ${transmitted.take(100)}")
        assertTrue(fakePort.baudRate == 115200,
            "Serial baud should be 115200 for SLCAN adapter. Got: ${fakePort.baudRate}")

        logger.disconnect()
    }

    @Test
    fun `SLCAN serial port configuration`() = runBlocking {
        val fakePort = data.logger.protocol.FakeSerialPortWrapper("USB0")
        val provider = data.logger.protocol.FakeSerialPortProvider(mapOf("USB0" to fakePort))
        val slcanTransport = SlcanTransport(provider)
        val logger = UdsNativeLogger(slcanTransport)

        val ecuFile = createTestEcuFile()

        logger.connect(LoggerConfig(
            loggerMode = LoggerMode.NATIVE_UDS,
            ecuFile = ecuFile.absolutePath,
            comPort = "USB0",
            baudRate = 500_000
        ))

        // Queue minimal responses for startLogging to open the port and start session
        queueSlcanSingleFrame(fakePort, 0x7E8, byteArrayOf(0x50, 0x03, 0x00, 0x19, 0x01, 0xF4.toByte()))
        // startLogging will error after session start (no DID define FC queued),
        // triggering cleanup which closes the port. That's OK — we verify the
        // serial config was SET correctly (values persist on the wrapper after close).
        logger.startLogging()
        delay(200)

        // Verify serial port was configured correctly before open
        assertEquals(115200, fakePort.baudRate, "SLCAN adapters use 115200 baud on serial")
        assertEquals(8, fakePort.dataBits, "8 data bits")
        assertEquals(1, fakePort.stopBits, "1 stop bit")
        assertEquals(0, fakePort.parity, "No parity")

        // Verify the open sequence was transmitted (proves port was opened)
        val transmitted = String(fakePort.transmitted.toByteArray(), Charsets.US_ASCII)
        assertTrue(transmitted.contains("C\r"), "Should have sent close command (port was opened)")

        logger.disconnect()
    }
}

class IsoTpTransportTest {

    @Test
    fun `send single frame for short message`() = kotlinx.coroutines.runBlocking {
        val fakeCan = FakeCanTransport()
        val isoTp = IsoTpTransport(fakeCan, txId = 0x7E0, rxId = 0x7E8)

        // Send a 3-byte UDS message
        isoTp.send(byteArrayOf(0x10, 0x03, 0x00))

        assertEquals(1, fakeCan.sentFrames.size)
        val frame = fakeCan.sentFrames[0]
        assertEquals(0x7E0, frame.id)
        assertEquals(8, frame.data.size) // CAN frame is always 8 bytes

        // PCI: single frame, length=3
        assertEquals(0x03.toByte(), frame.data[0])
        // Data bytes
        assertEquals(0x10.toByte(), frame.data[1])
        assertEquals(0x03.toByte(), frame.data[2])
        assertEquals(0x00.toByte(), frame.data[3])
    }

    @Test
    fun `receive single frame`() = kotlinx.coroutines.runBlocking {
        val fakeCan = FakeCanTransport()
        val isoTp = IsoTpTransport(fakeCan, txId = 0x7E0, rxId = 0x7E8)

        // Queue a single-frame response: SF with 3 data bytes
        fakeCan.queueResponse(CanFrame(0x7E8, byteArrayOf(0x03, 0x50, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00)))

        val response = isoTp.receive()
        assertEquals(3, response.size)
        assertEquals(0x50.toByte(), response[0])
        assertEquals(0x03.toByte(), response[1])
    }

    @Test
    fun `receive multi-frame message`() = kotlinx.coroutines.runBlocking {
        val fakeCan = FakeCanTransport()
        val isoTp = IsoTpTransport(fakeCan, txId = 0x7E0, rxId = 0x7E8)

        // First Frame: total length=10, 6 data bytes
        fakeCan.queueResponse(CanFrame(0x7E8, byteArrayOf(
            0x10, 0x0A, // FF: length=10
            0x62, 0xF2.toByte(), 0x00, 0x01, 0x02, 0x03  // first 6 bytes
        )))

        // After we send FC, the ECU sends Consecutive Frame
        // The FC send will trigger, then we need CF queued
        fakeCan.queueResponse(CanFrame(0x7E8, byteArrayOf(
            0x21, // CF: seq=1
            0x04, 0x05, 0x06, 0x07, 0x00, 0x00, 0x00  // remaining 4 bytes + padding
        )))

        val response = isoTp.receive()
        assertEquals(10, response.size)
        assertEquals(0x62.toByte(), response[0])  // ReadDataByIdentifier positive response
        assertEquals(0xF2.toByte(), response[1])
        assertEquals(0x07.toByte(), response[9])

        // Verify we sent a Flow Control frame
        assertTrue(fakeCan.sentFrames.isNotEmpty(), "Should have sent FC frame")
        val fc = fakeCan.sentFrames[0]
        assertEquals(0x7E0, fc.id)
        assertEquals(0x30.toByte(), fc.data[0]) // FC: continue (0x30)
    }

    @Test
    fun `SLCAN frame parsing`() {
        val slcan = SlcanTransport(data.logger.protocol.FakeSerialPortProvider())

        // Standard frame: t07E83E00000000000000
        val frame = slcan.parseSlcanFrame("t7E88112233445566778800")
        assertNotNull(frame)
        assertEquals(0x7E8, frame!!.id)
        assertEquals(8, frame.data.size)
    }

    @Test
    fun `SLCAN bitrate commands`() {
        assertEquals("S0", SlcanTransport.bitrateToSlcan(10_000))
        assertEquals("S4", SlcanTransport.bitrateToSlcan(125_000))
        assertEquals("S6", SlcanTransport.bitrateToSlcan(500_000))
        assertEquals("S8", SlcanTransport.bitrateToSlcan(1_000_000))
    }

    @Test
    fun `CAN adapter type enum`() {
        assertEquals("SLCAN (CANable, USBtin)", CanAdapterType.SLCAN.displayName)
        assertEquals("PCAN-USB (Peak)", CanAdapterType.PCAN.displayName)
    }

    @Test
    fun `FakeCanTransport queues and sends`() = kotlinx.coroutines.runBlocking {
        val fake = FakeCanTransport()
        fake.open(CanConfig(portName = "test"))

        assertTrue(fake.isOpen)

        fake.sendFrame(0x7E0, byteArrayOf(0x10, 0x03))
        assertEquals(1, fake.sentFrames.size)
        assertEquals(0x7E0, fake.sentFrames[0].id)

        fake.queueResponse(0x7E8, 0x50, 0x03)
        val rx = fake.receiveFrame()
        assertNotNull(rx)
        assertEquals(0x7E8, rx!!.id)

        fake.close()
        assertFalse(fake.isOpen)
    }
}

class PcanTransportTest {

    private class FakePcanBackend : PcanBackend {
        override val libraryName: String = "PCANBasic.dll"
        val calls = mutableListOf<String>()
        val txMessages = mutableListOf<Triple<Short, Int, ByteArray>>()
        val rxQueue = ArrayDeque<Pair<Int, PcanRawMessage?>>()
        val channelConditions = mutableMapOf<Short, Int>()
        var initStatus: Int = PcanTransport.PCAN_ERROR_OK

        override fun initialize(channel: Short, btr0btr1: Short): Int {
            calls += "init:${channel.toInt() and 0xFFFF}:${btr0btr1.toInt() and 0xFFFF}"
            return initStatus
        }

        override fun uninitialize(channel: Short): Int {
            calls += "uninit:${channel.toInt() and 0xFFFF}"
            return PcanTransport.PCAN_ERROR_OK
        }

        override fun reset(channel: Short): Int {
            calls += "reset:${channel.toInt() and 0xFFFF}"
            return PcanTransport.PCAN_ERROR_OK
        }

        override fun write(channel: Short, id: Int, msgType: Byte, data: ByteArray): Int {
            txMessages += Triple(channel, id, data.clone())
            return PcanTransport.PCAN_ERROR_OK
        }

        override fun read(channel: Short): Pair<Int, PcanRawMessage?> =
            if (rxQueue.isNotEmpty()) rxQueue.removeFirst() else PcanTransport.PCAN_ERROR_QRCVEMPTY to null

        override fun setIntValue(channel: Short, parameter: Byte, value: Int): Int {
            calls += "set:${parameter.toInt() and 0xFF}=$value"
            return PcanTransport.PCAN_ERROR_OK
        }

        override fun getIntValue(channel: Short, parameter: Byte): Pair<Int, Int> {
            val cond = channelConditions[channel] ?: PcanTransport.PCAN_CHANNEL_UNAVAILABLE
            return PcanTransport.PCAN_ERROR_OK to cond
        }

        override fun filterMessages(channel: Short, fromId: Int, toId: Int, mode: Byte): Int {
            calls += "filter:$fromId..$toId:$mode"
            return PcanTransport.PCAN_ERROR_OK
        }
    }

    @Test
    fun `PCAN bitrate conversion maps standard CAN rates to BTR0-BTR1`() {
        assertEquals(PcanTransport.PCAN_BAUD_500K, PcanTransport.bitrateToBtr0Btr1(500_000))
        assertEquals(PcanTransport.PCAN_BAUD_250K, PcanTransport.bitrateToBtr0Btr1(250_000))
        assertEquals(PcanTransport.PCAN_BAUD_125K, PcanTransport.bitrateToBtr0Btr1(125_000))
        assertEquals(PcanTransport.PCAN_BAUD_1M, PcanTransport.bitrateToBtr0Btr1(1_000_000))
        assertEquals(PcanTransport.PCAN_BAUD_500K, PcanTransport.bitrateToBtr0Btr1(333_333))
    }

    @Test
    fun `TPCANMsgStruct matches Peak PCANBasic and MacCAN PCBUSB C ABI layout`() {
        val msg = TPCANMsgStruct()
        assertEquals(16, msg.size(), "TPCANMsg must be 16 bytes (4 + 1 + 1 + 8 + 2 trailing align pad)")
    }

    @Test
    fun `PCAN environment probe detects Ready, Occupied, and PCAN-View USB channels`() {
        val fake = FakePcanBackend().apply {
            channelConditions[PcanChannel.USB1.handle] = PcanTransport.PCAN_CHANNEL_AVAILABLE
            channelConditions[PcanChannel.USB2.handle] = PcanTransport.PCAN_CHANNEL_OCCUPIED
            channelConditions[PcanChannel.USB3.handle] = PcanTransport.PCAN_CHANNEL_PCANVIEW
        }

        val env = PcanTransport.inspectEnvironment { fake }
        assertTrue(env.driverLoaded)
        assertEquals("PCANBasic.dll", env.libraryName)
        assertEquals(3, env.connectedChannels.size)
        assertEquals(PcanChannelState.AVAILABLE, env.channels.first { it.channel == PcanChannel.USB1 }.state)
        assertEquals(PcanChannelState.OCCUPIED, env.channels.first { it.channel == PcanChannel.USB2 }.state)
        assertEquals(PcanChannelState.PCANVIEW, env.channels.first { it.channel == PcanChannel.USB3 }.state)
        assertTrue(env.hintMessage.contains("PCAN-USB 1 (Ready)"))
        assertTrue(env.hintMessage.contains("PCAN-USB 3 (PCAN-View (shared))"))
    }

    @Test
    fun `PcanTransport initializes channel, applies RX filter, skips status-RTR-foreign frames, and tolerates QOVERRUN`() = runBlocking {
        val fake = FakePcanBackend()
        val transport = PcanTransport { fake }

        transport.open(CanConfig(bitrate = 500_000, txId = 0x7E0, rxId = 0x7E8, pcanChannel = "PCAN_USBBUS2"))

        assertTrue(fake.calls.contains("init:${PcanChannel.USB2.handle.toInt() and 0xFFFF}:${PcanTransport.PCAN_BAUD_500K.toInt() and 0xFFFF}"))
        assertTrue(fake.calls.contains("set:${PcanTransport.PCAN_BUSOFF_AUTORESET.toInt()}=1"))
        assertTrue(fake.calls.contains("set:${PcanTransport.PCAN_MESSAGE_FILTER.toInt()}=0"))
        assertTrue(fake.calls.contains("filter:${0x7E8}..${0x7E8}:0"))
        assertTrue(fake.calls.contains("reset:${PcanChannel.USB2.handle.toInt() and 0xFFFF}"))

        transport.sendFrame(0x7E0, byteArrayOf(0x02, 0x10, 0x03, 0, 0, 0, 0, 0))
        assertEquals(1, fake.txMessages.size)
        assertEquals(PcanChannel.USB2.handle, fake.txMessages[0].first)
        assertEquals(0x7E0, fake.txMessages[0].second)

        // Queue status frame, foreign ID frame, transient QOVERRUN, and finally valid 0x7E8 response
        fake.rxQueue.addLast(PcanTransport.PCAN_ERROR_OK to PcanRawMessage(0x7E8, PcanTransport.PCAN_MESSAGE_STATUS, byteArrayOf(0, 0, 0, 0)))
        fake.rxQueue.addLast(PcanTransport.PCAN_ERROR_OK to PcanRawMessage(0x280, 0, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)))
        fake.rxQueue.addLast(PcanTransport.PCAN_ERROR_QOVERRUN to null)
        fake.rxQueue.addLast(PcanTransport.PCAN_ERROR_OK to PcanRawMessage(0x7E8, 0, byteArrayOf(0x02, 0x50, 0x03, 0, 0, 0, 0, 0)))

        val frame = transport.receiveFrame(timeout = 500)
        assertNotNull(frame)
        assertEquals(0x7E8, frame!!.id)
        assertEquals(0x50.toByte(), frame.data[1])

        // flushRx drains stale frames cleanly
        fake.rxQueue.addLast(PcanTransport.PCAN_ERROR_OK to PcanRawMessage(0x7E8, 0, byteArrayOf(0x01, 0x00)))
        transport.flushRx()
        assertTrue(fake.rxQueue.isEmpty())

        transport.close()
        assertTrue(fake.calls.contains("uninit:${PcanChannel.USB2.handle.toInt() and 0xFFFF}"))
    }

    @Test
    fun `missing driver message is OS-specific for Windows and macOS`() {
        assertTrue(PcanTransport.missingDriverMessage("Windows 11").contains("PCANBasic.dll"))
        assertTrue(PcanTransport.missingDriverMessage("Mac OS X").contains("libPCBUSB.dylib"))
        assertTrue(PcanTransport.missingDriverMessage("Linux").contains("libpcanbasic.so"))
    }
}

class StandardUdsDidAndMed17Test {

    private fun queueSf(fake: FakeCanTransport, rxId: Int, data: ByteArray) {
        val frame = ByteArray(8)
        frame[0] = data.size.toByte()
        data.copyInto(frame, 1)
        fake.queueResponse(CanFrame(rxId, frame))
    }

    private fun queueMf(fake: FakeCanTransport, rxId: Int, data: ByteArray) {
        val ff = ByteArray(8)
        ff[0] = (0x10 or ((data.size shr 8) and 0x0F)).toByte()
        ff[1] = (data.size and 0xFF).toByte()
        val first = minOf(6, data.size)
        data.copyInto(ff, 2, 0, first)
        fake.queueResponse(CanFrame(rxId, ff))
        var offset = first
        var seq = 1
        while (offset < data.size) {
            val cf = ByteArray(8)
            cf[0] = (0x20 or (seq and 0x0F)).toByte()
            val chunk = minOf(7, data.size - offset)
            data.copyInto(cf, 1, offset, offset + chunk)
            fake.queueResponse(CanFrame(rxId, cf))
            offset += chunk
            seq = (seq + 1) and 0x0F
        }
    }

    @Test
    fun `StandardUdsDids decodes ISO 14229 0xF4xx signals accurately`() {
        assertEquals(3500.0, StandardUdsDids.BY_DID[0xF40C]!!.decode(byteArrayOf(0x36, 0xB0.toByte())), 0.01) // RPM = 14000 / 4
        assertEquals(2500.0, StandardUdsDids.BY_DID[0xF40B]!!.decode(byteArrayOf(250.toByte())), 0.01) // MAP 250 kPa = 2500 mbar
        assertEquals(1010.0, StandardUdsDids.BY_DID[0xF433]!!.decode(byteArrayOf(101.toByte())), 0.01) // Baro 101 kPa = 1010 mbar
        assertEquals(14.0, StandardUdsDids.BY_DID[0xF40E]!!.decode(byteArrayOf(156.toByte())), 0.01) // Timing 156/2 - 64 = 14 deg
        assertEquals(0.80, StandardUdsDids.BY_DID[0xF434]!!.decode(byteArrayOf(0x66, 0x66, 0x00, 0x00)), 0.002) // Lambda B1 ~0.80
        assertEquals(0.82, StandardUdsDids.BY_DID[0xF438]!!.decode(byteArrayOf(0x68, 0xF6.toByte(), 0x00, 0x00)), 0.002) // Lambda B2 (4.0T V8) ~0.82
        assertEquals(150.0, StandardUdsDids.BY_DID[0xF423]!!.decode(byteArrayOf(0x05, 0xDC.toByte())), 0.01) // Rail 1500 * 0.1 = 150 bar
        assertEquals(90.0, StandardUdsDids.BY_DID[0xF405]!!.decode(byteArrayOf(130.toByte())), 0.01) // Coolant 130 - 40 = 90 C
        assertEquals(102.0, StandardUdsDids.BY_DID[0xF45C]!!.decode(byteArrayOf(142.toByte())), 0.01) // Oil temp 142 - 40 = 102 C
        assertEquals(14.2, StandardUdsDids.BY_DID[0xF442]!!.decode(byteArrayOf(0x37, 0x78)), 0.01) // Battery 14200 mV = 14.2 V
    }

    @Test
    fun `probeEcu identifies MED17 part number, SW version, engine name, VIN, and live RPM`() = runBlocking {
        val fake = FakeCanTransport()
        val logger = UdsNativeLogger(fake, littleEndian = true)

        // 1. Session 0x10 0x03 -> 0x50 0x03
        queueSf(fake, 0x7E8, byteArrayOf(0x50, 0x03))
        // 2. 0xF187 Spare Part Number ("8S0907404E ")
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x87.toByte()) + "8S0907404E ".toByteArray())
        // 3. 0xF189 SW Version ("0002")
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x89.toByte()) + "0002".toByteArray())
        // 4. 0xF197 System Name ("2.5l R5 TFSI")
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x97.toByte()) + "2.5l R5 TFSI".toByteArray())
        // 5. 0xF190 VIN
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x90.toByte()) + "WUABWGFF7J1900001".toByteArray())
        // 6. 0xF40C live RPM = 850 rpm (raw 3400 = 0x0D48)
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF4.toByte(), 0x0C, 0x0D, 0x48))
        // 7. Stop session 0x10 0x01
        queueSf(fake, 0x7E8, byteArrayOf(0x50, 0x01))

        val res = logger.probeEcu(LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN))
        assertTrue(res.success, "Expected successful ECU probe: ${res.summary}")
        assertEquals("8S0907404E", res.partNumber)
        assertEquals("0002", res.swVersion)
        assertEquals("2.5l R5 TFSI", res.systemName)
        assertEquals("WUABWGFF7J1900001", res.vin)
        assertNull(res.calId)
        assertTrue(res.cvns.isEmpty())
        assertNull(res.flashStatusByte)
        assertEquals(850.0, res.liveRpm!!, 0.1)
        assertTrue(res.udsDidSupported)
        assertFalse(fake.isOpen, "probeEcu must close CAN transport after probing")
    }

    @Test
    fun `probeEcu reads OBD Mode 09 CALID and CVN plus VAG 0xF1DF flash status on C7_5 S6 MED17_1_1`() = runBlocking {
        val fake = FakeCanTransport()
        val logger = UdsNativeLogger(fake, littleEndian = true)

        // 1. Session 0x10 0x03 -> 0x50 0x03
        queueSf(fake, 0x7E8, byteArrayOf(0x50, 0x03))
        // 2. 0xF187 Spare Part Number ("4G0906014C ")
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x87.toByte()) + "4G0906014C ".toByteArray())
        // 3. 0xF189 SW Version ("0009")
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x89.toByte()) + "0009".toByteArray())
        // 4. 0xF197 System Name ("4.0l V8TFSI")
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x97.toByte()) + "4.0l V8TFSI".toByteArray())
        // 5. 0xF190 VIN
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x90.toByte()) + "WAUF2AFC5GN012345".toByteArray())
        // 6. 0xF40C live RPM = 720 rpm (raw 2880 = 0x0B40)
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF4.toByte(), 0x0C, 0x0B, 0x40))
        // 7. Stop session 0x10 0x01
        queueSf(fake, 0x7E8, byteArrayOf(0x50, 0x01))
        // 8. OBD Mode 09 PID 04 (CALID, 16-byte ASCII "4G0906014C  0009")
        queueMf(fake, 0x7E8, byteArrayOf(0x49, 0x04, 0x01) + "4G0906014C  0009".toByteArray())
        // 9. OBD Mode 09 PID 06 (CVN): simulate NRC 0x78 ResponsePending followed by 1 CVN = 0xA1B2C3D4
        queueSf(fake, 0x7E8, byteArrayOf(0x7F, 0x09, 0x78))
        queueSf(fake, 0x7E8, byteArrayOf(0x49, 0x06, 0x01, 0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte()))
        // 10. UDS 0x22 0xF1DF VAG flash status byte = 0x40
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0xDF.toByte(), 0x40))

        val res = logger.probeEcu(LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN))
        assertTrue(res.success)
        assertEquals("4G0906014C", res.partNumber)
        assertEquals("0009", res.swVersion)
        assertEquals("4G0906014C  0009", res.calId)
        assertEquals(listOf("A1B2C3D4"), res.cvns)
        assertEquals(0x40, res.flashStatusByte)
        assertEquals(720.0, res.liveRpm!!, 0.1)

        // Verify exact outbound ISO-TP single-frame CAN requests ([0x02, 0x09, 0x04], [0x02, 0x09, 0x06], [0x03, 0x22, 0xF1, 0xDF]) in order
        val txPayloads = fake.sentFrames.filter { it.id == 0x7E0 }.map { it.data }
        val mode09CalIdx = txPayloads.indexOfFirst { it.size >= 3 && it[0] == 0x02.toByte() && it[1] == 0x09.toByte() && it[2] == 0x04.toByte() }
        val mode09CvnIdx = txPayloads.indexOfFirst { it.size >= 3 && it[0] == 0x02.toByte() && it[1] == 0x09.toByte() && it[2] == 0x06.toByte() }
        val f1dfIdx = txPayloads.indexOfFirst { it.size >= 4 && it[0] == 0x03.toByte() && it[1] == 0x22.toByte() && it[2] == 0xF1.toByte() && it[3] == 0xDF.toByte() }
        assertTrue(mode09CalIdx >= 0, "probeEcu must transmit ISO-TP request [0x02, 0x09, 0x04] for Mode 09 CALID")
        assertTrue(mode09CvnIdx > mode09CalIdx, "probeEcu must transmit ISO-TP request [0x02, 0x09, 0x06] after CALID")
        assertTrue(f1dfIdx > mode09CvnIdx, "probeEcu must transmit ISO-TP request [0x03, 0x22, 0xF1, 0xDF] after CVN")
    }

    @Test
    fun `probeEcu tolerates NRCs on Mode 09 CALID CVN and 0xF1DF without failing ECU identification`() = runBlocking {
        val fake = FakeCanTransport()
        val logger = UdsNativeLogger(fake, littleEndian = true)

        queueSf(fake, 0x7E8, byteArrayOf(0x50, 0x03))
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x87.toByte()) + "4G0906014C ".toByteArray())
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF1.toByte(), 0x89.toByte()) + "0006".toByteArray())
        queueSf(fake, 0x7E8, byteArrayOf(0x7F, 0x22, 0x31)) // 0xF197 unsupported
        queueSf(fake, 0x7E8, byteArrayOf(0x7F, 0x22, 0x31)) // 0xF190 unsupported
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF4.toByte(), 0x0C, 0x00, 0x00)) // 0 rpm ignition on
        queueSf(fake, 0x7E8, byteArrayOf(0x50, 0x01))
        // Explicit NRCs for Mode 09 PID 04 (0x12 SubFunctionNotSupported), PID 06 (0x11 ServiceNotSupported), 0xF1DF (0x31)
        queueSf(fake, 0x7E8, byteArrayOf(0x7F, 0x09, 0x12))
        queueSf(fake, 0x7E8, byteArrayOf(0x7F, 0x09, 0x11))
        queueSf(fake, 0x7E8, byteArrayOf(0x7F, 0x22, 0x31))

        val res = logger.probeEcu(LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN))
        assertTrue(res.success)
        assertEquals("4G0906014C", res.partNumber)
        assertEquals("0006", res.swVersion)
        assertNull(res.calId)
        assertTrue(res.cvns.isEmpty())
        assertNull(res.flashStatusByte)
    }

    @Test
    fun `StandardUdsDids decodes multi-record Mode 09 CALID and multi-CVN payloads`() {
        val multiCal = byteArrayOf(0x49, 0x04, 0x02) +
            "4G0906014C  0009".toByteArray() +
            ("SC8G1600" + "\u0000".repeat(8)).toByteArray()
        assertEquals("4G0906014C  0009 / SC8G1600", StandardUdsDids.decodeMode09CalId(multiCal))
        assertNull(StandardUdsDids.decodeMode09CalId(byteArrayOf(0x49, 0x04, 0x00)))
        assertNull(StandardUdsDids.decodeMode09CalId(byteArrayOf(0x7F, 0x09, 0x12)))

        val multiCvn = byteArrayOf(
            0x49, 0x06, 0x02,
            0x01, 0x23, 0x45, 0x67,
            0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(),
        )
        assertEquals(listOf("01234567", "89ABCDEF"), StandardUdsDids.decodeMode09Cvns(multiCvn))
        assertTrue(StandardUdsDids.decodeMode09Cvns(byteArrayOf(0x49, 0x06, 0x01, 0x01, 0x02)).isEmpty())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `LoggerConnectionTab renders CALID CVN and F1DF under logger-probe-result when present and omits when absent`() = runComposeUiTest {
        var currentProbe by mutableStateOf<UdsProbeResult?>(
            UdsProbeResult(
                success = true,
                summary = "Connected: 4G0906014C · SW 0009 · UDS 0x22 OK",
                partNumber = "4G0906014C",
                swVersion = "0009",
                vin = "WAUF2AFC5GN012345",
                calId = "4G0906014C  0009",
                cvns = listOf("A2B41738"),
                flashStatusByte = 0x40,
            )
        )
        setContent {
            MxTTheme {
                ConnectionTab(
                    visibleModes = listOf(LoggerMode.NATIVE_UDS),
                    loggerMode = LoggerMode.NATIVE_UDS,
                    me7loggerPath = "",
                    comPort = "",
                    ecuFile = "",
                    cfgFile = "",
                    connectionType = ConnectionType.COM_PORT,
                    ftdiMode = "",
                    ftdiValue = "",
                    overrideSps = false,
                    samplesPerSecond = "20",
                    overrideBaud = false,
                    baudRate = "115200",
                    syncTimestamp = false,
                    absoluteTimestamps = false,
                    millisecondTimestamps = true,
                    outputLogFile = "",
                    realTimeWrite = false,
                    loggerStatus = LoggerStatus.DISCONNECTED,
                    canAdapterType = CanAdapterType.PCAN,
                    pcanChannel = "PCAN_USBBUS1",
                    pcanStatus = null,
                    udsLoggingMethod = UdsLoggingMethod.STANDARD_DID,
                    canBitrate = "500000",
                    canTxId = "7E0",
                    canRxId = "7E8",
                    serialPorts = emptyList(),
                    probeResult = currentProbe,
                    isProbing = false,
                    onLoggerModeChange = {},
                    onMe7loggerPathChange = {},
                    onComPortChange = {},
                    onEcuFileChange = {},
                    onCfgFileChange = {},
                    onConnectionTypeChange = {},
                    onFtdiModeChange = {},
                    onFtdiValueChange = {},
                    onOverrideSpsChange = {},
                    onSamplesPerSecondChange = {},
                    onOverrideBaudChange = {},
                    onBaudRateChange = {},
                    onSyncTimestampChange = {},
                    onAbsoluteTimestampsChange = {},
                    onMillisecondTimestampsChange = {},
                    onOutputLogFileChange = {},
                    onRealTimeWriteChange = {},
                    onCanAdapterTypeChange = {},
                    onPcanChannelChange = {},
                    onRefreshPcan = {},
                    onUdsLoggingMethodChange = {},
                    onCanBitrateChange = {},
                    onCanTxIdChange = {},
                    onCanRxIdChange = {},
                    onRefreshPorts = {},
                    onProbeEcu = {},
                    onConnect = {},
                    canStartLogging = false,
                    onStartLogging = {},
                    onStopLogging = {},
                    onDisconnect = {},
                    onLoadLogFile = {},
                    onExportCsv = {},
                )
            }
        }
        onNodeWithTag("logger-probe-result").assertExists()
        onNodeWithTag("logger-probe-cal-meta", useUnmergedTree = true)
            .assertExists()
            .assertTextContains("CALID: 4G0906014C  0009 · CVN: A2B41738 · Flash status (F1DF): 0x40")

        currentProbe = UdsProbeResult(
            success = true,
            summary = "Connected: 8S0907404E · SW 0002 · UDS 0x22 OK",
            partNumber = "8S0907404E",
        )
        waitForIdle()
        assertEquals(0, onAllNodesWithTag("logger-probe-cal-meta", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `Standard UDS 0x22 mode logs without ecu file, skips unsupported DIDs, and uses batched reads`() = runBlocking {
        val fake = FakeCanTransport()
        val logger = UdsNativeLogger(fake, littleEndian = true)

        logger.connect(
            LoggerConfig(
                loggerMode = LoggerMode.NATIVE_UDS,
                udsLoggingMethod = UdsLoggingMethod.STANDARD_DID,
                selectedVariableNames = listOf("nmot_w", "pvdks_w", "mshfm_w"),
                samplesPerSecond = 50,
            )
        )
        assertEquals(LoggerStatus.CONNECTED, logger.status.value)
        assertEquals(3, logger.variables.value.size)

        // Session start
        queueSf(fake, 0x7E8, byteArrayOf(0x50, 0x03))
        // Probe nmot_w (0xF40C) -> OK (1000 rpm)
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF4.toByte(), 0x0C, 0x0F, 0xA0.toByte()))
        // Probe pvdks_w (0xF40B) -> OK (2000 mbar)
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF4.toByte(), 0x0B, 200.toByte()))
        // Probe mshfm_w (0xF410) -> NRC 0x31 RequestOutOfRange (unsupported on speed-density RS3!)
        queueSf(fake, 0x7E8, byteArrayOf(0x7F, 0x22, 0x31))
        // Batch probe [0xF40C, 0xF40B] -> OK (multi-DID batched!)
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF4.toByte(), 0x0C, 0x0F, 0xA0.toByte(), 0xF4.toByte(), 0x0B, 200.toByte()))
        // Poll 1 batched: RPM=5000 (0x4E20), MAP=2450 mbar (245)
        queueMf(fake, 0x7E8, byteArrayOf(0x62, 0xF4.toByte(), 0x0C, 0x4E, 0x20, 0xF4.toByte(), 0x0B, 245.toByte()))

        logger.startLogging()
        delay(250)

        assertEquals(2, logger.variables.value.size, "Unsupported mshfm_w must be dropped automatically")
        val session = logger.session.value!!
        assertTrue(session.samples.isNotEmpty(), "Expected at least 1 batched UDS 0x22 sample")
        assertEquals(5000.0, session.samples[0].values[1], 0.1)
        assertEquals(2450.0, session.samples[0].values[2], 0.1)

        logger.disconnect()
    }

    @Test
    fun `TriCore littleEndian mode decodes 16-bit little-endian MED17 RAM values accurately`() = runBlocking {
        val fake = FakeCanTransport()
        val logger = UdsNativeLogger(fake, littleEndian = true)
        val ecu = File.createTempFile("med17_le", ".ecu").apply {
            writeText(
                """
                [Version]
                Version = 1.10
                [Measurements]
                nmot_w, {EngineSpeed}, 0xB0001000, 2, 0xFFFF, {rpm}, 0, 0, 0.25, 0, {RPM}
                """.trimIndent()
            )
            deleteOnExit()
        }

        logger.connect(LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, udsLoggingMethod = UdsLoggingMethod.RAM_ADDRESS_2C, ecuFile = ecu.absolutePath, samplesPerSecond = 50))
        assertEquals(LoggerStatus.CONNECTED, logger.status.value)

        // Session start
        queueSf(fake, 0x7E8, byteArrayOf(0x50, 0x03))
        // 0x2C 0x02 define (10 bytes -> multi-frame TX, needs FC)
        fake.queueResponse(CanFrame(0x7E8, byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0)))
        queueSf(fake, 0x7E8, byteArrayOf(0x6C, 0x02, 0xF2.toByte(), 0x00))
        // Poll response: raw 16000 (0x3E80) in LITTLE-ENDIAN -> [0x80, 0x3E] -> 0.25 * 16000 = 4000.0 rpm!
        queueSf(fake, 0x7E8, byteArrayOf(0x62, 0xF2.toByte(), 0x00, 0x80.toByte(), 0x3E))

        logger.startLogging()
        delay(200)

        val s = logger.session.value!!.samples.first()
        assertEquals(4000.0, s.values[1], 0.1, "TriCore little-endian 0x80,0x3E must decode to 16000 * 0.25 = 4000 RPM")
        logger.disconnect()
    }

    /**
     * Request-driven simulated ISO-TP / UDS ECU over CAN (`0x7E0` -> `0x7E8`) supporting single-frame
     * and multi-frame responses, configurable ISO 14229-1 partial multi-DID `0x22` skipping of `NRC 0x31`,
     * and security-gated `NRC 0x33` DIDs.
     */
    private class SimulatedUdsScanCanTransport(
        private val didPayloads: Map<Int, ByteArray>,
        private val securityGatedDids: Set<Int> = emptySet(),
        private val allowPartialMultiDid: Boolean = true,
        private val singleOnlyDids: Set<Int> = emptySet(),
        private val goSilentAtOrAfterDid: Int? = null,
    ) : CanTransport {
        private val rxQueue = ArrayDeque<CanFrame>()
        private var pendingMultiFrame: ByteArray? = null
        private var _isOpen = false
        val isOpen: Boolean get() = _isOpen
        val udsRequests = mutableListOf<ByteArray>()

        override suspend fun open(config: CanConfig) {
            _isOpen = true
        }

        override suspend fun sendFrame(id: Int, data: ByteArray) {
            if (id != 0x7E0 || data.isEmpty()) return
            val pci = (data[0].toInt() and 0xF0) ushr 4
            if (pci == 0x3) {
                // Flow Control Continue -> emit remaining consecutive frames of pendingMultiFrame
                val full = pendingMultiFrame ?: return
                pendingMultiFrame = null
                var offset = 6
                var seq = 1
                while (offset < full.size) {
                    val cf = ByteArray(8)
                    cf[0] = (0x20 or (seq and 0x0F)).toByte()
                    val chunk = minOf(7, full.size - offset)
                    full.copyInto(cf, 1, offset, offset + chunk)
                    rxQueue.addLast(CanFrame(0x7E8, cf))
                    offset += chunk
                    seq = (seq + 1) and 0x0F
                }
                return
            }
            if (pci != 0x0) return
            val len = data[0].toInt() and 0x0F
            if (len <= 0 || 1 + len > data.size) return
            val req = data.copyOfRange(1, 1 + len)
            udsRequests.add(req)
            val reply = handleUds(req) ?: return
            enqueueIsoTpReply(reply)
        }

        private fun handleUds(req: ByteArray): ByteArray? {
            return when (req[0].toInt() and 0xFF) {
                0x10 -> byteArrayOf(0x50, req.getOrElse(1) { 0x01 })
                0x09 -> when (req.getOrElse(1) { 0 }.toInt() and 0xFF) {
                    0x04 -> byteArrayOf(0x49, 0x04, 0x01) + "4G0906014C  0009".toByteArray()
                    0x06 -> byteArrayOf(0x49, 0x06, 0x01, 0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte())
                    else -> byteArrayOf(0x7F, 0x09, 0x12)
                }
                0x22 -> {
                    if (req.size < 3 || (req.size - 1) % 2 != 0) return byteArrayOf(0x7F, 0x22, 0x13)
                    val didCount = (req.size - 1) / 2
                    val out = ArrayList<Byte>()
                    out.add(0x62)
                    var matched = 0
                    for (i in 0 until didCount) {
                        val did = ((req[1 + i * 2].toInt() and 0xFF) shl 8) or (req[2 + i * 2].toInt() and 0xFF)
                        if (goSilentAtOrAfterDid != null && did >= goSilentAtOrAfterDid && did < 0xF100) {
                            return null
                        }
                        if (didCount > 1 && did in singleOnlyDids) {
                            return byteArrayOf(0x7F, 0x22, 0x31)
                        }
                        if (did in securityGatedDids) {
                            return byteArrayOf(0x7F, 0x22, 0x33)
                        }
                        val payload = didPayloads[did]
                        if (payload == null) {
                            if (didCount > 1 && !allowPartialMultiDid) {
                                return byteArrayOf(0x7F, 0x22, 0x31)
                            }
                        } else {
                            matched++
                            out.add((did ushr 8).toByte())
                            out.add((did and 0xFF).toByte())
                            for (b in payload) out.add(b)
                        }
                    }
                    if (matched == 0) byteArrayOf(0x7F, 0x22, 0x31) else out.toByteArray()
                }
                else -> byteArrayOf(0x7F, req[0], 0x11)
            }
        }

        private fun enqueueIsoTpReply(payload: ByteArray) {
            if (payload.size <= 7) {
                val sf = ByteArray(8)
                sf[0] = payload.size.toByte()
                payload.copyInto(sf, 1)
                rxQueue.addLast(CanFrame(0x7E8, sf))
            } else {
                val ff = ByteArray(8)
                ff[0] = (0x10 or ((payload.size ushr 8) and 0x0F)).toByte()
                ff[1] = (payload.size and 0xFF).toByte()
                payload.copyInto(ff, 2, 0, 6)
                pendingMultiFrame = payload
                rxQueue.addLast(CanFrame(0x7E8, ff))
            }
        }

        override suspend fun receiveFrame(timeout: Long): CanFrame? =
            if (rxQueue.isNotEmpty()) rxQueue.removeFirst() else null

        override fun close() {
            _isOpen = false
        }
    }

    @Test
    fun `scanDidsToCsv sweeps DID range with 3-DID batch skip splits non-0x31 NRCs and writes exact CSV`() = runBlocking {
        val tempDir = Files.createTempDirectory("mxt-did-scan").toFile()
        try {
            val didMap = mapOf(
                0xF187 to "4G0906014C ".toByteArray(),
                0xF189 to "0009".toByteArray(),
                0xF197 to "4.0l V8TFSI".toByteArray(),
                0xF19E to "EV_ECM40TFS0114G0906014C".toByteArray(),
                0xF190 to "WAUF2AFC5GN012345".toByteArray(),
                0xF1DF to byteArrayOf(0x40),
                0x1001 to byteArrayOf(0x82.toByte()),
                0x1004 to byteArrayOf(0xFF.toByte(), 0xCE.toByte()),
                0x1008 to byteArrayOf(0x00, 0x01, 0x86.toByte(), 0xA0.toByte()),
                0x1012 to "EV_ECM40\u0000\u0000".toByteArray(),
            )
            // 0x1007 is in the same 3-DID batch [0x1006, 0x1007, 0x1008] as valid sibling 0x1008
            val sim = SimulatedUdsScanCanTransport(
                didPayloads = didMap,
                securityGatedDids = setOf(0x1007),
                allowPartialMultiDid = true,
            )
            val logger = UdsNativeLogger(sim, littleEndian = true)
            val csvFile = File(tempDir, "s6_scan.csv")
            val progresses = mutableListOf<UdsDidScanProgress>()

            val res = logger.scanDidsToCsv(
                cfg = LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN),
                outputFile = csvFile,
                didRange = 0x1000..0x1017,
                onProgress = { progresses.add(it) },
            )

            assertTrue(res.success, "Expected successful DID scan: ${res.summary}")
            assertEquals(4, res.foundCount)
            assertEquals(24, res.scannedCount)
            assertEquals("4G0906014C", res.partNumber)
            assertEquals("0009", res.swVersion)
            assertFalse(sim.isOpen, "scanDidsToCsv must close CAN transport when finished")
            assertEquals(24, progresses.last().scannedCount)
            assertEquals(4, progresses.last().foundCount)

            // Confirm 3-DID single-frame batch probes (7-byte UDS [0x22, d0_hi, d0_lo, d1_hi, d1_lo, d2_hi, d2_lo]) ran
            // AND empty chunks (e.g. 0x1009..0x100B) skipped individual 3-byte single-DID queries
            assertTrue(
                sim.udsRequests.any { it.size == 7 && it[0] == 0x22.toByte() },
                "ISO 14229-1 partial-response ECU must use 3-DID single-frame batch probes",
            )
            assertFalse(
                sim.udsRequests.any { it.size == 3 && it[0] == 0x22.toByte() && it[1] == 0x10.toByte() && it[2] == 0x09.toByte() },
                "All-0x31 3-DID batch [0x1009, 0x100A, 0x100B] must skip individual single-DID queries",
            )

            val lines = csvFile.readLines(Charsets.UTF_8)
            assertTrue(lines.contains("# PartNumber: 4G0906014C"))
            assertTrue(lines.contains("# SwVersion: 0009"))
            assertTrue(lines.contains("# AsamOdxId: EV_ECM40TFS0114G0906014C"))
            assertTrue(lines.contains("# CALID: 4G0906014C  0009"))
            assertTrue(lines.contains("# CVN: A1B2C3D4"))
            assertTrue(lines.contains("# FlashStatusF1DF: 0x40"))
            assertTrue(lines.contains("# DidRange: 0x1000..0x1017"))
            assertTrue(lines.contains("# SupportedCount: 4"))

            val dataRows = lines.filter { !it.startsWith("#") }
            assertEquals(
                listOf(
                    "did_hex,byte_len,raw_hex,u8,u16_be,s16_be,u16_le,s16_le,u32_be,u32_le,ascii,known_signal,known_value,known_unit",
                    "0x1001,1,82,130,,,,,,,,,,",
                    "0x1004,2,FFCE,,65486,-50,52991,-12545,,,,,,",
                    "0x1008,4,000186A0,,,,,,100000,2693136640,,,,",
                    "0x1012,10,45565F45434D34300000,,,,,,,,EV_ECM40,,,",
                ),
                dataRows,
            )

            // Also verify non-partial-multi-DID ECUs automatically fall back to 1-DID probing with identical results
            val singleOnlySim = SimulatedUdsScanCanTransport(
                didPayloads = didMap,
                securityGatedDids = setOf(0x1007),
                allowPartialMultiDid = false,
            )
            val fallbackCsv = File(tempDir, "s6_scan_single.csv")
            val fallbackRes = UdsNativeLogger(singleOnlySim, littleEndian = true).scanDidsToCsv(
                cfg = LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN),
                outputFile = fallbackCsv,
                didRange = 0x1000..0x1017,
            )
            assertTrue(fallbackRes.success)
            assertEquals(4, fallbackRes.foundCount)
            assertEquals(dataRows, fallbackCsv.readLines(Charsets.UTF_8).filter { !it.startsWith("#") })

            // Verify known standard 0xF4xx and 0xF1xx identification labels in buildDidScanEntry
            val rpmEntry = StandardUdsDids.buildDidScanEntry(0xF40C, byteArrayOf(0x0B, 0x40))
            assertEquals("nmot_w", rpmEntry.knownSignal)
            assertEquals("720.0000", rpmEntry.knownValue)
            assertEquals("rpm", rpmEntry.knownUnit)

            val partEntry = StandardUdsDids.buildDidScanEntry(0xF187, "4G0906014C ".toByteArray())
            assertEquals("SparePartNumber", partEntry.knownSignal)
            assertEquals("4G0906014C", partEntry.knownValue)
            assertEquals("", partEntry.knownUnit)

            val statusEntry = StandardUdsDids.buildDidScanEntry(0xF1DF, byteArrayOf(0x40))
            assertEquals("FlashProgrammingStatus", statusEntry.knownSignal)
            assertEquals("0x40", statusEntry.knownValue)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `StandardUdsDids decodes firmware-verified VAG MED17 0x22 tuning channels and isolates non-0xF4xx DIDs from OBD Mode 01`() = runBlocking {
        assertEquals(StandardUdsDids.ALL.size, StandardUdsDids.BY_DID.size, "Every StandardUdsDid must have a unique DID")
        assertEquals(StandardUdsDids.ALL.size, StandardUdsDids.BY_NAME.size, "Every StandardUdsDid must have a unique canonical name")

        // Per-cylinder knock retard 1..8: 0x10E2..0x10E9 (signed 8-bit * 0.75 deg)
        assertEquals(-3.0, StandardUdsDids.BY_DID.getValue(0x10E2).decode(byteArrayOf(0xFC.toByte())), 1e-6)
        assertEquals(6.0, StandardUdsDids.BY_DID.getValue(0x10E9).decode(byteArrayOf(0x08)), 1e-6)

        // Exact live idle raw integers from Audi S6 4.0T MED17.1.1 (4G0906014D SW 0001 VCDS blockmap)
        // 10197 (0x27D5) * 0.078125 = 796.640625 mbar (pvds_w, Charge air pressure specified)
        assertEquals(796.640625, StandardUdsDids.BY_DID.getValue(0x11F1).decode(byteArrayOf(0x27, 0xD5.toByte())), 1e-6)
        // 12795 (0x31FB) * 0.078125 = 999.609375 mbar (pvdg1_w, Pre-throttle boost pressure actual)
        assertEquals(999.609375, StandardUdsDids.BY_DID.getValue(0x11EE).decode(byteArrayOf(0x31, 0xFB.toByte())), 1e-6)
        // 3538 (0x0DD2) * 0.078125 = 276.40625 mbar (psrg_w, Intake manifold pressure actual B1)
        assertEquals(276.40625, StandardUdsDids.BY_DID.getValue(0x11DA).decode(byteArrayOf(0x0D, 0xD2.toByte())), 1e-6)
        // 12817 (0x3211) * 0.078125 = 1001.328125 mbar (pvd2_w, Charge air pressure B2 actual)
        assertEquals(1001.328125, StandardUdsDids.BY_DID.getValue(0x15BE).decode(byteArrayOf(0x32, 0x11)), 1e-6)
        // 814 (0x032E) * 0.0234375 = 19.078125 % (rlsol_w, Requested engine load)
        assertEquals(19.078125, StandardUdsDids.BY_DID.getValue(0x121C).decode(byteArrayOf(0x03, 0x2E)), 1e-6)
        // 128 (0x80) * 0.390625 = 50.0 % (ldtvm_w, Wastegate duty cycle)
        assertEquals(50.0, StandardUdsDids.BY_DID.getValue(0x11A3).decode(byteArrayOf(0x80.toByte())), 1e-6)
        // 31821 (0x7C4D) / 32768.0 = 0.971100 (fra_w, Long-term fuel trim factor)
        assertEquals(0.971099853515625, StandardUdsDids.BY_DID.getValue(0x13F4).decode(byteArrayOf(0x7C, 0x4D)), 1e-9)
        // 26 (0x001A) * 0.046875 = 1.21875 % (rka_w, Additive mixture adaptation)
        assertEquals(1.21875, StandardUdsDids.BY_DID.getValue(0x11BE).decode(byteArrayOf(0x00, 0x1A)), 1e-6)
        // 5966 (0x174E) * 0.0005 = 2.9830 MPa & 5946 (0x173A) * 0.0005 = 2.9730 MPa (HPFP actual & specified)
        assertEquals(2.983, StandardUdsDids.BY_DID.getValue(0x159F).decode(byteArrayOf(0x17, 0x4E)), 1e-6)
        assertEquals(2.973, StandardUdsDids.BY_DID.getValue(0x11D7).decode(byteArrayOf(0x17, 0x3A)), 1e-6)
        // 5285 (0x14A5) * 0.1 = 528.5 kPa (pbkist_w, Low fuel pressure actual)
        assertEquals(528.5, StandardUdsDids.BY_DID.getValue(0x11C8).decode(byteArrayOf(0x14, 0xA5.toByte())), 1e-6)
        // 1084 (0x0000043C) * 0.001 = 1.084 ms (ti_l, Mean injection time)
        assertEquals(1.084, StandardUdsDids.BY_DID.getValue(0x128C).decode(byteArrayOf(0x00, 0x00, 0x04, 0x3C)), 1e-6)
        // 21119 (0x527F) * 0.0234375 - 273.15 = 221.8265625 C (tabgm_w, Pre-cat EGT)
        assertEquals(221.8265625, StandardUdsDids.BY_DID.getValue(0x1282).decode(byteArrayOf(0x52, 0x7F)), 1e-6)
        // 728 (0x02D8) * 0.1 = 72.8 Nm (ActMod_trqInr) & -2479 (0xF651) * 0.0078125 = -19.3671875 deg (wnwa2_w)
        assertEquals(72.8, StandardUdsDids.BY_DID.getValue(0x1010).decode(byteArrayOf(0x02, 0xD8.toByte())), 1e-6)
        assertEquals(-19.3671875, StandardUdsDids.BY_DID.getValue(0x136D).decode(byteArrayOf(0xF6.toByte(), 0x51)), 1e-6)

        // OBD Mode 01 fallback isolation: 0x1010 (ActMod_trqInr) has low byte 0x10 (SAE J1979 MAF PID!).
        // On a Mode-01-only ECU where UDS 0x22 returns NRC 0x11, startLogging must NEVER send [0x01, 0x10] for ActMod_trqInr.
        val mode01OnlyTransport = object : CanTransport {
            private val rx = ArrayDeque<CanFrame>()
            val mode01PidsRequested = mutableListOf<Int>()
            override suspend fun open(config: CanConfig) {}
            override suspend fun sendFrame(id: Int, data: ByteArray) {
                if (id != 0x7E0) return
                val len = data[0].toInt() and 0x0F
                val req = data.copyOfRange(1, 1 + len)
                val reply = when (req[0].toInt() and 0xFF) {
                    0x10 -> byteArrayOf(0x7F, 0x10, 0x11)
                    0x22 -> byteArrayOf(0x7F, 0x22, 0x11)
                    0x01 -> {
                        val pid = req[1].toInt() and 0xFF
                        mode01PidsRequested.add(pid)
                        when (pid) {
                            0x0C -> byteArrayOf(0x41, 0x0C, 0x0B, 0xB8.toByte()) // 750 rpm
                            0x10 -> byteArrayOf(0x41, 0x10, 0x03, 0xE8.toByte()) // MAF — would corrupt torque if queried!
                            else -> byteArrayOf(0x7F, 0x01, 0x12)
                        }
                    }
                    else -> byteArrayOf(0x7F, req[0], 0x11)
                }
                val sf = ByteArray(8)
                sf[0] = reply.size.toByte()
                reply.copyInto(sf, 1)
                rx.addLast(CanFrame(0x7E8, sf))
            }
            override suspend fun receiveFrame(timeout: Long): CanFrame? = if (rx.isNotEmpty()) rx.removeFirst() else null
            override fun close() {}
        }

        val logger = UdsNativeLogger(mode01OnlyTransport, littleEndian = true)
        logger.connect(
            LoggerConfig(
                loggerMode = LoggerMode.NATIVE_UDS,
                udsLoggingMethod = UdsLoggingMethod.STANDARD_DID,
                selectedVariableNames = listOf("nmot_w", "ActMod_trqInr"),
                samplesPerSecond = 50,
            )
        )
        logger.startLogging()
        delay(80)
        assertFalse(
            0x10 in mode01OnlyTransport.mode01PidsRequested,
            "Manufacturer DID 0x1010 (ActMod_trqInr) must never be queried as OBD Mode 01 PID 0x10 (MAF)",
        )
        assertEquals(listOf("nmot_w"), logger.variables.value.map { it.name })
        logger.disconnect()
    }

    @Test
    fun `scanDidsToCsv detects 3-DID batching via short measurement DID when 0xF187 is single-only streams live and saves partial CSV on timeout`() = runBlocking {
        val tempDir = Files.createTempDirectory("mxt-did-stream").toFile()
        try {
            val didMap = mapOf(
                0xF187 to "4G0906014D ".toByteArray(),
                0xF189 to "0001".toByteArray(),
                0xF40C to byteArrayOf(0x0A, 0x70), // 668.0 rpm (short 2-byte measurement DID)
                0x10E2 to byteArrayOf(0xFE.toByte()), // -1.5 deg dwkrz_0
                0x10E5 to byteArrayOf(0x00), // 0.0 deg dwkrz_3
            )
            // 0xF187 rejects multi-DID 0x22 requests (singleOnlyDids), and ECU goes silent at 0x10EC (simulating Windows USB sleep)
            val sim = SimulatedUdsScanCanTransport(
                didPayloads = didMap,
                allowPartialMultiDid = true,
                singleOnlyDids = setOf(0xF187),
                goSilentAtOrAfterDid = 0x10EC,
            )
            val csvFile = File(tempDir, "partial_s6_scan.csv")
            var midScanFileObservedWithRow = false

            val res = UdsNativeLogger(sim, littleEndian = true).scanDidsToCsv(
                cfg = LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN),
                outputFile = csvFile,
                didRange = 0x10E0..0x1110,
                onProgress = { p ->
                    if (p.foundCount >= 2 && csvFile.isFile) {
                        val liveContent = csvFile.readText(Charsets.UTF_8)
                        if (liveContent.contains("0x10E2,1,FE,") && liveContent.contains("dwkrz_0")) {
                            midScanFileObservedWithRow = true
                        }
                    }
                },
            )

            // 1. Even though 0xF187 rejected multi-DID 0x22, short measurement DID 0xF40C enabled 3-DID batch probing
            assertTrue(
                sim.udsRequests.any { it.size == 7 && it[0] == 0x22.toByte() },
                "3-DID single-frame batching must be enabled via short measurement DID 0xF40C even when 0xF187 is single-DID-only",
            )
            // 2. Discovered DIDs were flushed to disk live BEFORE the scan finished
            assertTrue(midScanFileObservedWithRow, "Discovered DIDs must be flushed to the output CSV live during the scan")

            // 3. When ECU stopped responding at 0x10EC, partial CSV was finalized and preserved on disk
            assertFalse(res.success)
            assertEquals(2, res.foundCount)
            assertEquals(csvFile, res.outputFile, "Partial scan result on ECU timeout must still report saved outputFile")
            assertTrue(csvFile.isFile, "Partial CSV must remain saved on disk after ECU timeout")
            val savedLines = csvFile.readLines(Charsets.UTF_8)
            assertTrue(savedLines.contains("# PartNumber: 4G0906014D"))
            assertTrue(savedLines.any { it.startsWith("# ScanStatus: PARTIAL") })
            assertTrue(savedLines.contains("# SupportedCount: 2"))
            val dataRows = savedLines.filter { !it.startsWith("#") }
            assertEquals(3, dataRows.size) // header + 0x10E2 + 0x10E5
            assertTrue(dataRows[1].startsWith("0x10E2,1,FE,") && dataRows[1].contains(",dwkrz_0,-1.5000,deg"))
            assertTrue(dataRows[2].startsWith("0x10E5,1,00,") && dataRows[2].contains(",dwkrz_3,0.0000,deg"))

            // 4. Special I14229_RDBI handler pages (0xF100..0xF1FF) probe 1-by-1 even when 3-DID batching is active
            // so single-DID-only identification handlers (0xF187) never drop themselves or neighbors (0xF189)
            val idSim = SimulatedUdsScanCanTransport(
                didPayloads = didMap,
                allowPartialMultiDid = true,
                singleOnlyDids = setOf(0xF187),
            )
            val idCsv = File(tempDir, "id_page_scan.csv")
            val idRes = UdsNativeLogger(idSim, littleEndian = true).scanDidsToCsv(
                cfg = LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN),
                outputFile = idCsv,
                didRange = 0xF180..0xF18F,
            )
            assertTrue(idRes.success)
            assertEquals(2, idRes.foundCount, "Both 0xF187 and 0xF189 must be captured even when 0xF187 rejects multi-DID 0x22")
            val idRows = idCsv.readLines(Charsets.UTF_8).filter { !it.startsWith("#") }
            assertTrue(idRows.any { it.startsWith("0xF187,") && it.contains("4G0906014D") })
            assertTrue(idRows.any { it.startsWith("0xF189,") && it.contains("0001") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `negative MED17 dwkrz knock channels light up LoggerChannels tiles and CsvExporter logs parse cleanly in Med17LogParser`() {
        val tempDir = Files.createTempDirectory("mxt-med17-uds-roundtrip").toFile()
        try {
            val defaults = StandardUdsDids.DEFAULTS
            val vars = StandardUdsDids.toLogVariables(defaults)

            // Build one WOT sample with active negative knock retard (-3.0 deg on dwkrz_0, -0.75 deg on dwkrz_4, 0.0 on rest)
            val values = DoubleArray(vars.size + 1)
            values[0] = 1.250
            for (v in vars) {
                values[v.index] = when (v.name) {
                    "nmot_w" -> 4250.0
                    "wdkba" -> 99.6
                    "pus_w", "pu_w" -> 1008.59
                    "pvdg1_w" -> 2380.0
                    "psrg_w" -> 2340.0
                    "pvds_w" -> 2400.0
                    "rl_w" -> 182.5
                    "rlsol_w" -> 185.0
                    "ldtvm_w" -> 74.2
                    "frm_w" -> 1.018
                    "fra_w" -> 0.985
                    "lamsoni_w" -> 0.84
                    "lamsbg_w" -> 0.83
                    "pfuel_hde_w" -> 19.85
                    "prsoll_w" -> 20.0
                    "pbkist_w" -> 580.0
                    "ti_l" -> 4.35
                    "tans" -> 34.0
                    "tmot" -> 91.0
                    "gangi" -> 3.0
                    "dwkrz_0" -> -3.0
                    "dwkrz_4" -> -0.75
                    else -> 0.0
                }
            }
            val sample = data.logger.LogSample(timestamp = 1.250, values = values)

            // Live Logger tile helper must count negative Bosch dwkrz retards and report peak magnitude (3.0 deg)
            val knocking = ui.screens.logger.LoggerChannels.knockingCylinders(vars, sample)
            val largest = ui.screens.logger.LoggerChannels.largestRetard(vars, sample)
            assertEquals(2 to 8, knocking)
            assertNotNull(largest)
            assertEquals(3.0, largest!!.first, 1e-6)
            assertEquals("deg", largest.second)

            // Export Standard UDS 0x22 LogSession via CsvExporter and verify Med17LogParser parses FUEL_TRIM, OPTIMIZER, LDRPID, and PLSOL
            val session = data.logger.LogSession(variables = vars).also {
                it.samples.add(sample)
            }
            val exportedCsv = File(tempDir, "s6_wot_uds.csv")
            data.logger.CsvExporter.export(session, exportedCsv)

            val parser = data.parser.med17log.Med17LogParser()
            val fuelTrim = parser.parseLogFile(data.parser.med17log.Med17LogParser.LogType.FUEL_TRIM, exportedCsv)
            assertEquals(1, fuelTrim.getValue(data.contract.Med17LogFileContract.Header.RPM_COLUMN_HEADER).size)
            assertEquals(1.018, fuelTrim.getValue(data.contract.Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER).single(), 1e-3)

            val optimizer = parser.parseLogFile(data.parser.med17log.Med17LogParser.LogType.OPTIMIZER, exportedCsv)
            assertEquals(1, optimizer.getValue(data.contract.Med17LogFileContract.Header.RPM_COLUMN_HEADER).size)
            assertEquals(2400.0, optimizer.getValue(data.contract.Med17LogFileContract.Header.REQUESTED_PRESSURE_HEADER).single(), 1e-3)
            assertEquals(2380.0, optimizer.getValue(data.contract.Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER).single(), 1e-3)
            assertEquals(1008.59, optimizer.getValue(data.contract.Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER).single(), 1e-2)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `scanDidsToCsv fails fast on dead CAN bus and refuses when logger session is active`() = runBlocking {
        val tempDir = Files.createTempDirectory("mxt-did-dead").toFile()
        try {
            val deadCan = FakeCanTransport()
            val out = File(tempDir, "should_not_exist.csv")
            val deadRes = UdsNativeLogger(deadCan, littleEndian = true).scanDidsToCsv(
                cfg = LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN),
                outputFile = out,
                didRange = 0x1000..0x1005,
            )
            assertFalse(deadRes.success)
            assertTrue(deadRes.summary.contains("ECU did not respond"))
            assertFalse(out.exists(), "Dead-bus scan must not write an empty CSV file")
            assertFalse(deadCan.isOpen)

            val activeCan = FakeCanTransport()
            val connectedLogger = UdsNativeLogger(activeCan, littleEndian = true)
            connectedLogger.connect(
                LoggerConfig(
                    loggerMode = LoggerMode.NATIVE_UDS,
                    udsLoggingMethod = UdsLoggingMethod.STANDARD_DID,
                )
            )
            assertEquals(LoggerStatus.CONNECTED, connectedLogger.status.value)
            val refused = connectedLogger.scanDidsToCsv(
                cfg = LoggerConfig(loggerMode = LoggerMode.NATIVE_UDS, canAdapterType = CanAdapterType.PCAN),
                outputFile = out,
            )
            assertFalse(refused.success)
            assertTrue(refused.summary.contains("Disconnect the active logger session"))
            assertEquals(LoggerStatus.CONNECTED, connectedLogger.status.value)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `LoggerConnectionTab triggers Scan 0x22 DIDs with ECU-named default CSV renders progress and cancel and shows saved path`() = runComposeUiTest {
        val tempDir = Files.createTempDirectory("mxt-did-ui").toFile()
        try {
            val targetCsv = File(tempDir, "uds_0x22_scan_4G0906014C_0009.csv")
            var lastSuggestedName: String? = null
            var chosenScanOutput: File? = null
            var cancelClicks = 0
            var scanning by mutableStateOf(false)
            var scanProgress by mutableStateOf<UdsDidScanProgress?>(null)
            var scanResult by mutableStateOf<UdsDidScanResult?>(null)

            val chooser = object : FileChooser {
                override fun open(title: String, filter: ((String) -> Boolean)?): File? = null
                override fun save(title: String, suggestedName: String?): File? {
                    lastSuggestedName = suggestedName
                    return targetCsv
                }
            }

            setContent {
                MxTTheme {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        ConnectionTab(
                            visibleModes = listOf(LoggerMode.NATIVE_UDS),
                            loggerMode = LoggerMode.NATIVE_UDS,
                            me7loggerPath = "",
                            comPort = "",
                            ecuFile = "",
                            cfgFile = "",
                            connectionType = ConnectionType.COM_PORT,
                            ftdiMode = "",
                            ftdiValue = "",
                            overrideSps = false,
                            samplesPerSecond = "20",
                            overrideBaud = false,
                            baudRate = "115200",
                            syncTimestamp = false,
                            absoluteTimestamps = false,
                            millisecondTimestamps = true,
                            outputLogFile = "",
                            realTimeWrite = false,
                            loggerStatus = LoggerStatus.DISCONNECTED,
                            canAdapterType = CanAdapterType.PCAN,
                            pcanChannel = "PCAN_USBBUS1",
                            pcanStatus = null,
                            udsLoggingMethod = UdsLoggingMethod.STANDARD_DID,
                            canBitrate = "500000",
                            canTxId = "7E0",
                            canRxId = "7E8",
                            serialPorts = emptyList(),
                            probeResult = UdsProbeResult(
                                success = true,
                                summary = "Connected: 4G0906014C · SW 0009 · UDS 0x22 OK",
                                partNumber = "4G0906014C",
                                swVersion = "0009",
                            ),
                            isProbing = false,
                            onLoggerModeChange = {},
                            onMe7loggerPathChange = {},
                            onComPortChange = {},
                            onEcuFileChange = {},
                            onCfgFileChange = {},
                            onConnectionTypeChange = {},
                            onFtdiModeChange = {},
                            onFtdiValueChange = {},
                            onOverrideSpsChange = {},
                            onSamplesPerSecondChange = {},
                            onOverrideBaudChange = {},
                            onBaudRateChange = {},
                            onSyncTimestampChange = {},
                            onAbsoluteTimestampsChange = {},
                            onMillisecondTimestampsChange = {},
                            onOutputLogFileChange = {},
                            onRealTimeWriteChange = {},
                            onCanAdapterTypeChange = {},
                            onPcanChannelChange = {},
                            onRefreshPcan = {},
                            onUdsLoggingMethodChange = {},
                            onCanBitrateChange = {},
                            onCanTxIdChange = {},
                            onCanRxIdChange = {},
                            onRefreshPorts = {},
                            onProbeEcu = {},
                            onConnect = {},
                            canStartLogging = false,
                            onStartLogging = {},
                            onStopLogging = {},
                            onDisconnect = {},
                            onLoadLogFile = {},
                            onExportCsv = {},
                            isScanningDids = scanning,
                            didScanProgress = scanProgress,
                            didScanResult = scanResult,
                            onScanDidsToCsv = { chosenScanOutput = it },
                            onCancelDidScan = { cancelClicks++ },
                        )
                    }
                }
            }

            onNodeWithTag("logger-scan-dids").assertExists().performClick()
            assertEquals("uds_0x22_scan_4G0906014C_0009.csv", lastSuggestedName)
            assertEquals(targetCsv, chosenScanOutput)

            scanning = true
            scanProgress = UdsDidScanProgress(scannedCount = 16384, totalCount = 65536, foundCount = 212, currentDid = 0x3FFF)
            waitForIdle()

            onNodeWithTag("logger-probe-ecu").assertIsNotEnabled()
            onNodeWithTag("logger-did-scan-progress").assertExists()
            onNodeWithTag("logger-did-scan-progress-text", useUnmergedTree = true)
                .assertExists()
                .assertTextContains("0x3FFF (16384/65536 · 25.0%) · 212 supported", substring = true)
            onNodeWithTag("logger-cancel-did-scan").assertExists().performClick()
            assertEquals(1, cancelClicks)

            scanning = false
            scanProgress = null
            scanResult = UdsDidScanResult(
                success = true,
                summary = "Saved 963 supported UDS 0x22 DIDs (4G0906014C SW 0009) to ${targetCsv.name}",
                foundCount = 963,
                scannedCount = 65536,
                outputFile = targetCsv,
            )
            waitForIdle()

            onNodeWithTag("logger-did-scan-result").assertExists()
            onNodeWithTag("logger-did-scan-path", useUnmergedTree = true)
                .assertExists()
                .assertTextContains(targetCsv.absolutePath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `LoggerViewModel scanDidsToCsv streams progress guards concurrent probe and supports cancellation`() = runTest {
        val tempDir = Files.createTempDirectory("mxt-vm-did").toFile()
        try {
            val outCsv = File(tempDir, "vm_scan.csv")
            var finishGate = CompletableDeferred<UdsDidScanResult>()
            val s6Car = Car(
                id = "car-s6",
                customerId = "c",
                name = "S6",
                family = EcuPlatform.MED17,
                revisions = emptyList(),
                createdAt = "2026-01-01T00:00:00Z",
            )
            val baseFake = FakeLoggerGateway(initialCar = s6Car).apply {
                pcanAvailable = true
                didScanHandler = { _, _, _, onProgress ->
                    onProgress(UdsDidScanProgress(scannedCount = 512, totalCount = 65536, foundCount = 19, currentDid = 0x01FF))
                    finishGate.await()
                }
            }
            val dispatcher = StandardTestDispatcher(testScheduler)
            val koinApp = MxTKoin.createApplication(
                listOf(
                    fakeMxTModule(
                        dispatchers = TestDispatcherProvider(dispatcher),
                        loggerGateway = baseFake,
                    )
                )
            )
            val ctx = CarContext.forCar(s6Car)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "vm-did-scan")
            val vm = scope.get<LoggerViewModel> { parametersOf(ctx) }
            try {
                vm.bindContext(EcuPlatform.MED17, null)
                advanceUntilIdle()

                vm.scanDidsToCsv(outCsv)
                assertTrue(vm.uiState.value.isScanningDids)
                // Concurrent probeEcu while scanning must be ignored
                vm.probeEcu()
                advanceUntilIdle()
                assertTrue(baseFake.probeCalls.isEmpty(), "probeEcu must not run while DID scan holds CAN adapter")
                assertEquals(512, vm.uiState.value.didScanProgress?.scannedCount)
                assertEquals(19, vm.uiState.value.didScanProgress?.foundCount)

                // Cancel scan -> resets isScanningDids and publishes cancelled result
                vm.cancelDidScan()
                advanceUntilIdle()
                assertFalse(vm.uiState.value.isScanningDids)
                assertNull(vm.uiState.value.didScanProgress)
                assertEquals(true, vm.uiState.value.didScanResult?.cancelled)
                assertEquals("UDS 0x22 DID scan cancelled.", vm.uiState.value.didScanResult?.summary)
                assertEquals(1, baseFake.didScanCalls.size)
                assertEquals(outCsv, baseFake.didScanCalls[0].third)
                assertEquals(0x7E0, baseFake.didScanCalls[0].second.canTxId)

                // Cancel scan before streaming starts (even if outCsv pre-existed on disk!) must NOT claim partial snapshot
                outCsv.writeText("stale-previous-scan", Charsets.UTF_8)
                var preStreamGate = CompletableDeferred<UdsDidScanResult>()
                baseFake.didScanHandler = { _, _, _, _ -> preStreamGate.await() }
                vm.scanDidsToCsv(outCsv)
                advanceUntilIdle()
                vm.cancelDidScan()
                advanceUntilIdle()
                assertEquals(true, vm.uiState.value.didScanResult?.cancelled)
                assertNull(
                    vm.uiState.value.didScanResult?.outputFile,
                    "Cancelling before onProgress/streaming starts must not claim pre-existing stale file as a partial snapshot",
                )
                outCsv.delete()

                // Run a full scan to completion
                finishGate = CompletableDeferred()
                baseFake.didScanHandler = { _, _, _, onProgress ->
                    onProgress(UdsDidScanProgress(scannedCount = 512, totalCount = 65536, foundCount = 19, currentDid = 0x01FF))
                    finishGate.await()
                }
                vm.scanDidsToCsv(outCsv)
                advanceUntilIdle()
                finishGate.complete(
                    UdsDidScanResult(
                        success = true,
                        summary = "Saved 963 supported UDS 0x22 DIDs to vm_scan.csv",
                        foundCount = 963,
                        scannedCount = 65536,
                        outputFile = outCsv,
                    )
                )
                advanceUntilIdle()
                assertFalse(vm.uiState.value.isScanningDids)
                assertEquals(true, vm.uiState.value.didScanResult?.success)
                assertEquals(963, vm.uiState.value.didScanResult?.foundCount)
                assertEquals(outCsv, vm.uiState.value.didScanResult?.outputFile)
            } finally {
                vm.close()
                scope.close()
                koinApp.close()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `StandardUdsDids decodes 4G0906014D tanslin 0x149E and sump oil temp toel_w 0x11BD and defaults V8 bank-2 channels`() {
        val iat = StandardUdsDids.BY_DID[0x149E]
        assertNotNull(iat, "0x149E tanslin must be defined in StandardUdsDids")
        assertEquals("tanslin", iat!!.name)
        assertEquals("C", iat.unit)
        assertEquals(1, iat.dataLength)
        assertTrue(iat.defaultSelected, "tanslin must be defaultSelected on MED17")
        assertFalse(iat.supportsObdMode01)
        // Verified raw 0x66 (102) from 4G0906014D scan -> 102 * 0.75 - 48.0 = 28.50 C
        assertEquals(28.5, iat.decode(byteArrayOf(0x66)), 1e-6)
        assertEquals(-48.0, iat.decode(byteArrayOf(0x00)), 1e-6)

        val oil = StandardUdsDids.BY_DID[0x11BD]
        assertNotNull(oil, "0x11BD toel_w must be defined in StandardUdsDids")
        assertEquals("toel_w", oil!!.name)
        assertEquals("C", oil.unit)
        assertEquals(2, oil.dataLength)
        assertTrue(oil.defaultSelected, "toel_w must be defaultSelected on MED17")
        assertFalse(oil.supportsObdMode01)
        // Verified raw 0x0C11 (3089) from 4G0906014D scan -> 3089 * 0.1 - 273.14 = 35.76 C
        assertEquals(35.76, oil.decode(byteArrayOf(0x0C, 0x11)), 1e-6)
        // Sub-zero sump oil temp: raw 0x0A15 (2581) -> 258.1 - 273.14 = -15.04 C
        assertEquals(-15.04, oil.decode(byteArrayOf(0x0A, 0x15)), 1e-6)

        for (v8Name in listOf("psr2_w", "pvd2_w", "prist2_w", "tavso_w", "tavso2_w")) {
            val spec = StandardUdsDids.BY_NAME[v8Name]
            assertNotNull(spec, "$v8Name must exist in StandardUdsDids")
            assertTrue(spec!!.defaultSelected, "$v8Name must be defaultSelected so V8 ECUs log both banks automatically")
        }
    }

    @Test
    fun `Standard UDS 0x22 isolates 10-byte 0xF470 and batches 0xF4xx and VAG 0x1xxx pools independently with per-chunk fallback`() = runBlocking {
        val payloads = mapOf(
            0xF40C to byteArrayOf(0x0A, 0x66), // nmot_w: 2662 / 4 = 665.5 rpm
            0xF40B to byteArrayOf(26), // pvdks_w: 26 * 10 = 260.0 mbar
            0xF470 to byteArrayOf(0x12, 0x00, 0x00, 0x0C, 0x75, 0x00, 0x00, 0x0C, 0x7E, 0x00), // pvdks_ext_w: 0x0C75 * 0.3125 = 996.5625 mbar
            0xF433 to byteArrayOf(100), // pus_w: 100 * 10 = 1000.0 mbar
            0xF411 to byteArrayOf(0x1E), // wdkba: 30 * 100 / 255 = 11.76470588 %
            0x11F1 to byteArrayOf(0x27, 0xBC.toByte()), // pvds_w: 10172 * 0.078125 = 794.6875 mbar
            0x11EE to byteArrayOf(0x32, 0x4C), // pvdg1_w: 12876 * 0.078125 = 1005.9375 mbar
            0x15BE to byteArrayOf(0x31, 0xFB.toByte()), // pvd2_w: 12795 * 0.078125 = 999.609375 mbar
            0x139C to byteArrayOf(0x4B, 0x1E), // tavso_w: 19230 * 0.0234375 - 273.15 = 177.553125 C
            0x139D to byteArrayOf(0x4B, 0x46), // tavso2_w: 19270 * 0.0234375 - 273.15 = 178.490625 C
            0x15A0 to byteArrayOf(0x16, 0x71), // prist2_w: 5745 * 0.0005 = 2.8725 MPa
        )

        val udsReadHistory = java.util.concurrent.CopyOnWriteArrayList<List<Int>>()

        val med17Transport = object : CanTransport {
            private val rxQueue = ArrayDeque<CanFrame>()
            private var pendingMultiFrame: ByteArray? = null

            override suspend fun open(config: CanConfig) {}

            override suspend fun sendFrame(id: Int, data: ByteArray) {
                if (id != 0x7E0 || data.isEmpty()) return
                val pci = (data[0].toInt() and 0xF0) ushr 4
                if (pci == 0x3) {
                    val full = pendingMultiFrame ?: return
                    pendingMultiFrame = null
                    var offset = 6
                    var seq = 1
                    while (offset < full.size) {
                        val cf = ByteArray(8)
                        cf[0] = (0x20 or (seq and 0x0F)).toByte()
                        val chunk = minOf(7, full.size - offset)
                        full.copyInto(cf, 1, offset, offset + chunk)
                        rxQueue.addLast(CanFrame(0x7E8, cf))
                        offset += chunk
                        seq = (seq + 1) and 0x0F
                    }
                    return
                }
                // Simulate an ECU that only accepts Single-Frame UDS 0x22 requests (<= 3 DIDs)
                if (pci != 0x0) return
                val len = data[0].toInt() and 0x0F
                if (len <= 0 || 1 + len > data.size) return
                val req = data.copyOfRange(1, 1 + len)
                val reply = when (req[0].toInt() and 0xFF) {
                    0x10 -> byteArrayOf(0x50, req.getOrElse(1) { 0x01 })
                    0x22 -> {
                        val count = (req.size - 1) / 2
                        val dids = (0 until count).map { i ->
                            ((req[1 + i * 2].toInt() and 0xFF) shl 8) or (req[2 + i * 2].toInt() and 0xFF)
                        }
                        udsReadHistory.add(dids)
                        val hasObd = dids.any { (it and 0xFF00) == 0xF400 }
                        val hasVag = dids.any { it in 0x0800..0xEFFF }
                        // 1. 10-byte 0xF470 rejects multi-DID 0x22; 2. Cross-handler (0xF4xx + 0x1xxx) rejects multi-DID 0x22;
                        // 3. 0x15A0 drops/corrupts its multi-frame CF (IsoTpException) so ONLY its chunk [0x139C, 0x139D, 0x15A0]
                        //    splits to 1-DID single-frame reads without aborting the logging session!
                        if (count > 1 && 0x15A0 in dids) {
                            // Emit First Frame (13 bytes) followed by out-of-sequence CF2 (0x22 instead of 0x21) -> IsoTpException!
                            rxQueue.addLast(CanFrame(0x7E8, byteArrayOf(0x10, 0x0D, 0x62, 0x13, 0x9C.toByte(), 0x4B, 0x1E, 0x13)))
                            rxQueue.addLast(CanFrame(0x7E8, byteArrayOf(0x22, 0x9D.toByte(), 0x4B, 0x46, 0x15, 0xA0.toByte(), 0x16, 0x71)))
                            return
                        }
                        if (count > 1 && (0xF470 in dids || (hasObd && hasVag))) {
                            byteArrayOf(0x7F, 0x22, 0x31)
                        } else {
                            val out = ArrayList<Byte>()
                            out.add(0x62)
                            var ok = true
                            for (d in dids) {
                                val p = payloads[d]
                                if (p == null) {
                                    ok = false
                                    break
                                }
                                out.add((d ushr 8).toByte())
                                out.add((d and 0xFF).toByte())
                                for (b in p) out.add(b)
                            }
                            if (!ok) byteArrayOf(0x7F, 0x22, 0x31) else out.toByteArray()
                        }
                    }
                    else -> byteArrayOf(0x7F, req[0], 0x11)
                }
                if (reply.size <= 7) {
                    val sf = ByteArray(8)
                    sf[0] = reply.size.toByte()
                    reply.copyInto(sf, 1)
                    rxQueue.addLast(CanFrame(0x7E8, sf))
                } else {
                    val ff = ByteArray(8)
                    ff[0] = (0x10 or ((reply.size ushr 8) and 0x0F)).toByte()
                    ff[1] = (reply.size and 0xFF).toByte()
                    reply.copyInto(ff, 2, 0, 6)
                    pendingMultiFrame = reply
                    rxQueue.addLast(CanFrame(0x7E8, ff))
                }
            }

            override suspend fun receiveFrame(timeout: Long): CanFrame? =
                if (rxQueue.isNotEmpty()) rxQueue.removeFirst() else null

            override fun close() {}
        }

        val logger = UdsNativeLogger(med17Transport, littleEndian = true)
        val selected = listOf(
            "nmot_w", "pvdks_w", "pvdks_ext_w", "pus_w", "wdkba",
            "pvds_w", "pvdg1_w", "pvd2_w", "tavso_w", "tavso2_w", "prist2_w",
        )
        logger.connect(
            LoggerConfig(
                loggerMode = LoggerMode.NATIVE_UDS,
                udsLoggingMethod = UdsLoggingMethod.STANDARD_DID,
                selectedVariableNames = selected,
                samplesPerSecond = 50,
            ),
        )
        logger.startLogging()
        delay(220)
        logger.stopLogging()

        val samples = logger.session.value!!.samples.toList()
        assertTrue(samples.size >= 2, "Expected >= 2 polled samples, got ${samples.size}")
        val last = samples.last()
        assertEquals(665.5, last.values[1], 1e-4)
        assertEquals(260.0, last.values[2], 1e-4)
        assertEquals(996.5625, last.values[3], 1e-4)
        assertEquals(1000.0, last.values[4], 1e-4)
        assertEquals(11.7647, last.values[5], 1e-3)
        assertEquals(794.6875, last.values[6], 1e-4)
        assertEquals(1005.9375, last.values[7], 1e-4)
        assertEquals(999.609375, last.values[8], 1e-4)
        assertEquals(177.553125, last.values[9], 1e-4)
        assertEquals(178.490625, last.values[10], 1e-4)
        assertEquals(2.8725, last.values[11], 1e-4)

        val snapshot = udsReadHistory.toList()
        // Both OBD short pool [0xF40C, 0xF40B, 0xF433] and VAG RdSg short pool [0x11F1, 0x11EE, 0x15BE] must stay 3-DID batched
        // across probe + >= 2 poll ticks even after [0x139C, 0x139D, 0x15A0] split to single-DID reads and 0xF470 ran isolated!
        assertTrue(
            snapshot.count { it == listOf(0xF40C, 0xF40B, 0xF433) } >= 3,
            "Short 0xF4xx pool must remain 3-DID batched across probe + poll ticks despite 10-byte 0xF470: $snapshot",
        )
        assertTrue(
            snapshot.count { it == listOf(0x11F1, 0x11EE, 0x15BE) } >= 3,
            "VAG 0x1xxx RdSg pool must remain 3-DID batched across probe + poll ticks despite sibling chunk split: $snapshot",
        )
        assertEquals(
            1,
            snapshot.count { it == listOf(0x139C, 0x139D, 0x15A0) },
            "Failing chunk [0x139C, 0x139D, 0x15A0] must be split permanently after 1 rejection: $snapshot",
        )
        assertTrue(
            snapshot.none { it.size > 1 && 0xF470 in it },
            "10-byte multi-frame 0xF470 must never be mixed into a multi-DID request: $snapshot",
        )
        logger.disconnect()
    }
}
