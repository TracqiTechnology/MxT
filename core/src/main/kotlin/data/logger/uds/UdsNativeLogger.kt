package data.logger.uds

import data.logger.*
import data.logger.kwp2000.Kwp2000NativeLogger
import data.logger.protocol.NegativeResponseCode
import data.logger.protocol.ProtocolConstants
import data.parser.a2l.EcuEntry
import data.parser.ecu.CfgFile
import data.parser.ecu.CfgFileParser
import data.parser.ecu.EcuFile
import data.parser.ecu.EcuFileParser
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.util.Locale

/**
 * Native UDS logger — implements [LoggerManager] for CAN communication with MED17 ECUs
 * over PEAK PCAN-USB (Windows/macOS/Linux) or SLCAN adapters.
 *
 * Supports two logging strategies:
 * 1. [UdsLoggingMethod.STANDARD_DID]: Zero-config ISO 14229-1 UDS `0x22 0xF4xx` (batched multi-DID
 *    with automatic single-DID and SAE J1979 Mode `0x01` fallback) — works on any stock or tuned
 *    MED17 without an `.ecu` file or security unlock.
 * 2. [UdsLoggingMethod.RAM_ADDRESS_2C]: High-rate RAM-address logging via UDS `0x2C 0x02`
 *    (`DynamicallyDefineDataIdentifier`) + `0x22` using a SW-matched `.ecu` file.
 *
 * Note: Bosch MED17 runs on Infineon TriCore (little-endian), so UI callers construct this with
 * `littleEndian = true`. Default stays `false` for existing unit-test backwards compatibility.
 */
