package data.logger

import data.logger.kwp2000.Kwp2000NativeLogger
import data.logger.protocol.FakeSerialPortProvider
import data.logger.protocol.FakeSerialPortWrapper
import data.logger.protocol.SerialPortInfo
import data.logger.protocol.SerialPortProvider
import data.logger.protocol.SerialPortWrapper
import data.logger.uds.CanAdapterType
import data.logger.uds.FakeCanTransport
import data.logger.uds.SlcanTransport
import data.logger.uds.StandardUdsDids
import data.logger.uds.UdsNativeLogger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class LoggerHardeningTddTest {

    // ── 1. StandardUdsDids: Bosch rl_w must map to 0xF443 (Absolute Load), not 0xF404 ──

    @Test
    fun `StandardUdsDids maps rl_w to 2-byte Absolute Load 0xF443 and adds extended boost 0xF470`() {
        val rlSpec = StandardUdsDids.BY_NAME["rl_w"]
        assertNotNull(rlSpec, "rl_w must exist in StandardUdsDids")
        assertEquals(0xF443, rlSpec!!.did, "Bosch rl_w must map to SAE Absolute Load 0xF443 (>100% turbo load), not 100%-capped 0xF404")
        assertEquals(2, rlSpec.dataLength)
        assertTrue(rlSpec.defaultSelected, "rl_w (0xF443) must be selected by default")
        // Verify >100% turbocharged relative cylinder charge: 0x0231 = 561 -> 561 * 100 / 255 = 220.0%
        assertEquals(220.0, rlSpec.decode(byteArrayOf(0x02, 0x31)), 0.01)

        val calcLoad = StandardUdsDids.BY_DID[0xF404]
        assertNotNull(calcLoad, "0xF404 Calculated Load should still be available as a non-rl_w channel")
        assertNotEquals("rl_w", calcLoad!!.name, "0xF404 Calculated Load (0-100% cap) must not masquerade as Bosch rl_w")
        assertFalse(calcLoad.defaultSelected, "0xF404 should not be default-selected alongside 0xF443 rl_w")

        // Extended boost pressure PID 0xF470 (SAE J1979 PID 0x70, bytes D-E * 0.3125 mbar) overcomes 2550 mbar 0xF40B ceiling
        val extBoost = StandardUdsDids.BY_DID[0xF470]
        assertNotNull(extBoost, "SAE J1979 extended boost PID 0xF470 must be cataloged for >2550 mbar tuned MED17")
        assertEquals(10, extBoost!!.dataLength)
        // Byte A = 0x03 (Commanded A + Sensor A supported), Bytes B-C = target, Bytes D-E = 0x2800 (10240 * 0.3125 = 3200.0 mbar)
        val payload = byteArrayOf(0x03, 0x28, 0x00, 0x28, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        assertEquals(3200.0, extBoost.decode(payload), 0.01)
    }

    @Test
    fun `UdsNativeLogger drops 0xF470 extended boost when Byte A sensor-A support bit is clear`() = runBlocking {
        val fake = FakeCanTransport()
        val logger = UdsNativeLogger(fake, littleEndian = true)

        fun queueSf(payload: ByteArray) {
            val frame = ByteArray(8)
            frame[0] = payload.size.toByte()
            payload.copyInto(frame, 1)
            fake.queueResponse(0x7E8, *frame)
        }
        fun queueMf(payload: ByteArray) {
            val ff = ByteArray(8)
            ff[0] = (0x10 or ((payload.size shr 8) and 0x0F)).toByte()
            ff[1] = (payload.size and 0xFF).toByte()
            payload.copyInto(ff, 2, 0, minOf(6, payload.size))
            fake.queueResponse(0x7E8, *ff)
            var off = 6
            var seq = 1
            while (off < payload.size) {
                val cf = ByteArray(8)
                cf[0] = (0x20 or (seq and 0x0F)).toByte()
                val n = minOf(7, payload.size - off)
                payload.copyInto(cf, 1, off, off + n)
                fake.queueResponse(0x7E8, *cf)
                off += n
                seq = (seq + 1) and 0x0F
            }
        }

        logger.connect(
            LoggerConfig(
                loggerMode = LoggerMode.NATIVE_UDS,
                udsLoggingMethod = UdsLoggingMethod.STANDARD_DID,
                selectedVariableNames = listOf("nmot_w", "pvdks_ext_w"),
                samplesPerSecond = 50,
            )
        )
        assertEquals(listOf("nmot_w", "pvdks_ext_w"), logger.variables.value.map { it.name })

        // Session start
        queueSf(byteArrayOf(0x50, 0x03))
        // Probe nmot_w (0xF40C) -> OK
        queueSf(byteArrayOf(0x62, 0xF4.toByte(), 0x0C, 0x0F, 0xA0.toByte()))
        // Probe pvdks_ext_w (0xF470) -> 10 bytes, but Byte A = 0x01 (bit 1 Sensor A NOT supported!)
        queueMf(byteArrayOf(0x62, 0xF4.toByte(), 0x70, 0x01, 0x28, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        // Poll 1: nmot_w only
        queueSf(byteArrayOf(0x62, 0xF4.toByte(), 0x0C, 0x2E, 0xE0.toByte()))

        logger.startLogging()
        delay(200)

        assertEquals(
            listOf("nmot_w"),
            logger.variables.value.map { it.name },
            "0xF470 must be dropped during probing when Byte A bit 1 (Sensor A supported) is 0"
        )
        logger.disconnect()
    }

    // ── 2. KWP2000 native logger: negotiate baud rate in StartDiagnosticSession before switching UART ──

    private fun encodeHm0Frame(data: ByteArray): ByteArray {
        val frame = ByteArray(data.size + 2)
        frame[0] = data.size.toByte()
        data.copyInto(frame, 1)
        var checksum = 0
        for (i in 0 until frame.size - 1) {
            checksum = (checksum + (frame[i].toInt() and 0xFF)) and 0xFF
        }
        frame[frame.size - 1] = checksum.toByte()
        return frame
    }

    private class RecordingBaudSerialPort(
        override val portName: String = "KWP_BAUD_TEST"
    ) : SerialPortWrapper {
        private var _isOpen = false
        override val isOpen: Boolean get() = _isOpen
        override var baudRate: Int = 9600
            set(value) {
                baudHistory.add(value)
                field = value
            }
        override var dataBits: Int = 8
        override var stopBits: Int = 1
        override var parity: Int = 0

        // The logger's polling thread adds to these while the test reads them.
        val baudHistory = CopyOnWriteArrayList<Int>()
        val writesAtBaud = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        private val rxQueue = ArrayDeque<Byte>()

        fun queueBytes(bytes: ByteArray) = bytes.forEach { rxQueue.addLast(it) }
        fun queue(vararg bytes: Byte) = bytes.forEach { rxQueue.addLast(it) }

        override fun open(): Boolean {
            _isOpen = true
            return true
        }

        override fun close() {
            _isOpen = false
        }

        override fun read(buffer: ByteArray, timeout: Long): Int {
            var n = 0
            while (n < buffer.size && rxQueue.isNotEmpty()) {
                buffer[n++] = rxQueue.removeFirst()
            }
            return n
        }

        override fun write(data: ByteArray): Int {
            writesAtBaud.add(baudRate to data.copyOf())
            return data.size
        }

        override fun setBreak() {}
        override fun clearBreak() {}
    }

    private fun createEcuFile(logSpeed: Int): File =
        File.createTempFile("kwp_baud_", ".ecu").apply {
            writeText(
                """
                [Version]
                Version = 1.10
                [Communication]
                Connect = SLOW-0x01
                Communicate = HM0
                LogSpeed = $logSpeed
                [Measurements]
                rpm_w, {RPM}, 0x380000, 2, 0xFFFF, {RPM}, 0, 0, 0.25, 0, {Engine speed}
                """.trimIndent()
            )
            deleteOnExit()
        }

    @Test
    fun `Kwp2000NativeLogger negotiates Bosch baud code in StartDiagnosticSession at 10400 before switching host UART`() = runBlocking {
        val port = RecordingBaudSerialPort("KWP_NEG")
        val provider = object : SerialPortProvider {
            override fun listPorts(): List<SerialPortInfo> = listOf(SerialPortInfo(port.portName, port.portName))
            override fun getPort(name: String): SerialPortWrapper = port
        }
        val logger = Kwp2000NativeLogger(provider)
        val ecuFile = createEcuFile(logSpeed = 56000)

        logger.connect(
            LoggerConfig(
                loggerMode = LoggerMode.NATIVE_KWP2000,
                ecuFile = ecuFile.absolutePath,
                comPort = port.portName,
                selectedVariableNames = listOf("rpm_w")
            )
        )

        // 1. Slow init response
        port.queue(0x55.toByte(), 0x86.toByte(), 0xA8.toByte(), 0x57.toByte(), 0xFE.toByte())
        // 2. Expected StartDiagnosticSession with Bosch 56000 baud code 0x63: [0x10, 0x89, 0x63]
        val expectedSessionReq = byteArrayOf(0x10, 0x89.toByte(), 0x63)
        port.queueBytes(encodeHm0Frame(expectedSessionReq)) // K-line echo
        port.queueBytes(encodeHm0Frame(byteArrayOf(0x50, 0x89.toByte()))) // positive response at 10400
        // 3. Define variables (0xB7) at 56000 baud
        val defineReq = byteArrayOf(0xB7.toByte(), 0x03, 0xF0.toByte(), 0x38, 0x00, 0x00, 0x02)
        port.queueBytes(encodeHm0Frame(defineReq))
        port.queueBytes(encodeHm0Frame(byteArrayOf(0xF7.toByte(), 0xF0.toByte())))
        // 4. Poll (0xB8) at 56000 baud -> RPM = 4000 * 0.25 = 1000
        val pollReq = byteArrayOf(0xB8.toByte(), 0xF0.toByte())
        port.queueBytes(encodeHm0Frame(pollReq))
        port.queueBytes(encodeHm0Frame(byteArrayOf(0xF8.toByte(), 0xF0.toByte(), 0x0F, 0xA0.toByte())))

        val expectedDefineFrame = encodeHm0Frame(defineReq)
        logger.startLogging()
        // The define frame is the later of the two checked below; without it the assertions say what was sent instead.
        withTimeoutOrNull(5_000) { while (port.writesAtBaud.none { (_, bytes) -> bytes.contentEquals(expectedDefineFrame) }) delay(10) }

        val expectedSessionFrame = encodeHm0Frame(expectedSessionReq)
        val sessionWrite = port.writesAtBaud.firstOrNull { (_, bytes) -> bytes.contentEquals(expectedSessionFrame) }
        assertNotNull(
            sessionWrite,
            "Expected 3-byte StartDiagnosticSession [0x10, 0x89, 0x63] for 56000 baud; actual writes: " +
                port.writesAtBaud.joinToString { (b, d) -> "$b:${d.joinToString("") { "%02X".format(it) }}" }
        )
        assertEquals(10400, sessionWrite!!.first, "StartDiagnosticSession with baud code must be sent at 10400 baud")

        val defineWrite = port.writesAtBaud.firstOrNull { (_, bytes) -> bytes.contentEquals(expectedDefineFrame) }
        assertNotNull(defineWrite, "Expected 0xB7 DefineVariables after session start")
        assertEquals(56000, defineWrite!!.first, "0xB7 DefineVariables must be sent AFTER switching host UART to 56000 baud")

        logger.disconnect()
    }

    @Test
    fun `Kwp2000NativeLogger rejects unencodable baud rate without desynchronizing host UART`() = runBlocking {
        val port = RecordingBaudSerialPort("KWP_BAD_BAUD")
        val provider = object : SerialPortProvider {
            override fun listPorts(): List<SerialPortInfo> = listOf(SerialPortInfo(port.portName, port.portName))
            override fun getPort(name: String): SerialPortWrapper = port
        }
        val logger = Kwp2000NativeLogger(provider)
        val ecuFile = createEcuFile(logSpeed = 10400)

        logger.connect(
            LoggerConfig(
                loggerMode = LoggerMode.NATIVE_KWP2000,
                ecuFile = ecuFile.absolutePath,
                comPort = port.portName,
                overrideBaudRate = true,
                baudRate = 115200, // Not a valid Bosch ME7 KWP2000 baud rate
                selectedVariableNames = listOf("rpm_w")
            )
        )

        // Slow init responses + positive 2-byte session response (which unfixed code sends before blindly switching UART to 115200)
        port.queue(0x55.toByte(), 0x86.toByte(), 0xA8.toByte(), 0x57.toByte(), 0xFE.toByte())
        port.queueBytes(encodeHm0Frame(byteArrayOf(0x10, 0x89.toByte())))
        port.queueBytes(encodeHm0Frame(byteArrayOf(0x50, 0x89.toByte())))

        logger.startLogging()
        delay(200)

        assertEquals(LoggerStatus.ERROR, logger.status.value, "Unencodable baud rate 115200 must fail instead of desyncing ECU/host UART")
        assertFalse(115200 in port.baudHistory, "Host UART must never switch to an unnegotiated baud rate")
        logger.disconnect()
    }

    // ── 3. ISO-TP Flow Control STmin over SLCAN must be non-zero ──

    @Test
    fun `UdsNativeLogger over SlcanTransport sends non-zero ISO-TP Flow Control STmin to prevent UART overrun`() = runBlocking {
        val fakePort = FakeSerialPortWrapper("SLCAN_STMIN")
        val provider = FakeSerialPortProvider(mapOf("SLCAN_STMIN" to fakePort))
        val slcan = SlcanTransport(provider)
        val logger = UdsNativeLogger(slcan, littleEndian = true)

        fun slcanFrame(id: Int, payload: ByteArray): ByteArray {
            val padded = ByteArray(8)
            payload.copyInto(padded, 0, 0, minOf(8, payload.size))
            val hex = padded.joinToString("") { String.format(java.util.Locale.ROOT, "%02X", it.toInt() and 0xFF) }
            val line = String.format(java.util.Locale.ROOT, "t%03X8%s\r", id, hex)
            return line.toByteArray(Charsets.US_ASCII)
        }

        // 1. Extended session positive response: 0x50 0x03
        fakePort.queueResponseBytes(slcanFrame(0x7E8, byteArrayOf(0x02, 0x50, 0x03)))
        // 2. Multi-frame 0xF187 Spare Part Number ("8S0907404E ") = 3 + 11 = 14 bytes
        val pnPayload = byteArrayOf(0x62, 0xF1.toByte(), 0x87.toByte()) + "8S0907404E ".toByteArray()
        // First Frame (len = 14 = 0x00E)
        val ff = byteArrayOf(0x10, 0x0E) + pnPayload.copyOfRange(0, 6)
        // CF1
        val cf1 = byteArrayOf(0x21) + pnPayload.copyOfRange(6, 13)
        // CF2
        val cf2 = byteArrayOf(0x22, pnPayload[13])
        fakePort.queueResponseBytes(slcanFrame(0x7E8, ff))
        fakePort.queueResponseBytes(slcanFrame(0x7E8, cf1))
        fakePort.queueResponseBytes(slcanFrame(0x7E8, cf2))
        // 3. Remaining probe DIDs: NRC 0x31 so probe finishes quickly
        repeat(4) {
            fakePort.queueResponseBytes(slcanFrame(0x7E8, byteArrayOf(0x03, 0x7F, 0x22, 0x31)))
        }
        // 4. Mode 01 fallback for RPM: unsupported
        fakePort.queueResponseBytes(slcanFrame(0x7E8, byteArrayOf(0x03, 0x7F, 0x01, 0x11)))
        // 5. Stop session 0x10 0x01
        fakePort.queueResponseBytes(slcanFrame(0x7E8, byteArrayOf(0x02, 0x50, 0x01)))

        val res = logger.probeEcu(
            LoggerConfig(
                loggerMode = LoggerMode.NATIVE_UDS,
                canAdapterType = CanAdapterType.SLCAN,
                comPort = "SLCAN_STMIN"
            )
        )
        assertTrue(res.success, "Expected successful SLCAN probe: ${res.summary}")
        assertEquals("8S0907404E", res.partNumber)

        val asciiTx = String(fakePort.transmitted.toByteArray(), Charsets.US_ASCII)
        val frames = asciiTx.split('\r').filter { it.startsWith("t7E08") }
        val fcFrame = frames.firstOrNull { it.substring(5, 7).equals("30", ignoreCase = true) }
        assertNotNull(fcFrame, "Expected ISO-TP Flow Control frame (PCI 0x30) in SLCAN TX: $frames")
        val stMinByte = fcFrame!!.substring(9, 11).toInt(16)
        assertTrue(
            stMinByte in 1..20,
            "ISO-TP Flow Control STmin over 115200-baud SLCAN must be non-zero (1..20 ms) to prevent UART overrun, got $stMinByte ms ($fcFrame)"
        )
    }

    // ── 4. Me7LoggerProcess: European CSV locale parsing & no orphan child process on restart ──

    @Test
    fun `Me7LoggerProcess parseLogFile parses European semicolon CSV with comma decimals`() {
        val euCsv = """
            ; ME7Logger v1.20
            TimeStamp; nmot_w; rl_w; pvdks_w; fr_w; zwist
              sec.ms ; 1/min ; %   ; mbar   ; -   ; deg
            "TIME";"EngineSpeed";"EngineLoad";"BoostPressure";"LambdaCtrl";"IgnTiming"
              0,000; 2400; 35,2; 1013,5; 1,000; 12,5
              0,050; 2450; 36,1; 1025,0; 0,998; 12,0
        """.trimIndent()
        val tmpFile = File.createTempFile("eu_me7_log_", ".csv").apply {
            writeText(euCsv)
            deleteOnExit()
        }

        val logger = Me7LoggerProcess()
        val session = logger.parseLogFile(tmpFile)

        assertEquals(6, session.variables.size, "Expected 6 semicolon-delimited columns, got ${session.variables.map { it.name }}")
        assertEquals("nmot_w", session.variables[1].name)
        assertEquals("EngineLoad", session.variables[2].alias)
        assertEquals(2, session.sampleCount, "Expected 2 data rows parsed from semicolon-delimited CSV")
        assertEquals(0.050, session.samples[1].timestamp, 1e-4)
        assertEquals(2450.0, session.samples[1].values[1], 1e-3)
        assertEquals(36.1, session.samples[1].values[2], 1e-3)
        assertEquals(1025.0, session.samples[1].values[3], 1e-3)
        assertEquals(0.998, session.samples[1].values[4], 1e-4)
        assertEquals(12.0, session.samples[1].values[5], 1e-3)
    }

    @Test
    fun `Me7LoggerProcess startLogging twice destroys prior child process without leaking an orphan`() = runBlocking {
        if (!File("/bin/sh").exists()) return@runBlocking

        val pidFile = File.createTempFile("me7_orphan_pids_", ".txt").apply {
            delete()
            deleteOnExit()
        }
        val script = File.createTempFile("fake_me7logger_", ".sh").apply {
            writeText(
                """
                #!/bin/sh
                echo "${'$'}${'$'}" >> "${pidFile.absolutePath}"
                exec sleep 30
                """.trimIndent()
            )
            setExecutable(true)
            deleteOnExit()
        }
        val dummyEcu = File.createTempFile("dummy_", ".ecu").apply { writeText("; ecu\n"); deleteOnExit() }
        val dummyCfg = File.createTempFile("dummy_", ".cfg").apply { writeText("; cfg\n"); deleteOnExit() }

        val logger = Me7LoggerProcess()
        val recordedPids = mutableListOf<Long>()
        try {
            logger.connect(
                LoggerConfig(
                    me7loggerPath = script.absolutePath,
                    ecuFile = dummyEcu.absolutePath,
                    cfgFile = dummyCfg.absolutePath
                )
            )
            assertEquals(LoggerStatus.CONNECTED, logger.status.value)

            // First startLogging
            logger.startLogging()
            val deadline1 = System.currentTimeMillis() + 3000
            while ((!pidFile.exists() || pidFile.readLines().isEmpty()) && System.currentTimeMillis() < deadline1) {
                delay(25)
            }
            val pid1 = pidFile.readLines().first().trim().toLong()
            recordedPids += pid1
            assertTrue(ProcessHandle.of(pid1).map { it.isAlive }.orElse(false), "First process ($pid1) should be running")

            // Second startLogging WITHOUT calling stopLogging first
            logger.startLogging()
            val deadline2 = System.currentTimeMillis() + 3000
            while (pidFile.readLines().size < 2 && System.currentTimeMillis() < deadline2) {
                delay(25)
            }
            val pid2 = pidFile.readLines()[1].trim().toLong()
            recordedPids += pid2
            // Give OS a brief window to reap the killed first process
            val reapDeadline = System.currentTimeMillis() + 1000
            while (ProcessHandle.of(pid1).map { it.isAlive }.orElse(false) && System.currentTimeMillis() < reapDeadline) {
                delay(25)
            }

            assertFalse(
                ProcessHandle.of(pid1).map { it.isAlive }.orElse(false),
                "Second startLogging() must destroy prior child process ($pid1) instead of leaving it orphaned"
            )
            assertTrue(
                ProcessHandle.of(pid2).map { it.isAlive }.orElse(false),
                "Second child process ($pid2) should be running"
            )

            logger.stopLogging()
            val stopDeadline = System.currentTimeMillis() + 1000
            while (ProcessHandle.of(pid2).map { it.isAlive }.orElse(false) && System.currentTimeMillis() < stopDeadline) {
                delay(25)
            }
            assertFalse(ProcessHandle.of(pid2).map { it.isAlive }.orElse(false), "stopLogging() must terminate second process ($pid2)")
        } finally {
            logger.disconnect()
            for (pid in recordedPids) {
                ProcessHandle.of(pid).ifPresent { if (it.isAlive) it.destroyForcibly() }
            }
        }
    }
}
