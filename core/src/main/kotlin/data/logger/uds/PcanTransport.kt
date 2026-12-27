package data.logger.uds

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.Locale

/**
 * PEAK PCAN-USB USB channel handles (`PCANBasic.h` / `PCBUSB.h`).
 */
enum class PcanChannel(val handle: Short, val id: String, val displayName: String) {
    USB1(0x0051, "PCAN_USBBUS1", "PCAN-USB 1"),
    USB2(0x0052, "PCAN_USBBUS2", "PCAN-USB 2"),
    USB3(0x0053, "PCAN_USBBUS3", "PCAN-USB 3"),
    USB4(0x0054, "PCAN_USBBUS4", "PCAN-USB 4"),
    USB5(0x0055, "PCAN_USBBUS5", "PCAN-USB 5"),
    USB6(0x0056, "PCAN_USBBUS6", "PCAN-USB 6"),
    USB7(0x0057, "PCAN_USBBUS7", "PCAN-USB 7"),
    USB8(0x0058, "PCAN_USBBUS8", "PCAN-USB 8");

    companion object {
        fun fromId(id: String?): PcanChannel =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) || it.displayName.equals(id?.trim(), ignoreCase = true) }
                ?: USB1
    }
}

enum class PcanChannelState(val label: String) {
    AVAILABLE("Ready"),
    OCCUPIED("In use"),
    PCANVIEW("PCAN-View (shared)"),
    UNAVAILABLE("Not connected"),
}

data class PcanChannelInfo(
    val channel: PcanChannel,
    val state: PcanChannelState,
) {
    val isConnectable: Boolean get() = state == PcanChannelState.AVAILABLE || state == PcanChannelState.PCANVIEW
}

data class PcanEnvironmentStatus(
    val driverLoaded: Boolean,
    val libraryName: String?,
    val channels: List<PcanChannelInfo>,
    val hintMessage: String,
) {
    val connectedChannels: List<PcanChannelInfo>
        get() = channels.filter { it.state != PcanChannelState.UNAVAILABLE }
}

/**
 * Raw message structure mirroring `TPCANMsg` in Peak `PCANBasic.h` and MacCAN `PCBUSB.h`:
 * ```c
 * typedef struct tagTPCANMsg {
 *     DWORD ID;      // 4 bytes (offset 0)
 *     BYTE  MSGTYPE; // 1 byte  (offset 4)
 *     BYTE  LEN;     // 1 byte  (offset 5)
 *     BYTE  DATA[8]; // 8 bytes (offset 6..13)
 * } TPCANMsg;
 * ```
 */
@Structure.FieldOrder("ID", "MSGTYPE", "LEN", "DATA")
open class TPCANMsgStruct : Structure() {
    @JvmField var ID: Int = 0
    @JvmField var MSGTYPE: Byte = 0
    @JvmField var LEN: Byte = 0
    @JvmField var DATA: ByteArray = ByteArray(8)
}

/**
 * Cross-platform C-ABI interface shared by Peak `PCANBasic.dll` (Windows), MacCAN `libPCBUSB.dylib`
 * (macOS), and Peak `libpcanbasic.so` (Linux).
 */
interface PcanBasicCAbi : Library {
    fun CAN_Initialize(channel: Short, btr0btr1: Short, hwType: Byte, ioPort: Int, interrupt: Short): Int
    fun CAN_Uninitialize(channel: Short): Int
    fun CAN_Reset(channel: Short): Int
    fun CAN_GetStatus(channel: Short): Int
    fun CAN_Read(channel: Short, messageBuffer: TPCANMsgStruct, timestampBuffer: Pointer?): Int
    fun CAN_Write(channel: Short, messageBuffer: TPCANMsgStruct): Int
    fun CAN_FilterMessages(channel: Short, fromId: Int, toId: Int, mode: Byte): Int
    fun CAN_GetValue(channel: Short, parameter: Byte, buffer: Pointer, bufferLength: Int): Int
    fun CAN_SetValue(channel: Short, parameter: Byte, buffer: Pointer, bufferLength: Int): Int
}

