package data.logger.uds

import data.logger.protocol.NegativeResponseCode
import data.logger.protocol.ProtocolConstants
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * UDS (ISO 14229) session layer over ISO-TP.
 *
 * Manages:
 * - DiagnosticSessionControl (extended session)
 * - Mutex-serialized TesterPresent keepalive (0x3E 0x80 suppressPosRspMsgIndicationBit)
 * - Negative response handling (retry on busy, loop on repeated NRC 0x78)
 * - SecurityAccess if needed for RAM reads
 */
class UdsSession(
    private val transport: IsoTpTransport,
    private val keepaliveIntervalMs: Long = 4000L  // Must be < S3 (5000ms)
) {
    private val ioMutex = Mutex()
    private var keepaliveScope: CoroutineScope? = null
    private var keepaliveJob: Job? = null
    @Volatile private var lastActivityMs: Long = 0L
    @Volatile private var _isActive = false
    val isActive: Boolean get() = _isActive

    /**
     * Start an extended diagnostic session (0x10 0x03).
     */
    suspend fun startSession() {
        val request = byteArrayOf(
            ProtocolConstants.UDS_DIAGNOSTIC_SESSION_CONTROL,
            ProtocolConstants.UDS_SESSION_EXTENDED
        )
        val response = sendWithRetry(request)

        val expectedSid = (ProtocolConstants.UDS_DIAGNOSTIC_SESSION_CONTROL.toInt() + ProtocolConstants.POSITIVE_RESPONSE_OFFSET).toByte()
        if (response.isEmpty() || response[0] != expectedSid) {
            throw UdsException("Unexpected session response: ${if (response.isNotEmpty()) "0x${String.format(java.util.Locale.ROOT, "%02X", response[0])}" else "empty"}")
        }

        _isActive = true
        startKeepalive()
    }

    /**
     * Stop the diagnostic session (return to default).
     */
    suspend fun stopSession() {
        stopKeepalive()

        if (_isActive) {
            try {
                val request = byteArrayOf(
                    ProtocolConstants.UDS_DIAGNOSTIC_SESSION_CONTROL,
                    ProtocolConstants.UDS_SESSION_DEFAULT
                )
                sendWithRetry(request)
            } catch (e: CancellationException) {
                _isActive = false
                throw e
            } catch (_: Exception) {
                // Best effort
            }
            _isActive = false
        }
    }

    /** Immediately stops any detached `TesterPresent` keepalive coroutine without sending CAN traffic. */
    fun cancelKeepalive() {
        stopKeepalive()
        _isActive = false
    }

    /**
     * Send a UDS service request and receive the response.
     */
    suspend fun sendService(request: ByteArray): ByteArray = sendWithRetry(request)

    /**
     * Send an optional OBD-II / UDS service request (e.g. Mode `0x09` PID `0x04`/`0x06` or `0x22 0xF1DF`)
     * serialized under [ioMutex], returning `null` on any Negative Response Code or transport timeout while
     * propagating [CancellationException] immediately.
     */
    suspend fun sendOptionalServiceOrNull(request: ByteArray, timeoutMs: Long = 250L): ByteArray? {
        val raw = sendRawUdsOrNull(request, timeoutMs) ?: return null
        return if (raw.isNotEmpty() && raw[0] == ProtocolConstants.UDS_NEGATIVE_RESPONSE) null else raw
    }

    /**
     * Send a UDS request serialized under [ioMutex] and return the final UDS response frame —
     * including a terminal Negative Response (`[0x7F, sid, nrc]`) after resolving `RESPONSE_PENDING`
     * (`0x78`) and `BUSY_REPEAT_REQUEST` (`0x21`). Returns `null` only on transport timeout or I/O
     * failure while propagating [CancellationException] immediately.
     */
    suspend fun sendRawUdsOrNull(request: ByteArray, timeoutMs: Long = 100L): ByteArray? = ioMutex.withLock {
        var retries = 0
        var result: ByteArray? = null
        while (true) {
            try {
                transport.flushRx()
                transport.send(request)
                var response = transport.receive(timeoutMs)
                lastActivityMs = System.currentTimeMillis()
                var pendingCount = 0
                while (
                    response.size >= 3 &&
                    response[0] == ProtocolConstants.UDS_NEGATIVE_RESPONSE &&
                    NegativeResponseCode.fromCode(response[2].toInt() and 0xFF) == NegativeResponseCode.RESPONSE_PENDING
                ) {
                    pendingCount++
                    if (pendingCount > 10) break
                    response = transport.receive(ProtocolConstants.UDS_P2_STAR_MS)
                    lastActivityMs = System.currentTimeMillis()
                }
                if (pendingCount > 10 || response.isEmpty()) break
                if (
                    response.size >= 3 &&
                    response[0] == ProtocolConstants.UDS_NEGATIVE_RESPONSE &&
                    NegativeResponseCode.fromCode(response[2].toInt() and 0xFF) == NegativeResponseCode.BUSY_REPEAT_REQUEST &&
                    retries < 1
                ) {
                    retries++
                    delay(50)
                    continue
                }
                result = response
                break
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                break
            }
        }
        result
    }

    /**
     * Attempts to enter UDS Extended Diagnostic Session (`0x10 0x03`) with a bounded [timeoutMs].
     * Starts `TesterPresent` keepalive on positive response (`0x50`) and returns the raw UDS reply
     * (including `0x7F` if rejected) or `null` if the bus did not respond.
     */
    suspend fun tryStartExtendedSession(timeoutMs: Long = 250L): ByteArray? {
        val request = byteArrayOf(
            ProtocolConstants.UDS_DIAGNOSTIC_SESSION_CONTROL,
            ProtocolConstants.UDS_SESSION_EXTENDED,
        )
        val resp = sendRawUdsOrNull(request, timeoutMs) ?: return null
        val expectedSid = (ProtocolConstants.UDS_DIAGNOSTIC_SESSION_CONTROL.toInt() + ProtocolConstants.POSITIVE_RESPONSE_OFFSET).toByte()
        if (resp.isNotEmpty() && resp[0] == expectedSid) {
            _isActive = true
            startKeepalive()
        }
        return resp
    }

    /**
     * Read a single 16-bit UDS DID (`0x22 didHi didLo`), returning the payload after `[0x62, didHi, didLo]`
     * or `null` if the ECU responds with a negative response (e.g. NRC 0x31 RequestOutOfRange).
     */
    suspend fun readDidOrNull(did: Int): ByteArray? = try {
        val req = byteArrayOf(
            ProtocolConstants.UDS_READ_DATA_BY_ID,
            (did shr 8).toByte(),
            (did and 0xFF).toByte(),
        )
        val resp = sendWithRetry(req, maxRetries = 1)
        if (resp.size >= 3 && resp[0] == 0x62.toByte()) resp.copyOfRange(3, resp.size) else null
    } catch (_: UdsException) {
        null
    }

    /**
     * Perform SecurityAccess (0x27) — seed/key exchange.
     * The key algorithm is ECU-specific and must be provided.
     */
    suspend fun securityAccess(level: Int, keyCalculator: (ByteArray) -> ByteArray) {
        // Request seed (odd sub-function)
        val seedRequest = byteArrayOf(
            ProtocolConstants.UDS_SECURITY_ACCESS,
            level.toByte()
        )
        val seedResponse = sendWithRetry(seedRequest)

        if (seedResponse.size < 2) {
            throw UdsException("SecurityAccess seed response too short")
        }

        // Extract seed (bytes after SID + sub-function)
        val seed = seedResponse.copyOfRange(2, seedResponse.size)

        // All-zero seed means already unlocked
        if (seed.all { it == 0.toByte() }) return

        // Calculate key
        val key = keyCalculator(seed)

        // Send key (even sub-function = level + 1)
        val keyRequest = ByteArray(2 + key.size)
        keyRequest[0] = ProtocolConstants.UDS_SECURITY_ACCESS
        keyRequest[1] = (level + 1).toByte()
        key.copyInto(keyRequest, 2)

        val keyResponse = sendWithRetry(keyRequest)
        val expectedSid = (ProtocolConstants.UDS_SECURITY_ACCESS.toInt() + ProtocolConstants.POSITIVE_RESPONSE_OFFSET).toByte()
        if (keyResponse.isEmpty() || keyResponse[0] != expectedSid) {
            throw UdsException("SecurityAccess key rejected")
        }
    }

    private suspend fun sendWithRetry(request: ByteArray, maxRetries: Int = 3): ByteArray = ioMutex.withLock {
        var retries = 0
        var finalResponse: ByteArray
        while (true) {
            transport.flushRx()
            transport.send(request)
            var response = transport.receive(ProtocolConstants.UDS_P2_DEFAULT_MS * 20)
            lastActivityMs = System.currentTimeMillis()

            // Loop while ECU responds with NRC 0x78 (RESPONSE_PENDING)
            var pendingCount = 0
            while (response.size >= 3 &&
                response[0] == ProtocolConstants.UDS_NEGATIVE_RESPONSE &&
                NegativeResponseCode.fromCode(response[2].toInt() and 0xFF) == NegativeResponseCode.RESPONSE_PENDING
            ) {
                pendingCount++
                if (pendingCount > 10) throw UdsException("ECU exceeded maximum ResponsePending frames")
                response = transport.receive(ProtocolConstants.UDS_P2_STAR_MS)
                lastActivityMs = System.currentTimeMillis()
            }

            // Validate final response for negative response codes
            if (response.isNotEmpty() && response[0] == ProtocolConstants.UDS_NEGATIVE_RESPONSE) {
                if (response.size >= 3) {
                    val nrc = response[2].toInt() and 0xFF
                    when (NegativeResponseCode.fromCode(nrc)) {
                        NegativeResponseCode.BUSY_REPEAT_REQUEST -> {
                            retries++
                            if (retries > maxRetries) {
                                throw UdsException("ECU busy after $maxRetries retries")
                            }
                            delay(100)
                            continue
                        }
                        else -> {
                            val code = NegativeResponseCode.fromCode(nrc)
                            throw UdsException(
                                "Negative response: ${code?.description ?: "unknown"} (0x${String.format(java.util.Locale.ROOT, "%02X", nrc)})"
                            )
                        }
                    }
                }
                throw UdsException("Malformed negative response")
            }

            finalResponse = response
            break
        }
        finalResponse
    }

    private fun startKeepalive() {
        stopKeepalive()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        keepaliveScope = scope
        keepaliveJob = scope.launch {
            while (isActive && _isActive) {
                delay(keepaliveIntervalMs)
                if (System.currentTimeMillis() - lastActivityMs < keepaliveIntervalMs) continue
                try {
                    ioMutex.withLock {
                        if (!_isActive) return@withLock
                        val request = byteArrayOf(
                            ProtocolConstants.UDS_TESTER_PRESENT,
                            0x80.toByte() // ISO 14229-1 bit 7 = suppressPosRspMsgIndicationBit
                        )
                        transport.send(request)
                        lastActivityMs = System.currentTimeMillis()
                    }
                } catch (_: Exception) {
                    // Keepalive failure
                }
            }
        }
    }

    private fun stopKeepalive() {
        keepaliveJob?.cancel()
        keepaliveJob = null
        keepaliveScope?.cancel()
        keepaliveScope = null
    }
}

class UdsException(message: String, cause: Throwable? = null) : Exception(message, cause)
