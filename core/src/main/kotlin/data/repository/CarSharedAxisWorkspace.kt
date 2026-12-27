package data.repository

import data.adapter.FileBinWriteGateway
import data.adapter.WriteCommitObservable
import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.SharedAxisWorkspace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File

/**
 * Pure car-scoped in-memory [SharedAxisWorkspace].
 *
 * Scoped to one `CarScope`: automatically torn down when the car closes or switches, eliminating
 * both `SharedAxisPreferences` and `LdrpidOptimizerBridge` global singletons.
 *
 * Preserves Bug #13 identity + freshness-stamp semantics: a stored KFMIOP axis is tagged with
 * `(binPath, platform, kfmiopMapName)` and `(binLength, binModified)`. MxT's own committed draft
 * writes advance the stamp synchronously, so the axis survives them, while switching BINs, switching
 * KFMIOP definitions, or external file edits drop it.
 */
class CarSharedAxisWorkspace(
    private val calibration: CalibrationRepository? = null,
    private val binWriteGateway: BinWriteGateway? = null,
    private val platform: EcuPlatform = EcuPlatform.ME7,
    private val platformProvider: () -> EcuPlatform = { platform },
) : SharedAxisWorkspace, Closeable {

    private data class WorkspaceIdentity(
        val binPath: String,
        val platform: EcuPlatform,
        val kfmiopMapName: String?,
    )

    private data class WorkspaceStamp(
        val binLength: Long,
        val binModified: Long,
    )

    private data class ScopedValue<T>(
        val identity: WorkspaceIdentity,
        val stamp: WorkspaceStamp,
        val value: T,
        val tombstoned: Boolean = false,
    )

    private data class Revisioned<T>(
        val seq: Long,
        val entry: ScopedValue<T>?,
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var seqCounter = 0L
    private var lastObservedBinPath: String? = null

    private val _kfmiopY = MutableStateFlow<Revisioned<Array<Double>>>(Revisioned(0L, null))
    private val _kfmiopX = MutableStateFlow<Revisioned<Array<Double>>>(Revisioned(0L, null))

    override val kfmiopEditedYAxis: Flow<Array<Double>?> =
        _kfmiopY.map { availableAxisOrNull(it.entry) }

    override val kfmiopEditedXAxis: Flow<Array<Double>?> =
        _kfmiopX.map { availableAxisOrNull(it.entry) }

    @Volatile private var exportedKfldrl: Map3d? = null
    @Volatile private var exportedKfldimx: Map3d? = null

    private val commitListener: (FileBinWriteGateway.WriteCommitStamp) -> Unit = { commit ->
        onBinWriteCommitted(commit)
    }

    init {
        lastObservedBinPath = activeBinFile()?.path
        (binWriteGateway as? WriteCommitObservable)?.addWriteCommitListener(commitListener)
        if (calibration != null) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                calibration.state.collect { state ->
                    val currentBinPath = state.binFile?.takeIf { it.path.isNotEmpty() }?.absoluteFile?.path
                    synchronized(lock) {
                        val previousBin = lastObservedBinPath?.let(::File)
                        val binChanged = previousBin != null && currentBinPath != lastObservedBinPath
                        lastObservedBinPath = currentBinPath
                        when {
                            previousBin != null && state.firstDraftWrite?.moves(previousBin, state.binFile) == true ->
                                moveFirstDraftAxesLocked(previousBin)
                            binChanged -> tombstoneAllLocked()
                            else -> bumpAllLocked()
                        }
                    }
                }
            }
        }
    }

    private fun activeBinFile(): File? =
        calibration?.state?.value?.binFile?.takeIf { it.path.isNotEmpty() }?.absoluteFile

    private fun currentIdentity(): WorkspaceIdentity {
        val binPath = activeBinFile()?.path.orEmpty()
        val kfmiopName = calibration?.findMap(CalibrationMapSlot.KFMIOP)?.first?.tableName
        return WorkspaceIdentity(binPath = binPath, platform = platformProvider(), kfmiopMapName = kfmiopName)
    }

    private fun currentStamp(): WorkspaceStamp {
        val bin = activeBinFile()
        return WorkspaceStamp(
            binLength = if (bin != null && bin.isFile) bin.length() else 0L,
            binModified = if (bin != null && bin.isFile) bin.lastModified() else 0L,
        )
    }

    /** Null once the axis belongs to another BIN, family or KFMIOP map, or the BIN was changed outside MxT. */
    private fun availableAxisOrNull(stored: ScopedValue<Array<Double>>?): Array<Double>? = stored
        ?.takeIf { !it.tombstoned && (calibration == null || (it.identity == currentIdentity() && it.stamp == currentStamp())) }
        ?.value?.copyOf()

    private fun nextSeqLocked(): Long {
        seqCounter += 1L
        return seqCounter
    }

    private fun tombstoneAllLocked() {
        fun <T> mark(flow: MutableStateFlow<Revisioned<T>>) {
            val cur = flow.value.entry ?: return
            flow.value = Revisioned(nextSeqLocked(), cur.copy(tombstoned = true))
        }
        mark(_kfmiopY)
        mark(_kfmiopX)
    }

    private fun bumpAllLocked() {
        fun <T> bump(flow: MutableStateFlow<Revisioned<T>>) {
            val cur = flow.value.entry ?: return
            flow.value = Revisioned(nextSeqLocked(), cur)
        }
        bump(_kfmiopY)
        bump(_kfmiopX)
    }

    /**
     * Bug #13: synchronously advances any matching workspace stamps after an MxT-committed BIN write
     * so the axes survive MxT's own writes without racing concurrent publishers.
     */
    fun onBinWriteCommitted(commit: FileBinWriteGateway.WriteCommitStamp) {
        val writtenPath = commit.file.absoluteFile.path
        val preStamp = WorkspaceStamp(commit.preLength, commit.preModified)
        val postStamp = WorkspaceStamp(commit.postLength, commit.postModified)
        fun <T> rebase(flow: MutableStateFlow<Revisioned<T>>) {
            val stored = flow.value.entry ?: return
            if (stored.tombstoned) return
            if (stored.identity.binPath == writtenPath && stored.stamp == preStamp) {
                flow.value = Revisioned(nextSeqLocked(), stored.copy(stamp = postStamp))
            }
        }
        synchronized(lock) {
            rebase(_kfmiopY)
            rebase(_kfmiopX)
        }
    }

    /** Transfers only axes that still belong to the exact parent read by the first write. */
    private fun moveFirstDraftAxesLocked(source: File) {
        val targetIdentity = currentIdentity()
        val sourceIdentity = targetIdentity.copy(binPath = source.path)
        val sourceStamp = WorkspaceStamp(source.length(), source.lastModified())
        val draftStamp = currentStamp()
        fun <T> move(flow: MutableStateFlow<Revisioned<T>>) {
            val entry = flow.value.entry ?: return
            if (entry.tombstoned) return
            val moved = if (entry.identity == sourceIdentity && entry.stamp == sourceStamp) {
                entry.copy(identity = targetIdentity, stamp = draftStamp)
            } else {
                entry.copy(tombstoned = true)
            }
            flow.value = Revisioned(nextSeqLocked(), moved)
        }
        move(_kfmiopY)
        move(_kfmiopX)
    }

    /**
     * Bug #13: marks any waiting axis as tombstoned, so a later write by MxT does not bring it back.
     */
    fun clear() {
        synchronized(lock) {
            tombstoneAllLocked()
        }
    }

    /** Explicitly clears every workspace slot back to `null`. */
    fun reset() {
        synchronized(lock) {
            _kfmiopY.value = Revisioned(nextSeqLocked(), null)
            _kfmiopX.value = Revisioned(nextSeqLocked(), null)
        }
    }

    override fun setKfmiopEditedYAxis(axis: Array<Double>?) {
        synchronized(lock) {
            val entry = axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) }
            _kfmiopY.value = Revisioned(nextSeqLocked(), entry)
        }
    }

    override fun setKfmiopEditedXAxis(axis: Array<Double>?) {
        synchronized(lock) {
            val entry = axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) }
            _kfmiopX.value = Revisioned(nextSeqLocked(), entry)
        }
    }

    override fun exportLdrpidKfldrl(map: Map3d) {
        exportedKfldrl = Map3d(map)
    }

    override fun exportLdrpidKfldimx(map: Map3d) {
        exportedKfldimx = Map3d(map)
    }

    override fun importLdrpidKfldrl(): Map3d? {
        val v = exportedKfldrl
        exportedKfldrl = null
        return v
    }

    override fun peekLdrpidKfldrl(): Map3d? = exportedKfldrl

    override fun importLdrpidKfldimx(): Map3d? {
        val v = exportedKfldimx
        exportedKfldimx = null
        return v
    }

    override fun peekLdrpidKfldimx(): Map3d? = exportedKfldimx

    override fun clearLdrpidTransfer() {
        exportedKfldrl = null
        exportedKfldimx = null
    }

    @Volatile
    var isClosed: Boolean = false
        private set

    override fun close() {
        isClosed = true
        (binWriteGateway as? WriteCommitObservable)?.removeWriteCommitListener(commitListener)
        scope.cancel()
    }
}