/** Windows `PCANBasic.dll` uses `__stdcall` on x86 and standard Win64 ABI on x64. */
interface WinPcanBasicCAbi : PcanBasicCAbi, StdCallLibrary

/** Raw CAN message returned by [PcanBackend.read]. */
data class PcanRawMessage(
    val id: Int,
    val msgType: Int,
    val data: ByteArray,
)

/**
 * Injectable backend over the native PCAN-Basic C API so [PcanTransport] is 100% unit-testable
 * without physical PEAK hardware.
 */
interface PcanBackend {
    val libraryName: String
    fun initialize(channel: Short, btr0btr1: Short): Int
    fun uninitialize(channel: Short): Int
    fun reset(channel: Short): Int
    fun write(channel: Short, id: Int, msgType: Byte, data: ByteArray): Int
    fun read(channel: Short): Pair<Int, PcanRawMessage?>
    fun setIntValue(channel: Short, parameter: Byte, value: Int): Int
    fun getIntValue(channel: Short, parameter: Byte): Pair<Int, Int>
    fun filterMessages(channel: Short, fromId: Int, toId: Int, mode: Byte): Int
}

class JnaPcanBackend(
    private val lib: PcanBasicCAbi,
    override val libraryName: String,
) : PcanBackend {

    override fun initialize(channel: Short, btr0btr1: Short): Int =
        lib.CAN_Initialize(channel, btr0btr1, 0, 0, 0)

    override fun uninitialize(channel: Short): Int = lib.CAN_Uninitialize(channel)

    override fun reset(channel: Short): Int = lib.CAN_Reset(channel)

    override fun write(channel: Short, id: Int, msgType: Byte, data: ByteArray): Int {
        val msg = TPCANMsgStruct()
        msg.ID = id
        msg.MSGTYPE = msgType
        val len = data.size.coerceIn(0, 8)
        msg.LEN = len.toByte()
        data.copyInto(msg.DATA, 0, 0, len)
        return lib.CAN_Write(channel, msg)
    }

    private val readLock = Any()
    private val readMsg = TPCANMsgStruct()

    override fun read(channel: Short): Pair<Int, PcanRawMessage?> = synchronized(readLock) {
        val status = lib.CAN_Read(channel, readMsg, null)
        if (status != PcanTransport.PCAN_ERROR_OK) {
            return status to null
        }
        val len = (readMsg.LEN.toInt() and 0xFF).coerceIn(0, 8)
        return status to PcanRawMessage(
            id = readMsg.ID,
            msgType = readMsg.MSGTYPE.toInt() and 0xFF,
            data = readMsg.DATA.copyOf(len),
        )
    }

    override fun setIntValue(channel: Short, parameter: Byte, value: Int): Int {
        val ref = IntByReference(value)
        return lib.CAN_SetValue(channel, parameter, ref.pointer, 4)
    }

    override fun getIntValue(channel: Short, parameter: Byte): Pair<Int, Int> {
        val ref = IntByReference(0)
        val status = lib.CAN_GetValue(channel, parameter, ref.pointer, 4)
        return status to ref.value
    }

    override fun filterMessages(channel: Short, fromId: Int, toId: Int, mode: Byte): Int =
        lib.CAN_FilterMessages(channel, fromId, toId, mode)
}

/**
 * Cross-platform PEAK PCAN-USB transport calling native PCAN-Basic C libraries directly via JNA:
 * - **Windows:** Peak's stock `PCANBasic.dll` (installed by Peak's standard PCAN-USB driver — no
 *   separate `PCANBasic_JNI.dll` bridge needed!)
 * - **macOS:** MacCAN's `libPCBUSB.dylib` (https://www.mac-can.com)
 * - **Linux:** Peak's `libpcanbasic.so`
 */
