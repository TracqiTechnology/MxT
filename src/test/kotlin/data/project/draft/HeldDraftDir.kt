package data.project.draft

import org.junit.jupiter.api.Assumptions
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files

/**
 * Makes `draft/` undeletable for a while, the way a reader holding it makes it on Windows, and lets go again.
 *
 * Windows: an open `FileInputStream` on draft.json (no FILE_SHARE_DELETE, so the delete fails while it is open).
 * Linux and macOS: the draft folder is made read-only, so no entry can be removed from it.
 */
internal class HeldDraftDir(private val dir: File) {
    private var stream: FileInputStream? = null
    private var held = false

    fun acquire() {
        if (onWindows) stream = FileInputStream(File(dir, "draft.json")) else dir.setWritable(false)
        held = true
    }

    fun release() {
        if (!held) return
        held = false
        if (onWindows) runCatching { stream?.close() } else dir.setWritable(true)
    }

    companion object {
        private val onWindows: Boolean get() = System.getProperty("os.name").startsWith("Windows")

        /** Skips the test where a read-only folder still lets this user delete (root); Windows holds a handle. */
        fun assumeItHolds() {
            if (onWindows) return
            val probe = Files.createTempDirectory("hold_probe_").toFile()
            try {
                File(probe, "x").writeText("x")
                probe.setWritable(false)
                val deletable = File(probe, "x").delete()
                Assumptions.assumeFalse(deletable, "this user can delete from a read-only folder")
            } finally {
                probe.setWritable(true)
                probe.deleteRecursively()
            }
        }
    }
}

/**
 * Runs [onRepoint] once, when Finish moves the car's working BIN onto the registered revision: after the
 * revision is registered, before `draft/` is removed. A test uses it to hold the folder (and, where it needs a
 * lost BIN, to remove the draft's BIN) at exactly that point of a real `Drafts.finish`.
 */
internal class RepointHook(private val inner: support.FakeDraftProjects) : DraftProjects by inner {
    @Volatile
    var onRepoint: (() -> Unit)? = null

    override fun setWorkingBin(carId: String, bin: File) {
        inner.setWorkingBin(carId, bin)
        val hook = onRepoint ?: return
        onRepoint = null
        hook()
    }
}
