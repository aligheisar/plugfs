package com.plugfs.android

import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File

/** One approval window per physical v2 connection. Kept only in this process. */
internal object StorageAccess {
    class Connection internal constructor() {
        @Volatile
        internal var authorized = false
        @Volatile
        internal var computer: String? = null
        internal var remembered = false
        @Volatile
        internal var session: StorageSession? = null
    }

    private var workspaceSession: StorageSession? = null

    @Volatile
    var current: Connection? = null
        private set

    @Synchronized
    fun begin(): Connection = Connection().also {
        current?.authorized = false
        current = it
    }

    @Synchronized
    fun approve(context: Context, connection: Connection, uri: Uri): Boolean {
        if (current !== connection || connection.session != null) return false
        val tree = SafStorageTree(context.contentResolver, uri)
        tree.checkGrant()
        connection.session = StorageSession(tree) { connection.authorized }
        connection.authorized = true
        return true
    }

    @Synchronized
    fun approveWorkspace(context: Context, connection: Connection): Boolean {
        if (current !== connection || connection.session != null) return false
        // Finish a disconnected session's last mutation before handing the workspace to the next host.
        workspaceSession?.close()
        val tree = WorkspaceStorageTree(File(context.filesDir, "usb-workspace"))
        val session = StorageSession(tree, writable = true) { connection.authorized }
        workspaceSession = session
        connection.session = session
        connection.authorized = true
        return true
    }

    @Suppress("DEPRECATION")
    @Synchronized
    fun approveSharedStorage(connection: Connection): Boolean {
        if (current !== connection || connection.session != null || !Environment.isExternalStorageManager()) {
            return false
        }
        val tree = WorkspaceStorageTree(Environment.getExternalStorageDirectory(), Environment::isExternalStorageManager)
        connection.session = StorageSession(tree, writable = true) { connection.authorized }
        connection.authorized = true
        return true
    }

    @Synchronized
    fun verifiedComputer(context: Context, connection: Connection, fingerprint: String) {
        if (current !== connection) throw SecurityException("USB connection ended")
        connection.computer = fingerprint
        if (trustedComputer(context) == fingerprint && connection.session == null) {
            try {
                connection.remembered = approveSharedStorage(connection)
            } catch (_: java.io.IOException) {
                // Storage may be unavailable until Android unlocks it.
            }
        }
    }

    fun trustedComputer(context: Context): String? =
        context.getSharedPreferences("trusted-computer", Context.MODE_PRIVATE).getString("fingerprint", null)

    @Synchronized
    fun trustComputer(context: Context, connection: Connection, fingerprint: String): Boolean {
        if (connection.computer != fingerprint || !approveSharedStorage(connection)) return false
        connection.remembered = true
        context.getSharedPreferences("trusted-computer", Context.MODE_PRIVATE)
            .edit().putString("fingerprint", fingerprint).apply()
        return true
    }

    @Synchronized
    fun forgetComputer(context: Context): StorageSession? {
        context.getSharedPreferences("trusted-computer", Context.MODE_PRIVATE)
            .edit().remove("fingerprint").apply()
        return current?.takeIf { it.remembered }?.let(::end)
    }

    @Synchronized
    fun end(connection: Connection): StorageSession? {
        connection.authorized = false
        if (current === connection) current = null
        return connection.session.also { connection.session = null }
    }

    fun folder(context: Context): Uri? =
        context.contentResolver.persistedUriPermissions.firstOrNull {
            it.isReadPermission && SafStorageTree.supported(it.uri)
        }?.uri
}
