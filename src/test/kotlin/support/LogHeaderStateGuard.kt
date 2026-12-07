package support

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.preferences.logheaderdefinition.LogHeaderPreference
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.util.prefs.Preferences

/**
 * Whatever a test does to the log column names, the next test starts from what this one started from.
 *
 * Before each test the ME7 and MED17 enum values and the raw preference nodes holding them (the ME7 node,
 * and its `med17` child where it exists) are saved; after it they are put back directly: the enums first,
 * then the nodes key by key. Nothing goes through ProfileManager.applySettings: on code that still has the
 * shared-node collision that call is the bug, and a leftover `nmot` in the node would make later tests pass
 * or fail by their order. Picked up by JUnit's extension auto-detection (src/test/resources/META-INF).
 */
class LogHeaderStateGuardExtension : BeforeEachCallback, AfterEachCallback {
    private class Saved(
        val me7Enums: Map<Me7LogFileContract.Header, String>,
        val med17Enums: Map<Med17LogFileContract.Header, String>,
        val me7Node: Map<String, String>,
        val med17Node: Map<String, String>?,
    )

    private val key = ExtensionContext.Namespace.create(LogHeaderStateGuardExtension::class.java)

    override fun beforeEach(context: ExtensionContext) {
        val me7 = Preferences.userNodeForPackage(LogHeaderPreference::class.java)
        val saved = Saved(
            me7Enums = Me7LogFileContract.Header.entries.associateWith { it.header },
            med17Enums = Med17LogFileContract.Header.entries.associateWith { it.header },
            me7Node = read(me7),
            med17Node = if (me7.nodeExists(MED17_CHILD)) read(me7.node(MED17_CHILD)) else null,
        )
        context.getStore(key).put("saved", saved)
    }

    override fun afterEach(context: ExtensionContext) {
        val saved = context.getStore(key).remove("saved", Saved::class.java) ?: return
        saved.me7Enums.forEach { (h, v) -> h.header = v }
        saved.med17Enums.forEach { (h, v) -> h.header = v }
        val me7 = Preferences.userNodeForPackage(LogHeaderPreference::class.java)
        write(me7, saved.me7Node)
        if (me7.nodeExists(MED17_CHILD)) write(me7.node(MED17_CHILD), saved.med17Node ?: emptyMap())
    }

    private fun read(node: Preferences): Map<String, String> = node.keys().associateWith { node.get(it, "") }

    /** The node ends with exactly the saved keys (the migration marker is not a header and is left alone). */
    private fun write(node: Preferences, saved: Map<String, String>) {
        for (k in node.keys()) if (k !in saved && k != MIGRATION_MARKER) node.remove(k)
        for ((k, v) in saved) if (node.get(k, null) != v) node.put(k, v)
    }

    private companion object {
        const val MED17_CHILD = "med17"
        const val MIGRATION_MARKER = "splitFromSharedNode"
    }
}
