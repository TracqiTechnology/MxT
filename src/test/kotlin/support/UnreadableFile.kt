package support

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock

/**
 * Makes a file one the app cannot read, on every OS the tests run on, and closes it again.
 *
 * Linux and macOS: the permission bits (`setReadable(false)`); [Unreadable.skipped] is true when the user
 * can read any file anyway (root), for the caller to turn into an assumption.
 *
 * Windows: `File.setReadable(false)` does nothing there, so an exclusive lock over the whole file is held
 * instead. Windows locks are mandatory: another handle's read of the locked bytes fails with an IOException
 * (the same failure the app meets for a file it may not read). The test must not pass by not exercising
 * anything, so the precondition is checked here: if reading the file still works while it is held, [make]
 * throws, and the test fails instead of silently covering nothing.
 */
object UnreadableFile {
    class Unreadable internal constructor(
        private val file: File,
        private val channel: RandomAccessFile?,
        private val lock: FileLock?,
    ) : AutoCloseable {
        /** True when the file is still readable by this user (permission bits do not stop this user). */
        val skipped: Boolean get() = channel == null && file.canRead()

        override fun close() {
            if (channel != null) {
                runCatching { lock?.release() }
                channel.close()
            } else {
                file.setReadable(true, false)
            }
        }
    }

    private val onWindows: Boolean get() = System.getProperty("os.name").startsWith("Windows")

    fun make(file: File): Unreadable {
        if (!onWindows) {
            file.setReadable(false, false)
            return Unreadable(file, null, null)
        }
        val raf = RandomAccessFile(file, "rw")
        val lock = raf.channel.lock()
        val stillReadable = runCatching { file.readBytes() }.isSuccess
        if (stillReadable) {
            Unreadable(file, raf, lock).close()
            throw AssertionError("the exclusive lock did not stop a read of ${file.name}: the test would cover nothing here")
        }
        return Unreadable(file, raf, lock)
    }
}