class PcanTransport(
    private val backendProvider: () -> PcanBackend? = { loadNativeBackend() },
) : CanTransport {

    private var backend: PcanBackend? = null
    private var config: CanConfig? = null
    private var activeChannel: Short = PcanChannel.USB1.handle
    private var _isOpen = false

    override suspend fun open(config: CanConfig) {
        this.config = config
        val api = backendProvider()
            ?: throw PcanException(missingDriverMessage())

        val channel = PcanChannel.fromId(config.pcanChannel.ifBlank { config.portName })
        activeChannel = channel.handle
        val btr0btr1 = bitrateToBtr0Btr1(config.bitrate)

        val status = api.initialize(activeChannel, btr0btr1)
        if (status != PCAN_ERROR_OK) {
            throw PcanException(
                "PCAN ${channel.displayName} initialize failed: ${formatStatus(status)}" +
                    if (status == PCAN_ERROR_INITIALIZE) " (channel already in use by another app?)" else ""
            )
        }

        backend = api
        _isOpen = true

        // Enable Bus-Off Auto-Reset so transient CAN bus noise never wedges the adapter (best-effort)
        runCatching { api.setIntValue(activeChannel, PCAN_BUSOFF_AUTORESET, PCAN_PARAMETER_ON) }

        // Restrict hardware RX acceptance filter strictly to ECU rxId so 1000+ fps powertrain
        // broadcast traffic doesn't flood the receive queue (best-effort; software filter also runs).
        val rxId = config.rxId
        runCatching {
            val mode = if (rxId > 0x7FF) PCAN_MODE_EXTENDED else PCAN_MODE_STANDARD
            val closed = api.setIntValue(activeChannel, PCAN_MESSAGE_FILTER, PCAN_FILTER_CLOSE)
            if (closed == PCAN_ERROR_OK) {
                val filtered = api.filterMessages(activeChannel, rxId, rxId, mode)
                if (filtered != PCAN_ERROR_OK) {
                    // Re-open filter if the driver (e.g. older PCBUSB) rejected narrow range filtering
                    api.setIntValue(activeChannel, PCAN_MESSAGE_FILTER, PCAN_FILTER_OPEN)
                }
            }
        }

        // Flush any stale frames accumulated during initialization
        runCatching { api.reset(activeChannel) }
    }

    override suspend fun sendFrame(id: Int, data: ByteArray) {
        val api = backend ?: throw PcanException("PCAN not initialized")
        val msgType = if (id > 0x7FF) PCAN_MESSAGE_EXTENDED else PCAN_MESSAGE_STANDARD
        val status = api.write(activeChannel, id, msgType, data)
        if (status != PCAN_ERROR_OK) {
            throw PcanException("PCAN Write failed: ${formatStatus(status)}")
        }
    }

    override suspend fun receiveFrame(timeout: Long): CanFrame? {
        val api = backend ?: throw PcanException("PCAN not initialized")
        val clampedTimeoutMs = maxOf(1L, timeout)
        val deadline = System.currentTimeMillis() + clampedTimeoutMs
        // Avoid Windows's ~15.6 ms timer quantum on 1–6 ms CAN replies (including Bosch MED17's
        // 2-cycle BasSvrAppl_RdSg search) by fast-polling the native PCAN USB driver up to 10 ms
        // before parking with delay(1).
        val fastPollWindowNs = if (api is JnaPcanBackend) {
            minOf(FAST_POLL_WINDOW_NS, clampedTimeoutMs * 1_000_000L)
        } else {
            0L
        }
        val startNs = System.nanoTime()

        while (true) {
            currentCoroutineContext().ensureActive()
            val (status, msg) = api.read(activeChannel)
            when {
                status == PCAN_ERROR_OK && msg != null -> {
                    val ignoreMask = PCAN_MESSAGE_RTR.toInt() or PCAN_MESSAGE_ERRFRAME or PCAN_MESSAGE_STATUS
                    if ((msg.msgType and ignoreMask) != 0) continue

                    val rxId = config?.rxId
                    if (rxId == null || msg.id == rxId) {
                        return CanFrame(msg.id, msg.data)
                    }
                }
                status == PCAN_ERROR_QRCVEMPTY || isRecoverableBusWarning(status) -> {
                    if (System.currentTimeMillis() >= deadline) return null
                    val elapsedNs = System.nanoTime() - startNs
                    if (fastPollWindowNs > 0L && elapsedNs < fastPollWindowNs) {
                        val stepNs = minOf(fastPollWindowNs - elapsedNs, FAST_POLL_STEP_NS)
                        val spinStartNs = System.nanoTime()
                        while (System.nanoTime() - spinStartNs < stepNs) {
                            Thread.onSpinWait()
                        }
                    } else {
                        delay(1)
                    }
                }
                else -> {
                    throw PcanException("PCAN Read failed: ${formatStatus(status)}")
                }
            }
        }
    }

    override fun flushRx() {
        val api = backend ?: return
        if (!_isOpen) return
        // Non-blocking drain of any stale RX frames sitting in the hardware queue before a new request
        var drained = 0
        while (drained < 256) {
            val (status, _) = api.read(activeChannel)
            if (status == PCAN_ERROR_QRCVEMPTY || status != PCAN_ERROR_OK) break
            drained++
        }
    }

    override fun close() {
        if (_isOpen) {
            runCatching { backend?.uninitialize(activeChannel) }
            _isOpen = false
            backend = null
        }
    }

    companion object {
        private const val FAST_POLL_WINDOW_NS: Long = 10_000_000L
        private const val FAST_POLL_STEP_NS: Long = 100_000L

        // PCAN-Basic status codes (`PCANBasic.h` / `PCBUSB.h`)
        const val PCAN_ERROR_OK: Int = 0x00000
        const val PCAN_ERROR_XMTFULL: Int = 0x00001
        const val PCAN_ERROR_OVERRUN: Int = 0x00002
        const val PCAN_ERROR_BUSLIGHT: Int = 0x00004
        const val PCAN_ERROR_BUSHEAVY: Int = 0x00008
        const val PCAN_ERROR_BUSOFF: Int = 0x00010
        const val PCAN_ERROR_QRCVEMPTY: Int = 0x00020
        const val PCAN_ERROR_QOVERRUN: Int = 0x00040
        const val PCAN_ERROR_QXMTFULL: Int = 0x00080
        const val PCAN_ERROR_NODRIVER: Int = 0x00200
        const val PCAN_ERROR_INITIALIZE: Int = 0x40000

        // PCAN-Basic parameters
        const val PCAN_MESSAGE_FILTER: Byte = 0x04
        const val PCAN_BUSOFF_AUTORESET: Byte = 0x07
        const val PCAN_CHANNEL_CONDITION: Byte = 0x0D

        // Parameter values
        const val PCAN_PARAMETER_ON: Int = 0x01
        const val PCAN_FILTER_CLOSE: Int = 0x00
        const val PCAN_FILTER_OPEN: Int = 0x01
        const val PCAN_CHANNEL_UNAVAILABLE: Int = 0x00
        const val PCAN_CHANNEL_AVAILABLE: Int = 0x01
        const val PCAN_CHANNEL_OCCUPIED: Int = 0x02
        const val PCAN_CHANNEL_PCANVIEW: Int = 0x03

        // Message types & filter modes
        const val PCAN_MESSAGE_STANDARD: Byte = 0x00
        const val PCAN_MESSAGE_RTR: Byte = 0x01
        const val PCAN_MESSAGE_EXTENDED: Byte = 0x02
        const val PCAN_MESSAGE_ERRFRAME: Int = 0x40
        const val PCAN_MESSAGE_STATUS: Int = 0x80
        const val PCAN_MODE_STANDARD: Byte = 0x00
        const val PCAN_MODE_EXTENDED: Byte = 0x02

        // BTR0/BTR1 bitrate register codes
        const val PCAN_BAUD_1M: Short = 0x0014
        const val PCAN_BAUD_500K: Short = 0x001C
        const val PCAN_BAUD_250K: Short = 0x011C
        const val PCAN_BAUD_125K: Short = 0x031C
        const val PCAN_BAUD_100K: Short = 0x432F
        const val PCAN_BAUD_50K: Short = 0x472F
        const val PCAN_BAUD_20K: Short = 0x532F
        const val PCAN_BAUD_10K: Short = 0x672F

        fun bitrateToBtr0Btr1(bitrate: Int): Short = when (bitrate) {
            1_000_000 -> PCAN_BAUD_1M
            500_000 -> PCAN_BAUD_500K
            250_000 -> PCAN_BAUD_250K
            125_000 -> PCAN_BAUD_125K
            100_000 -> PCAN_BAUD_100K
            50_000 -> PCAN_BAUD_50K
            20_000 -> PCAN_BAUD_20K
            10_000 -> PCAN_BAUD_10K
            else -> PCAN_BAUD_500K
        }

        fun isRecoverableBusWarning(status: Int): Boolean {
            val mask = PCAN_ERROR_OVERRUN or PCAN_ERROR_QOVERRUN or PCAN_ERROR_BUSLIGHT or PCAN_ERROR_BUSHEAVY
            return status != 0 && (status and mask.inv()) == 0
        }

        fun formatStatus(status: Int): String {
            val name = when (status) {
                PCAN_ERROR_OK -> "PCAN_ERROR_OK"
                PCAN_ERROR_XMTFULL -> "PCAN_ERROR_XMTFULL"
                PCAN_ERROR_OVERRUN -> "PCAN_ERROR_OVERRUN"
                PCAN_ERROR_BUSLIGHT -> "PCAN_ERROR_BUSLIGHT"
                PCAN_ERROR_BUSHEAVY -> "PCAN_ERROR_BUSHEAVY"
                PCAN_ERROR_BUSOFF -> "PCAN_ERROR_BUSOFF"
                PCAN_ERROR_QRCVEMPTY -> "PCAN_ERROR_QRCVEMPTY"
                PCAN_ERROR_QOVERRUN -> "PCAN_ERROR_QOVERRUN"
                PCAN_ERROR_QXMTFULL -> "PCAN_ERROR_QXMTFULL"
                PCAN_ERROR_NODRIVER -> "PCAN_ERROR_NODRIVER"
                PCAN_ERROR_INITIALIZE -> "PCAN_ERROR_INITIALIZE"
                else -> "PCAN_STATUS"
            }
            return "$name (0x${String.format(Locale.ROOT, "%X", status)})"
        }

        fun missingDriverMessage(osName: String = System.getProperty("os.name").orEmpty()): String {
            val lower = osName.lowercase(Locale.ROOT)
            return when {
                lower.contains("win") ->
                    "Peak PCANBasic.dll not found. Install the PEAK-System PCAN-USB driver package " +
                        "(https://www.peak-system.com/Drivers.523.0.html) — PCANBasic.dll is installed into System32 automatically."
                lower.contains("mac") ->
                    "MacCAN libPCBUSB.dylib not found. Install the free MacCAN PCBUSB driver " +
                        "(https://www.mac-can.com) to /usr/local/lib/libPCBUSB.dylib for PCAN-USB on macOS."
                else ->
                    "Peak libpcanbasic.so not found. Install the Peak PCAN-Basic Linux library " +
                        "(https://www.peak-system.com) onto LD_LIBRARY_PATH or /usr/lib."
            }
        }

        @Volatile
        private var cachedBackend: PcanBackend? = null

        /**
         * Loads the native PCAN-Basic library directly via JNA for the current OS.
         * Never throws — returns `null` if no driver library is installed yet.
         */
        fun loadNativeBackend(): PcanBackend? {
            cachedBackend?.let { return it }
            val os = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)

            val loaded: PcanBackend? = when {
                os.contains("win") -> {
                    val appData = System.getenv("APPDATA")
                    val winCandidates = buildList {
                        add("PCANBasic")
                        add("${System.getenv("SystemRoot") ?: "C:\\Windows"}\\System32\\PCANBasic.dll")
                        add(File(System.getProperty("user.dir"), "PCANBasic.dll").absolutePath)
                        if (!appData.isNullOrBlank()) {
                            add(File(appData, "MxT\\PCANBasic.dll").absolutePath)
                        }
                    }
                    loadFirstWindows(winCandidates)
                }
                os.contains("mac") -> loadFirstPosix(
                    listOf(
                        "PCBUSB",
                        "/usr/local/lib/libPCBUSB.dylib",
                        "/opt/homebrew/lib/libPCBUSB.dylib",
                        File(System.getProperty("user.home"), "Library/Application Support/MxT/libPCBUSB.dylib").absolutePath,
                    )
                )
                else -> loadFirstPosix(
                    listOf(
                        "pcanbasic",
                        "/usr/lib/libpcanbasic.so",
                        "/usr/local/lib/libpcanbasic.so",
                    )
                )
            }

            if (loaded != null) cachedBackend = loaded
            return loaded
        }

        private fun loadFirstWindows(candidates: List<String>): PcanBackend? {
            for (name in candidates) {
                try {
                    val lib = Native.load(name, WinPcanBasicCAbi::class.java)
                    return JnaPcanBackend(lib, File(name).name)
                } catch (_: Throwable) {
                }
            }
            return null
        }

        private fun loadFirstPosix(candidates: List<String>): PcanBackend? {
            for (name in candidates) {
                try {
                    val lib = Native.load(name, PcanBasicCAbi::class.java)
                    return JnaPcanBackend(lib, File(name).name)
                } catch (_: Throwable) {
                }
            }
            return null
        }

        /** Probes driver availability AND all 8 USB PCAN channels (`PCAN_USBBUS1..8`). */
        fun inspectEnvironment(backendProvider: () -> PcanBackend? = { loadNativeBackend() }): PcanEnvironmentStatus {
            val api = backendProvider()
                ?: return PcanEnvironmentStatus(
                    driverLoaded = false,
                    libraryName = null,
                    channels = emptyList(),
                    hintMessage = missingDriverMessage(),
                )

            val infos = PcanChannel.entries.map { ch ->
                val (status, cond) = runCatching { api.getIntValue(ch.handle, PCAN_CHANNEL_CONDITION) }
                    .getOrDefault(PCAN_ERROR_NODRIVER to PCAN_CHANNEL_UNAVAILABLE)
                val state = if (status != PCAN_ERROR_OK) {
                    PcanChannelState.UNAVAILABLE
                } else {
                    when (cond) {
                        PCAN_CHANNEL_AVAILABLE -> PcanChannelState.AVAILABLE
                        PCAN_CHANNEL_PCANVIEW -> PcanChannelState.PCANVIEW
                        PCAN_CHANNEL_OCCUPIED -> PcanChannelState.OCCUPIED
                        else -> PcanChannelState.UNAVAILABLE
                    }
                }
                PcanChannelInfo(ch, state)
            }

            val connected = infos.filter { it.state != PcanChannelState.UNAVAILABLE }
            val hint = when {
                connected.any { it.isConnectable } -> {
                    val readyList = connected.filter { it.isConnectable }.joinToString(", ") { "${it.channel.displayName} (${it.state.label})" }
                    "PEAK driver (${api.libraryName}) loaded · Detected: $readyList"
                }
                connected.isNotEmpty() -> {
                    val busyList = connected.joinToString(", ") { "${it.channel.displayName} (${it.state.label})" }
                    "PEAK driver (${api.libraryName}) loaded · $busyList — close other CAN apps or pick another channel."
                }
                else ->
                    "PEAK driver (${api.libraryName}) loaded · No PCAN-USB adapter detected yet. Plug in adapter and click Refresh."
            }

            return PcanEnvironmentStatus(
                driverLoaded = true,
                libraryName = api.libraryName,
                channels = infos,
                hintMessage = hint,
            )
        }

        fun isAvailable(): Boolean = loadNativeBackend() != null
    }
}

class PcanException(message: String, cause: Throwable? = null) : Exception(message, cause)
