package com.plugfs.android

import android.content.Context
import android.net.Uri
import java.io.File

/** One approval window per physical v2 connection. Kept only in this process. */
internal object StorageAccess {
    class Connection internal constructor() {
        @Volatile
        internal var authorized = false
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
    fun approve(context: Context, connection: Connection, uri: Uri, writable: Boolean = false): Boolean {
        if (current !== connection || connection.session != null) return false
        val tree = SafStorageTree(context.contentResolver, uri)
        tree.checkGrant()
        if (writable) tree.checkWriteGrant()
        connection.session = StorageSession(tree, writable) { connection.authorized }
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