class UdsNativeLogger(
    private val canTransport: CanTransport,
    private val littleEndian: Boolean = false
) : LoggerManager {

    private val _status = MutableStateFlow(LoggerStatus.DISCONNECTED)
    override val status: StateFlow<LoggerStatus> = _status.asStateFlow()

    private val _statusMessage = MutableStateFlow("")
    override val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _samples = MutableSharedFlow<LogSample>(extraBufferCapacity = 1000)
    override val samples: SharedFlow<LogSample> = _samples.asSharedFlow()

    private val _variables = MutableStateFlow<List<LogVariable>>(emptyList())
    override val variables: StateFlow<List<LogVariable>> = _variables.asStateFlow()

    private val _session = MutableStateFlow<LogSession?>(null)
    override val session: StateFlow<LogSession?> = _session.asStateFlow()

    private var isoTp: IsoTpTransport? = null
    private var udsSession: UdsSession? = null
    private var pollJob: Job? = null
    private var config: LoggerConfig? = null
    private var ecuFile: EcuFile? = null
    private var cfgFile: CfgFile? = null
    private var logEntries: List<EcuEntry> = emptyList()
    private var selectedStandardDids: List<StandardUdsDid> = emptyList()
    private var didGroups: List<Pair<Int, List<EcuEntry>>> = emptyList()
    private var pollScope: CoroutineScope? = null

    override suspend fun connect(config: LoggerConfig) {
        this.config = config
        _status.value = LoggerStatus.CONNECTING

        try {
            if (config.udsLoggingMethod == UdsLoggingMethod.STANDARD_DID) {
                ecuFile = null
                cfgFile = null
                logEntries = emptyList()
                val chosen = resolveStandardDids(config.selectedVariableNames)
                selectedStandardDids = chosen
                _variables.value = StandardUdsDids.toLogVariables(chosen)
                _status.value = LoggerStatus.CONNECTED
                _statusMessage.value = "Ready. ${chosen.size} standard UDS 0x22 channels selected (auto-probes ECU on start)."
                return
            }

            _statusMessage.value = "Parsing ECU definition..."
            val ecuFilePath = File(config.ecuFile)
            if (!ecuFilePath.exists()) {
                throw UdsException(".ecu file not found: ${config.ecuFile}")
            }
            ecuFile = EcuFileParser.parse(ecuFilePath)

            if (config.cfgFile.isNotEmpty()) {
                val cfgFilePath = File(config.cfgFile)
                if (cfgFilePath.exists()) {
                    cfgFile = CfgFileParser.parse(cfgFilePath)
                }
            }

            logEntries = resolveLogEntries()
            if (logEntries.isEmpty()) {
                throw UdsException("No valid log variables found")
            }

            val vars = logEntries.mapIndexed { i, entry ->
                LogVariable(
                    name = entry.name,
                    alias = entry.alias.ifEmpty { entry.name },
                    unit = entry.unit,
                    index = i + 1
                )
            }
            _variables.value = vars

            _status.value = LoggerStatus.CONNECTED
            _statusMessage.value = "Ready. ${logEntries.size} variables from ${ecuFilePath.name}"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Connect failed: ${e.message}"
        }
    }

    /**
     * Quick non-destructive hardware & ECU handshake ("Test Connection"):
     * opens the CAN adapter, reads ISO 14229 identification DIDs (`0xF187` Part Number,
     * `0xF189` SW Version, `0xF197` System Name, `0xF190` VIN), checks live RPM via UDS `0x22`
     * and OBD Mode `0x01`, then closes the CAN adapter cleanly.
     */
    suspend fun probeEcu(cfg: LoggerConfig): UdsProbeResult {
        val canConfig = buildCanConfig(cfg)
        var probeSession: UdsSession? = null
        return try {
            canTransport.open(canConfig)
            val isotp = IsoTpTransport(canTransport, canConfig.txId, canConfig.rxId, flowControlStMinMs())
            val session = UdsSession(isotp)
            probeSession = session

            // Try extended session first; if rejected, stay in default session (0x22 works in default too!)
            runCatching { session.startSession() }.onFailure { if (it is CancellationException) throw it }

            val partNo = StandardUdsDids.decodeAsciiTrimmed(session.readDidOrNull(StandardUdsDids.DID_SPARE_PART_NUMBER))
            val swVer = StandardUdsDids.decodeAsciiTrimmed(session.readDidOrNull(StandardUdsDids.DID_SW_VERSION))
            val sysName = StandardUdsDids.decodeAsciiTrimmed(session.readDidOrNull(StandardUdsDids.DID_SYSTEM_NAME))
            val vin = StandardUdsDids.decodeAsciiTrimmed(session.readDidOrNull(StandardUdsDids.DID_VIN))

            val rpmDidSpec = StandardUdsDids.BY_DID[0xF40C]!!
            val udsRpmPayload = session.readDidOrNull(rpmDidSpec.did)
            val udsOk = udsRpmPayload != null && udsRpmPayload.size >= rpmDidSpec.dataLength
            var liveRpm: Double? = if (udsOk) rpmDidSpec.decode(udsRpmPayload!!.copyOf(rpmDidSpec.dataLength)) else null

            var mode01Ok = false
            if (!udsOk) {
                val m01 = readObdMode01OrNull(session, rpmDidSpec)
                if (m01 != null) {
                    mode01Ok = true
                    liveRpm = m01
                }
            }

            runCatching { session.stopSession() }.onFailure { if (it is CancellationException) throw it }

            val anyResponse = partNo != null || swVer != null || sysName != null || vin != null || udsOk || mode01Ok
            val calId = if (anyResponse) readObdMode09CalIdOrNull(session) else null
            val cvns = if (anyResponse) readObdMode09Cvns(session) else emptyList()
            val flashStatusByte = if (anyResponse) readOptionalDidByteOrNull(session, StandardUdsDids.DID_FLASH_STATUS) else null

            if (!anyResponse) {
                UdsProbeResult(
                    success = false,
                    summary = "CAN adapter opened (${canConfig.bitrate / 1000} kbps, TX 0x${canConfig.txId.toString(16).uppercase(Locale.ROOT)} → RX 0x${canConfig.rxId.toString(16).uppercase(Locale.ROOT)}), but ECU did not respond. Check ignition ON, OBD cable wiring, and bitrate.",
                )
            } else {
                val idParts = listOfNotNull(partNo ?: calId, swVer?.let { "SW $it" }, sysName).joinToString(" · ")
                val proto = when {
                    udsOk -> "UDS 0x22 OK"
                    mode01Ok -> "OBD Mode 01 OK"
                    else -> "ECU replied (check ignition/engine)"
                }
                val rpmText = liveRpm?.let { " · RPM ${String.format(Locale.US, "%.0f", it)}" }.orEmpty()
                UdsProbeResult(
                    success = true,
                    summary = buildString {
                        append("Connected")
                        if (idParts.isNotEmpty()) append(": $idParts")
                        append(" · $proto$rpmText")
                    },
                    partNumber = partNo,
                    swVersion = swVer,
                    systemName = sysName,
                    vin = vin,
                    calId = calId,
                    cvns = cvns,
                    flashStatusByte = flashStatusByte,
                    liveRpm = liveRpm,
                    udsDidSupported = udsOk,
                    obdMode01Supported = mode01Ok,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            UdsProbeResult(
                success = false,
                summary = "CAN test failed: ${e.message ?: e::class.simpleName}",
            )
        } finally {
            runCatching { probeSession?.cancelKeepalive() }
            runCatching { canTransport.close() }
        }
    }

    /**
     * Non-destructive UDS Service `0x22` (`ReadDataByIdentifier`) discovery sweep across [didRange],
     * streaming every positively responding DID (`0x62`) and its raw hex + integer/ASCII interpretations
     * directly to [outputFile] for correlation with VCDS / ODIS blockmaps.
     */
    suspend fun scanDidsToCsv(
        cfg: LoggerConfig,
        outputFile: File,
        didRange: IntRange,
        onProgress: (UdsDidScanProgress) -> Unit = {},
    ): UdsDidScanResult = scanDidsToCsv(
        cfg = cfg,
        outputFile = outputFile,
        didRanges = listOf(didRange),
        onProgress = onProgress,
    )

    /**
     * Non-destructive UDS Service `0x22` (`ReadDataByIdentifier`) discovery sweep across [didRanges]
     * (default [StandardUdsDids.DEFAULT_SCAN_RANGES]), streaming discovered DIDs immediately to
     * [outputFile] so partial results remain on disk even on cable disconnect, OS sleep, or cancellation.
     */
    suspend fun scanDidsToCsv(
        cfg: LoggerConfig,
        outputFile: File,
        didRanges: List<IntRange> = StandardUdsDids.DEFAULT_SCAN_RANGES,
        onProgress: (UdsDidScanProgress) -> Unit = {},
    ): UdsDidScanResult {
        if (_status.value == LoggerStatus.CONNECTING || _status.value == LoggerStatus.CONNECTED || _status.value == LoggerStatus.LOGGING) {
            return UdsDidScanResult(
                success = false,
                summary = "Disconnect the active logger session before scanning UDS 0x22 DIDs.",
            )
        }
        if (didRanges.isEmpty() || didRanges.any { it.isEmpty() || it.last < it.first }) {
            return UdsDidScanResult(success = false, summary = "Invalid UDS 0x22 DID scan range.")
        }
        val normalizedRanges = StandardUdsDids.normalizeDidRanges(didRanges)
        if (normalizedRanges.isEmpty()) {
            return UdsDidScanResult(success = false, summary = "Invalid UDS 0x22 DID scan range.")
        }
        val totalCount = normalizedRanges.sumOf { it.last - it.first + 1 }
        val firstDid = normalizedRanges.first().first

        val canConfig = buildCanConfig(cfg)
        var scanSession: UdsSession? = null
        var liveWriter: java.io.BufferedWriter? = null
        var streamStarted = false
        val entries = ArrayList<UdsDidScanEntry>(256)
        var scannedCount = 0
        var partNo: String? = null
        var swVer: String? = null
        var sysName: String? = null
        var asamId: String? = null
        var vin: String? = null
        var calId: String? = null
        var cvns: List<String> = emptyList()
        var flashStatusByte: Int? = null

        fun finalizePartialCsv(statusText: String) {
            runCatching { liveWriter?.flush() }
            runCatching { liveWriter?.close() }
            liveWriter = null
            if (streamStarted) {
                runCatching {
                    StandardUdsDids.writeDidScanCsv(
                        outputFile = outputFile,
                        entries = entries,
                        didRanges = normalizedRanges,
                        partNumber = partNo,
                        swVersion = swVer,
                        systemName = sysName,
                        asamOdxId = asamId,
                        vin = vin,
                        calId = calId,
                        cvns = cvns,
                        flashStatusByte = flashStatusByte,
                        scanStatus = statusText,
                    )
                }
            }
        }

        return try {
            canTransport.open(canConfig)
            val isotp = IsoTpTransport(canTransport, canConfig.txId, canConfig.rxId, flowControlStMinMs())
            val session = UdsSession(isotp)
            scanSession = session

            var anyBusResponse = session.tryStartExtendedSession(timeoutMs = OPTIONAL_PROBE_TIMEOUT_MS) != null
            var fallbackValidDidAndLen: Pair<Int, Int>? = null
            var shortValidDidAndLen: Pair<Int, Int>? = null

            suspend fun readScanDidPayload(did: Int, timeoutMs: Long): Pair<Boolean, ByteArray?> {
                val hi = ((did shr 8) and 0xFF).toByte()
                val lo = (did and 0xFF).toByte()
                val raw = session.sendRawUdsOrNull(
                    byteArrayOf(ProtocolConstants.UDS_READ_DATA_BY_ID, hi, lo),
                    timeoutMs = timeoutMs,
                ) ?: return false to null
                anyBusResponse = true
                if (raw.size >= 3 && raw[0] == 0x62.toByte() && raw[1] == hi && raw[2] == lo) {
                    val payload = raw.copyOfRange(3, raw.size)
                    if (fallbackValidDidAndLen == null) {
                        fallbackValidDidAndLen = did to payload.size
                    }
                    if (shortValidDidAndLen == null && payload.size in 1..4) {
                        shortValidDidAndLen = did to payload.size
                    }
                    return true to payload
                }
                return true to null
            }

            val (_, partBytes) = readScanDidPayload(StandardUdsDids.DID_SPARE_PART_NUMBER, OPTIONAL_PROBE_TIMEOUT_MS)
            if (!anyBusResponse) {
                readScanDidPayload(0xF40C, OPTIONAL_PROBE_TIMEOUT_MS)
            }
            if (!anyBusResponse) {
                return UdsDidScanResult(
                    success = false,
                    summary = "CAN adapter opened (${canConfig.bitrate / 1000} kbps, TX 0x${canConfig.txId.toString(16).uppercase(Locale.ROOT)} → RX 0x${canConfig.rxId.toString(16).uppercase(Locale.ROOT)}), but ECU did not respond. Check ignition ON, OBD cable wiring, and bitrate.",
                )
            }

            partNo = StandardUdsDids.decodeAsciiTrimmed(partBytes)
            swVer = StandardUdsDids.decodeAsciiTrimmed(readScanDidPayload(StandardUdsDids.DID_SW_VERSION, SCAN_SINGLE_TIMEOUT_MS).second)
            sysName = StandardUdsDids.decodeAsciiTrimmed(readScanDidPayload(StandardUdsDids.DID_SYSTEM_NAME, SCAN_SINGLE_TIMEOUT_MS).second)
            asamId = StandardUdsDids.decodeAsciiTrimmed(readScanDidPayload(StandardUdsDids.DID_ASAM_ODX_FILE_ID, SCAN_SINGLE_TIMEOUT_MS).second)
            vin = StandardUdsDids.decodeAsciiTrimmed(readScanDidPayload(StandardUdsDids.DID_VIN, SCAN_SINGLE_TIMEOUT_MS).second)
            calId = readObdMode09CalIdOrNull(session)
            cvns = readObdMode09Cvns(session)
            flashStatusByte = readScanDidPayload(StandardUdsDids.DID_FLASH_STATUS, SCAN_SINGLE_TIMEOUT_MS).second
                ?.takeIf { it.isNotEmpty() }
                ?.let { it[0].toInt() and 0xFF }

            // Prefer a short single-frame measurement/session DID (1..4 bytes) over multi-frame ASCII 0xF187
            // when probing multi-DID 0x22 batch support so Bosch MED17 enables 3-DID batching reliably.
            if (shortValidDidAndLen == null && totalCount >= 12) {
                for (probeDid in intArrayOf(0xF40C, 0xF405, 0x10E2, 0xF186)) {
                    readScanDidPayload(probeDid, SCAN_SINGLE_TIMEOUT_MS)
                    if (shortValidDidAndLen != null) break
                }
            }

            val batchProbeTarget = shortValidDidAndLen ?: fallbackValidDidAndLen
            val batchSize = if (totalCount >= 12 && batchProbeTarget != null) {
                detectPartialMultiDidBatchSize(session, batchProbeTarget.first, batchProbeTarget.second)
            } else {
                1
            }

            outputFile.parentFile?.mkdirs()
            val writer = outputFile.bufferedWriter(Charsets.UTF_8)
            liveWriter = writer
            streamStarted = true
            StandardUdsDids.writeDidScanCsvHeader(
                out = writer,
                didRanges = normalizedRanges,
                partNumber = partNo,
                swVersion = swVer,
                systemName = sysName,
                asamOdxId = asamId,
                vin = vin,
                calId = calId,
                cvns = cvns,
                flashStatusByte = flashStatusByte,
            )
            writer.flush()

            var consecutiveTimeouts = 0
            onProgress(UdsDidScanProgress(scannedCount = 0, totalCount = totalCount, foundCount = 0, currentDid = firstDid))

            for (range in normalizedRanges) {
                var cursor = range.first
                val lastDid = range.last
                while (cursor <= lastDid) {
                    currentCoroutineContext().ensureActive()
                    val chunkEnd = if (batchSize <= 1 || isSingleDidOnlyScanDid(cursor)) {
                        cursor
                    } else {
                        var end = cursor
                        while (end < lastDid && (end - cursor + 1) < batchSize && !isSingleDidOnlyScanDid(end + 1)) {
                            end++
                        }
                        end
                    }
                    val chunkLen = chunkEnd - cursor + 1

                    val skipAllInChunk = if (chunkLen > 1) {
                        val req = ByteArray(1 + chunkLen * 2)
                        req[0] = ProtocolConstants.UDS_READ_DATA_BY_ID
                        for (idx in 0 until chunkLen) {
                            val d = cursor + idx
                            req[1 + idx * 2] = ((d shr 8) and 0xFF).toByte()
                            req[2 + idx * 2] = (d and 0xFF).toByte()
                        }
                        val batchResp = session.sendRawUdsOrNull(req, timeoutMs = SCAN_SINGLE_TIMEOUT_MS)
                        if (batchResp != null) {
                            consecutiveTimeouts = 0
                            batchResp.size >= 3 &&
                                batchResp[0] == ProtocolConstants.UDS_NEGATIVE_RESPONSE &&
                                batchResp[1] == ProtocolConstants.UDS_READ_DATA_BY_ID &&
                                (batchResp[2].toInt() and 0xFF) == NegativeResponseCode.REQUEST_OUT_OF_RANGE.code
                        } else {
                            // Allow any late in-flight batch reply to settle and drain RX before single-DID fallback
                            delay(60)
                            isotp.flushRx()
                            false
                        }
                    } else {
                        false
                    }

                    if (!skipAllInChunk) {
                        for (d in cursor..chunkEnd) {
                            currentCoroutineContext().ensureActive()
                            val (replied, payload) = readScanDidPayload(d, SCAN_SINGLE_TIMEOUT_MS)
                            if (!replied) {
                                consecutiveTimeouts++
                                if (consecutiveTimeouts >= MAX_CONSECUTIVE_SCAN_TIMEOUTS) {
                                    finalizePartialCsv(
                                        String.format(
                                            Locale.ROOT,
                                            "PARTIAL (ECU timeout at 0x%04X after %d/%d scanned)",
                                            d,
                                            scannedCount,
                                            totalCount,
                                        )
                                    )
                                    return UdsDidScanResult(
                                        success = false,
                                        summary = String.format(
                                            Locale.ROOT,
                                            "ECU stopped responding during UDS 0x22 scan at 0x%04X (%d/%d scanned, saved %d supported DIDs to %s).",
                                            d,
                                            scannedCount,
                                            totalCount,
                                            entries.size,
                                            outputFile.name,
                                        ),
                                        foundCount = entries.size,
                                        scannedCount = scannedCount,
                                        outputFile = outputFile,
                                        partNumber = partNo,
                                        swVersion = swVer,
                                    )
                                }
                            } else {
                                consecutiveTimeouts = 0
                                if (payload != null) {
                                    val entry = StandardUdsDids.buildDidScanEntry(d, payload)
                                    entries.add(entry)
                                    writer.append(StandardUdsDids.formatDidScanCsvRow(entry)).append('\n')
                                    writer.flush()
                                }
                            }
                        }
                    }

                    scannedCount += chunkLen
                    val prevBucket = (scannedCount - chunkLen) / PROGRESS_REPORT_STEP
                    val nextBucket = scannedCount / PROGRESS_REPORT_STEP
                    if (scannedCount >= totalCount || nextBucket > prevBucket || totalCount <= PROGRESS_REPORT_STEP) {
                        onProgress(
                            UdsDidScanProgress(
                                scannedCount = scannedCount,
                                totalCount = totalCount,
                                foundCount = entries.size,
                                currentDid = chunkEnd,
                            )
                        )
                    }
                    cursor = chunkEnd + 1
                }
            }

            runCatching { session.stopSession() }.onFailure { if (it is CancellationException) throw it }

            runCatching { liveWriter?.flush() }
            runCatching { liveWriter?.close() }
            liveWriter = null

            StandardUdsDids.writeDidScanCsv(
                outputFile = outputFile,
                entries = entries,
                didRanges = normalizedRanges,
                partNumber = partNo,
                swVersion = swVer,
                systemName = sysName,
                asamOdxId = asamId,
                vin = vin,
                calId = calId,
                cvns = cvns,
                flashStatusByte = flashStatusByte,
            )

            val idLabel = listOfNotNull(partNo, swVer?.let { "SW $it" }).joinToString(" ")
                .takeIf { it.isNotEmpty() }
                ?.let { " ($it)" }
                .orEmpty()
            UdsDidScanResult(
                success = true,
                summary = "Saved ${entries.size} supported UDS 0x22 DIDs$idLabel to ${outputFile.name}",
                foundCount = entries.size,
                scannedCount = scannedCount,
                outputFile = outputFile,
                partNumber = partNo,
                swVersion = swVer,
            )
        } catch (e: CancellationException) {
            finalizePartialCsv("CANCELLED ($scannedCount/$totalCount scanned)")
            throw e
        } catch (e: Exception) {
            finalizePartialCsv("PARTIAL ($scannedCount/$totalCount scanned before error)")
            UdsDidScanResult(
                success = false,
                summary = "DID scan failed: ${e.message ?: e::class.simpleName}",
                foundCount = entries.size,
                scannedCount = scannedCount,
                outputFile = if (streamStarted) outputFile else null,
                partNumber = partNo,
                swVersion = swVer,
            )
        } finally {
            runCatching { liveWriter?.flush() }
            runCatching { liveWriter?.close() }
            runCatching { scanSession?.cancelKeepalive() }
            runCatching { canTransport.close() }
        }
    }

    /**
     * Detects whether the ECU supports ISO 14229-1 §11.2.2 partial multi-DID `0x22` responses for
     * 3-DID single-frame requests (or 2-DID requests, else 1) by testing every position of
     * [validDid] alongside an explicitly confirmed `NRC 0x31` DID.
     */
    private suspend fun detectPartialMultiDidBatchSize(session: UdsSession, validDid: Int, validPayloadLen: Int): Int {
        val validHi = ((validDid shr 8) and 0xFF).toByte()
        val validLo = (validDid and 0xFF).toByte()
        var outOfRangeDid: Int? = null
        for (candidate in intArrayOf(0xFFFF, 0xFFFE, 0x0000)) {
            if (candidate == validDid) continue
            val resp = session.sendRawUdsOrNull(
                byteArrayOf(
                    ProtocolConstants.UDS_READ_DATA_BY_ID,
                    ((candidate shr 8) and 0xFF).toByte(),
                    (candidate and 0xFF).toByte(),
                ),
                timeoutMs = SCAN_SINGLE_TIMEOUT_MS,
            ) ?: return 1
            if (
                resp.size >= 3 &&
                resp[0] == ProtocolConstants.UDS_NEGATIVE_RESPONSE &&
                resp[1] == ProtocolConstants.UDS_READ_DATA_BY_ID &&
                (resp[2].toInt() and 0xFF) == NegativeResponseCode.REQUEST_OUT_OF_RANGE.code
            ) {
                outOfRangeDid = candidate
                break
            }
        }
        val inv = outOfRangeDid ?: return 1
        val invHi = ((inv shr 8) and 0xFF).toByte()
        val invLo = (inv and 0xFF).toByte()

        suspend fun matchesSingleValid(req: ByteArray): Boolean {
            val r = session.sendRawUdsOrNull(req, timeoutMs = SCAN_SINGLE_TIMEOUT_MS) ?: return false
            return r.size == 3 + validPayloadLen && r[0] == 0x62.toByte() && r[1] == validHi && r[2] == validLo
        }

        val threeDidOk =
            matchesSingleValid(byteArrayOf(ProtocolConstants.UDS_READ_DATA_BY_ID, validHi, validLo, invHi, invLo, invHi, invLo)) &&
                matchesSingleValid(byteArrayOf(ProtocolConstants.UDS_READ_DATA_BY_ID, invHi, invLo, validHi, validLo, invHi, invLo)) &&
                matchesSingleValid(byteArrayOf(ProtocolConstants.UDS_READ_DATA_BY_ID, invHi, invLo, invHi, invLo, validHi, validLo))
        if (threeDidOk) return 3

        val twoDidOk =
            matchesSingleValid(byteArrayOf(ProtocolConstants.UDS_READ_DATA_BY_ID, validHi, validLo, invHi, invLo)) &&
                matchesSingleValid(byteArrayOf(ProtocolConstants.UDS_READ_DATA_BY_ID, invHi, invLo, validHi, validLo))
        return if (twoDidOk) 2 else 1
    }

    override suspend fun startLogging() {
        val cfg = config ?: run {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Not configured"
            return
        }

        _status.value = LoggerStatus.CONNECTING
        _statusMessage.value = "Opening CAN adapter..."

        try {
            val canConfig = buildCanConfig(cfg)
            canTransport.open(canConfig)

            val isotp = IsoTpTransport(canTransport, canConfig.txId, canConfig.rxId, flowControlStMinMs())
            isoTp = isotp

            if (cfg.udsLoggingMethod == UdsLoggingMethod.STANDARD_DID) {
                startStandardDidLogging(cfg, isotp)
            } else {
                startRamAddressLogging(isotp)
            }
        } catch (e: CancellationException) {
            cleanup()
            throw e
        } catch (e: Exception) {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Start failed: ${e.message}"
            cleanup()
        }
    }

    private suspend fun startStandardDidLogging(cfg: LoggerConfig, isotp: IsoTpTransport) {
        _statusMessage.value = "Probing ECU standard UDS 0x22 channels..."
        val session = UdsSession(isotp)
        udsSession = session
        // Extended session is optional for UDS 0x22; fall back cleanly to default session if rejected
        runCatching { session.startSession() }.onFailure { if (it is CancellationException) throw it }

        val requested = selectedStandardDids.ifEmpty { resolveStandardDids(cfg.selectedVariableNames) }

        // 1. Probe which requested DIDs respond via UDS 0x22 and record their exact wire payload sizes
        val supportedUds = mutableListOf<StandardUdsDid>()
        val observedLengths = HashMap<Int, Int>(requested.size)
        for (spec in requested) {
            val payload = session.readDidOrNull(spec.did)
            if (payload != null && payload.size >= spec.dataLength && spec.isPayloadValid(payload)) {
                supportedUds += spec
                observedLengths[spec.did] = payload.size
            }
        }

        // 2. If UDS 0x22 didn't reply, automatically fall back to SAE J1979 Mode 0x01
        val useMode01: Boolean
        val activeDids: List<StandardUdsDid>
        if (supportedUds.isNotEmpty()) {
            useMode01 = false
            activeDids = supportedUds
        } else {
            _statusMessage.value = "Falling back to OBD-II Mode 01 over CAN..."
            val supportedM01 = mutableListOf<StandardUdsDid>()
            for (spec in requested) {
                if (readObdMode01OrNull(session, spec) != null) {
                    supportedM01 += spec
                }
            }
            if (supportedM01.isEmpty()) {
                throw UdsException(
                    "ECU did not respond to any UDS 0x22 (0xF4xx) or OBD Mode 01 channels. " +
                        "Check ignition ON, CAN bitrate (500000), and TX/RX IDs (7E0/7E8)."
                )
            }
            useMode01 = true
            activeDids = supportedM01
        }

        // 3. Partition supported DIDs into homogeneous single-frame-TX pools (keeping multi-frame DIDs like
        //    10-byte 0xF470 isolated and separating I14229_RDBI 0xF4xx from BasSvrAppl_RdSg 0x0800..0xEFFF)
        //    and probe the max single-frame batch size (3, 2, or 1) per pool independently.
        val (initialPollChunks, maxBatchSize) = if (useMode01) {
            activeDids.map { listOf(it) } to 1
        } else {
            buildStandardDidPollPlan(session, activeDids, observedLengths)
        }

        val vars = StandardUdsDids.toLogVariables(activeDids)
        _variables.value = vars
        _session.value = LogSession(variables = vars)
        _status.value = LoggerStatus.LOGGING
        val modeLabel = when {
            useMode01 -> "OBD Mode 01"
            maxBatchSize > 1 -> "UDS 0x22 batched ×$maxBatchSize"
            else -> "UDS 0x22"
        }
        _statusMessage.value = "Logging ${activeDids.size} channels ($modeLabel)..."

        val pScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        pollScope = pScope
        pollJob = pScope.launch {
            pollStandardDidLoop(session, activeDids, useMode01, initialPollChunks)
        }
    }

    private suspend fun startRamAddressLogging(isotp: IsoTpTransport) {
        _statusMessage.value = "Starting UDS extended session..."
        val session = UdsSession(isotp)
        session.startSession()
        udsSession = session

        _statusMessage.value = "Defining log variables (UDS 0x2C)..."
        try {
            didGroups = defineVariables(session)
        } catch (e: UdsException) {
            val msg = e.message.orEmpty()
            if (msg.contains("0x11") || msg.contains("0x12") || msg.contains("0x33") || msg.contains("0x7F")) {
                throw UdsException(
                    "$msg — this MED17 ECU restricts UDS 0x2C RAM-address logging. Switch Logging Method to \"Standard UDS 0x22\" to log without an unlocked 0x2C patch.",
                    e
                )
            }
            throw e
        }

        _session.value = LogSession(variables = _variables.value)
        _status.value = LoggerStatus.LOGGING
        _statusMessage.value = "Logging ${logEntries.size} RAM variables..."

        val pScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        pollScope = pScope
        pollJob = pScope.launch {
            pollLoop(session)
        }
    }

    override suspend fun stopLogging() {
        _statusMessage.value = "Stopping..."
        pollJob?.cancelAndJoin()
        pollJob = null
        pollScope?.cancel()
        pollScope = null

        try {
            udsSession?.let { session ->
                for ((did, _) in didGroups) {
                    val clearReq = byteArrayOf(
                        ProtocolConstants.UDS_DYNAMICALLY_DEFINE_DATA_ID,
                        ProtocolConstants.UDS_CLEAR_DYNAMICALLY_DEFINED,
                        (did shr 8).toByte(),
                        (did and 0xFF).toByte()
                    )
                    session.sendService(clearReq)
                }
            }
            udsSession?.stopSession()
        } catch (_: Exception) {
            // Best effort
        } finally {
            didGroups = emptyList()
            cleanup()
        }

        _session.value?.endTime = System.currentTimeMillis()
        _status.value = LoggerStatus.CONNECTED
        _statusMessage.value = "Stopped. ${_session.value?.sampleCount ?: 0} samples recorded."
    }

    override suspend fun disconnect() {
        stopLogging()
        cleanup()
        _status.value = LoggerStatus.DISCONNECTED
        _statusMessage.value = ""
        _variables.value = emptyList()
        config = null
        ecuFile = null
        cfgFile = null
        logEntries = emptyList()
        selectedStandardDids = emptyList()
    }

    // ── Internal ─────────────────────────────────────────────────────────

    private fun buildCanConfig(cfg: LoggerConfig): CanConfig {
        val resolvedBitrate = if (cfg.canBitrate > 0) cfg.canBitrate else 500_000
        return CanConfig(
            portName = cfg.comPort,
            bitrate = resolvedBitrate,
            txId = cfg.canTxId,
            rxId = cfg.canRxId,
            pcanChannel = cfg.pcanChannel,
        )
    }

    private fun resolveStandardDids(selectedNames: List<String>): List<StandardUdsDid> {
        if (selectedNames.isEmpty()) return StandardUdsDids.DEFAULTS
        val picked = selectedNames.mapNotNull { StandardUdsDids.BY_NAME[it] }
        return picked.ifEmpty { StandardUdsDids.DEFAULTS }
    }

    private fun resolveLogEntries(): List<EcuEntry> {
        val ecu = ecuFile ?: return emptyList()
        val cfg = cfgFile
        val selected = config?.selectedVariableNames ?: emptyList()

        return when {
            selected.isNotEmpty() -> selected.mapNotNull { name -> ecu.entries[name] }
            cfg != null -> cfg.variables.mapNotNull { cfgVar -> ecu.entries[cfgVar.name] }
            else -> ecu.entries.values.take(20).toList()
        }
    }

    private enum class StandardDidBatchPool {
        OBD_SHORT,
        VAG_RDSG_SHORT,
        SINGLE_ONLY,
    }

    private fun classifyStandardDidBatchPool(spec: StandardUdsDid, observedLength: Int): StandardDidBatchPool {
        if (
            observedLength != spec.dataLength ||
            spec.dataLength > MAX_BATCHABLE_DID_DATA_LENGTH ||
            isSingleDidOnlyScanDid(spec.did)
        ) {
            return StandardDidBatchPool.SINGLE_ONLY
        }
        return when {
            spec.did in 0xF400..0xF4FF -> StandardDidBatchPool.OBD_SHORT
            spec.did in 0x0800..0xEFFF -> StandardDidBatchPool.VAG_RDSG_SHORT
            else -> StandardDidBatchPool.SINGLE_ONLY
        }
    }

    private suspend fun buildStandardDidPollPlan(
        session: UdsSession,
        activeDids: List<StandardUdsDid>,
        observedLengths: Map<Int, Int>,
    ): Pair<List<List<StandardUdsDid>>, Int> {
        val obdShort = mutableListOf<StandardUdsDid>()
        val vagShort = mutableListOf<StandardUdsDid>()
        val singles = mutableListOf<StandardUdsDid>()
        for (spec in activeDids) {
            when (classifyStandardDidBatchPool(spec, observedLengths[spec.did] ?: spec.dataLength)) {
                StandardDidBatchPool.OBD_SHORT -> obdShort += spec
                StandardDidBatchPool.VAG_RDSG_SHORT -> vagShort += spec
                StandardDidBatchPool.SINGLE_ONLY -> singles += spec
            }
        }
        val obdBatchSize = probePoolBatchSize(session, obdShort)
        val vagBatchSize = probePoolBatchSize(session, vagShort)
        val chunks = buildList {
            if (obdShort.isNotEmpty()) addAll(obdShort.chunked(obdBatchSize))
            if (vagShort.isNotEmpty()) addAll(vagShort.chunked(vagBatchSize))
            for (spec in singles) add(listOf(spec))
        }
        return chunks to maxOf(obdBatchSize, vagBatchSize)
    }

    private suspend fun probePoolBatchSize(session: UdsSession, pool: List<StandardUdsDid>): Int = when {
        // 3 DIDs = 1 + 3*2 = 7 bytes (exact ISO-TP Single-Frame TX limit: zero FF/FC TX round-trip or STmin sleep)
        pool.size >= 3 && testMultiDidBatch(session, pool.take(3)) -> 3
        pool.size >= 2 && testMultiDidBatch(session, pool.take(2)) -> 2
        else -> 1
    }

    private suspend fun testMultiDidBatch(session: UdsSession, sampleDids: List<StandardUdsDid>): Boolean {
        val req = buildBatchedUdsReadRequest(sampleDids)
        return try {
            val resp = session.sendService(req)
            StandardUdsDids.parseBatchedUdsResponse(resp, sampleDids) != null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun buildBatchedUdsReadRequest(dids: List<StandardUdsDid>): ByteArray {
        val req = ByteArray(1 + dids.size * 2)
        req[0] = ProtocolConstants.UDS_READ_DATA_BY_ID
        dids.forEachIndexed { idx, spec ->
            req[1 + idx * 2] = (spec.did shr 8).toByte()
            req[2 + idx * 2] = (spec.did and 0xFF).toByte()
        }
        return req
    }

    private suspend fun readObdMode09CalIdOrNull(session: UdsSession): String? {
        val resp = session.sendOptionalServiceOrNull(
            byteArrayOf(StandardUdsDids.OBD_MODE_09, StandardUdsDids.OBD_MODE_09_PID_CALID),
            timeoutMs = OPTIONAL_PROBE_TIMEOUT_MS,
        )
        return StandardUdsDids.decodeMode09CalId(resp)
    }

    private suspend fun readObdMode09Cvns(session: UdsSession): List<String> {
        val resp = session.sendOptionalServiceOrNull(
            byteArrayOf(StandardUdsDids.OBD_MODE_09, StandardUdsDids.OBD_MODE_09_PID_CVN),
            timeoutMs = OPTIONAL_PROBE_TIMEOUT_MS,
        )
        return StandardUdsDids.decodeMode09Cvns(resp)
    }

    private suspend fun readOptionalDidByteOrNull(session: UdsSession, did: Int): Int? {
        val hi = ((did shr 8) and 0xFF).toByte()
        val lo = (did and 0xFF).toByte()
        val resp = session.sendOptionalServiceOrNull(
            byteArrayOf(ProtocolConstants.UDS_READ_DATA_BY_ID, hi, lo),
            timeoutMs = OPTIONAL_PROBE_TIMEOUT_MS,
        ) ?: return null
        return if (resp.size >= 4 && resp[0] == 0x62.toByte() && resp[1] == hi && resp[2] == lo) {
            resp[3].toInt() and 0xFF
        } else {
            null
        }
    }

    private suspend fun readObdMode01OrNull(session: UdsSession, spec: StandardUdsDid): Double? {
        if (!spec.supportsObdMode01) return null
        return try {
            val resp = session.sendService(byteArrayOf(0x01, spec.obdPid))
            if (resp.size >= 2 + spec.dataLength && resp[0] == 0x41.toByte() && resp[1] == spec.obdPid) {
                val slice = resp.copyOfRange(2, 2 + spec.dataLength)
                if (spec.isPayloadValid(slice)) spec.decode(slice) else null
            } else null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readBatchedChunkOrNull(
        session: UdsSession,
        batch: List<StandardUdsDid>,
    ): Map<Int, Double>? = try {
        val resp = session.sendService(buildBatchedUdsReadRequest(batch))
        StandardUdsDids.parseBatchedUdsResponse(resp, batch)
    } catch (e: CancellationException) {
        throw e
    } catch (_: UdsException) {
        null
    } catch (_: IsoTpException) {
        null
    }

    private suspend fun readSingleStandardDidOrNull(
        session: UdsSession,
        spec: StandardUdsDid,
    ): Double? {
        val payload = session.readDidOrNull(spec.did) ?: return null
        if (payload.size < spec.dataLength) return null
        val slice = payload.copyOf(spec.dataLength)
        return if (spec.isPayloadValid(slice)) spec.decode(slice) else null
    }

    private suspend fun pollStandardDidLoop(
        session: UdsSession,
        activeDids: List<StandardUdsDid>,
        useMode01: Boolean,
        initialPollChunks: List<List<StandardUdsDid>>,
    ) {
        val startTime = System.currentTimeMillis()
        val samplesPerSecond = (config?.samplesPerSecond ?: 20).coerceAtLeast(1)
        val intervalMs = 1000L / samplesPerSecond
        val pollChunks = initialPollChunks.toMutableList()
        val lastValues = DoubleArray(activeDids.size) { Double.NaN }
        val indexByDid = activeDids.withIndex().associate { it.value.did to it.index }

        try {
            while (currentCoroutineContext().isActive) {
                val sampleStart = System.currentTimeMillis()
                var anyReadThisTick = false

                if (useMode01) {
                    for ((i, spec) in activeDids.withIndex()) {
                        val v = readObdMode01OrNull(session, spec)
                        if (v != null) {
                            lastValues[i] = v
                            anyReadThisTick = true
                        }
                    }
                } else {
                    var chunkIdx = 0
                    while (chunkIdx < pollChunks.size) {
                        val chunk = pollChunks[chunkIdx]
                        if (chunk.size > 1) {
                            val parsed = readBatchedChunkOrNull(session, chunk)
                            if (parsed != null) {
                                for ((did, v) in parsed) {
                                    indexByDid[did]?.let { lastValues[it] = v }
                                }
                                anyReadThisTick = true
                                chunkIdx++
                                continue
                            }
                            // Split only this rejected multi-DID chunk into single-DID reads without
                            // collapsing other working chunks to single-DID polling.
                            pollChunks.removeAt(chunkIdx)
                            pollChunks.addAll(chunkIdx, chunk.map { listOf(it) })
                            continue
                        }
                        val spec = chunk[0]
                        val v = readSingleStandardDidOrNull(session, spec)
                        if (v != null) {
                            indexByDid[spec.did]?.let { lastValues[it] = v }
                            anyReadThisTick = true
                        }
                        chunkIdx++
                    }
                }

                if (!anyReadThisTick) {
                    throw UdsException("Lost communication with ECU (no valid DID response)")
                }

                val timestamp = (sampleStart - startTime) / 1000.0
                val physicalValues = DoubleArray(activeDids.size + 1)
                physicalValues[0] = timestamp
                for (i in activeDids.indices) {
                    physicalValues[i + 1] = if (lastValues[i].isFinite()) lastValues[i] else 0.0
                }

                val sample = LogSample(timestamp = timestamp, values = physicalValues)
                _session.value?.let { s -> synchronized(s.samples) { s.samples.add(sample) } }
                _samples.tryEmit(sample)

                val elapsed = System.currentTimeMillis() - sampleStart
                if (elapsed < intervalMs) {
                    delay(intervalMs - elapsed)
                }
            }
        } catch (_: CancellationException) {
            // Normal shutdown
        } catch (e: Exception) {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Poll error: ${e.message}"
        }
    }

    /**
     * Define dynamic DIDs on the ECU using ISO 14229-1 UDS 0x2C sub-function 0x02 (defineByMemoryAddress):
     * `[0x2C, 0x02, didHi, didLo, addressAndLengthFormatIdentifier (0x14), memoryAddress(4B BE), memorySize(1B), ...]`.
     */
    private suspend fun defineVariables(session: UdsSession): List<Pair<Int, List<EcuEntry>>> {
        val groups = mutableListOf<Pair<Int, List<EcuEntry>>>()
        var currentDid = ProtocolConstants.UDS_DYNAMIC_DID_BASE
        val currentPayload = mutableListOf<Byte>()
        val currentEntries = mutableListOf<EcuEntry>()
        var currentByteCount = 0

        // ISO 14229-1 Table 231: 0x14 => high nibble 1 (1-byte memorySize), low nibble 4 (4-byte memoryAddress)
        val addrLenFormat: Byte = 0x14

        // Each variable: 4 bytes memoryAddress (BE) + 1 byte memorySize = 5 bytes.
        // Cap at 16 entries (80 bytes) per DID so Bosch MED17 dynamic DID tables never overflow.
        val bytesPerVar = 5
        val maxPayloadPerDid = 80

        for (entry in logEntries) {
            if (currentByteCount + bytesPerVar > maxPayloadPerDid && currentPayload.isNotEmpty()) {
                sendDefineDid(session, currentDid, addrLenFormat, currentPayload.toByteArray())
                groups.add(currentDid to currentEntries.toList())
                currentDid++
                currentPayload.clear()
                currentEntries.clear()
                currentByteCount = 0
            }

            // ISO 14229-1 order: memoryAddress (4B BE) followed by memorySize (1B)
            val addr = entry.address.toInt()
            currentPayload.add(((addr shr 24) and 0xFF).toByte())
            currentPayload.add(((addr shr 16) and 0xFF).toByte())
            currentPayload.add(((addr shr 8) and 0xFF).toByte())
            currentPayload.add((addr and 0xFF).toByte())
            currentPayload.add(entry.size.toByte())
            currentEntries.add(entry)
            currentByteCount += bytesPerVar
        }

        if (currentPayload.isNotEmpty()) {
            sendDefineDid(session, currentDid, addrLenFormat, currentPayload.toByteArray())
            groups.add(currentDid to currentEntries.toList())
        }

        return groups
    }

    private suspend fun sendDefineDid(session: UdsSession, did: Int, addrLenFormat: Byte, payload: ByteArray) {
        val request = ByteArray(5 + payload.size)
        request[0] = ProtocolConstants.UDS_DYNAMICALLY_DEFINE_DATA_ID
        request[1] = ProtocolConstants.UDS_DEFINE_BY_MEMORY_ADDRESS
        request[2] = (did shr 8).toByte()
        request[3] = (did and 0xFF).toByte()
        request[4] = addrLenFormat
        payload.copyInto(request, 5)
        session.sendService(request)
    }

    /**
     * Main poll loop for `.ecu` RAM-address dynamic DIDs.
     */
    private suspend fun pollLoop(session: UdsSession) {
        val startTime = System.currentTimeMillis()
        val samplesPerSecond = (cfgFile?.samplesPerSecond ?: config?.samplesPerSecond ?: 20).coerceAtLeast(1)
        val intervalMs = 1000L / samplesPerSecond

        try {
            while (currentCoroutineContext().isActive) {
                val sampleStart = System.currentTimeMillis()
                val rawValues = mutableListOf<Int>()

                for ((did, entries) in didGroups) {
                    val request = byteArrayOf(
                        ProtocolConstants.UDS_READ_DATA_BY_ID,
                        (did shr 8).toByte(),
                        (did and 0xFF).toByte()
                    )
                    val response = session.sendService(request)

                    // Response: [0x62] [DID_hi] [DID_lo] [data...]
                    if (response.size >= 3) {
                        val data = response.copyOfRange(3, response.size)
                        rawValues.addAll(parseRawValues(data, entries))
                    }
                }

                // Convert raw → physical
                val timestamp = (sampleStart - startTime) / 1000.0
                val physicalValues = DoubleArray(logEntries.size + 1)
                physicalValues[0] = timestamp
                for (i in logEntries.indices) {
                    if (i < rawValues.size) {
                        physicalValues[i + 1] = Kwp2000NativeLogger.convert(rawValues[i], logEntries[i])
                    }
                }

                val sample = LogSample(timestamp = timestamp, values = physicalValues)
                _session.value?.let { s -> synchronized(s.samples) { s.samples.add(sample) } }
                _samples.tryEmit(sample)

                val elapsed = System.currentTimeMillis() - sampleStart
                if (elapsed < intervalMs) {
                    delay(intervalMs - elapsed)
                }
            }
        } catch (_: CancellationException) {
            // Normal shutdown
        } catch (e: Exception) {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Poll error: ${e.message}"
        }
    }

    private fun parseRawValues(data: ByteArray, entries: List<EcuEntry>): List<Int> {
        val values = mutableListOf<Int>()
        var offset = 0

        for (entry in entries) {
            if (offset >= data.size) break

            val raw = when (entry.size) {
                1 -> {
                    val v = data[offset].toInt() and 0xFF
                    offset++
                    v
                }
                2 -> {
                    if (offset + 1 >= data.size) break
                    val b0 = data[offset].toInt() and 0xFF
                    val b1 = data[offset + 1].toInt() and 0xFF
                    offset += 2
                    if (littleEndian) (b1 shl 8) or b0 else (b0 shl 8) or b1
                }
                4 -> {
                    if (offset + 3 >= data.size) break
                    val b0 = data[offset].toInt() and 0xFF
                    val b1 = data[offset + 1].toInt() and 0xFF
                    val b2 = data[offset + 2].toInt() and 0xFF
                    val b3 = data[offset + 3].toInt() and 0xFF
                    offset += 4
                    if (littleEndian) (b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0
                    else (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
                }
                else -> {
                    if (entry.size <= 0 || offset + entry.size > data.size) break
                    offset += entry.size
                    0
                }
            }

            val masked = if (entry.bitmask != 0) {
                val shift = entry.bitmask.countTrailingZeroBits()
                (raw and entry.bitmask) ushr shift
            } else raw
            values.add(masked)
        }

        return values
    }

    /**
     * Special `I14229_RDBI` table pages (`0x0000..0x07FF`, `0x2000..0x20FF`, `0x3FB0..0x3FFF`,
     * `0xF100..0xF1FF`, `0xF600..0xFFFF`) dispatch to individual ECU function-pointer handlers that
     * can reject `didCount > 1` requests with `NRC 0x31`. Probing them 1-by-1 prevents a single-DID-only
     * handler (such as `0xF187`) from hiding itself or valid neighbors inside a 3-DID batch chunk.
     */
    private fun isSingleDidOnlyScanDid(did: Int): Boolean =
        did < 0x0800 ||
            did in 0x2000..0x20FF ||
            did in 0x3FB0..0x3FFF ||
            did in 0xF100..0xF1FF ||
            did >= 0xF600

    private fun flowControlStMinMs(): Int =
        if (canTransport is SlcanTransport) SLCAN_FLOW_CONTROL_STMIN_MS else 0

    private fun cleanup() {
        canTransport.close()
        isoTp = null
        udsSession = null
    }

    companion object {
        /**
         * Pace ECU multi-frame CAN bursts over 115200-baud ASCII SLCAN (~1.91 ms UART time per
         * 8-byte CAN frame) so consecutive 500 kbps CAN frames do not overrun the adapter FIFO.
         */
        internal const val SLCAN_FLOW_CONTROL_STMIN_MS = 5
        private const val OPTIONAL_PROBE_TIMEOUT_MS = 250L
        private const val SCAN_SINGLE_TIMEOUT_MS = 120L
        private const val MAX_BATCHABLE_DID_DATA_LENGTH = 4
        private const val MAX_CONSECUTIVE_SCAN_TIMEOUTS = 25
        private const val PROGRESS_REPORT_STEP = 256
    }
}
