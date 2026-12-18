package com.plugfs.android

import android.app.Activity
import android.content.Intent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class StorageActivity : Activity() {
    private var message: String? = null

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val folder = StorageAccess.folder(this)
        val candidate = StorageAccess.current
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        layout.addView(TextView(this).apply {
            text = message ?: if (folder == null) "Choose a folder to share."
            else "Shared folder: ${android.provider.DocumentsContract.getTreeDocumentId(folder)}"
        })
        layout.addView(Button(this).apply {
            text = "Choose folder"
            setOnClickListener {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    GRANT_MODES or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                ), PICK_FOLDER)
            }
        })
        for (writable in listOf(false, true)) {
            val mode = if (writable) "read and write" else "read"
            layout.addView(Button(this).apply {
                text = "Allow $mode access for this USB connection"
                val hasWriteGrant = contentResolver.persistedUriPermissions.any { it.uri == folder && it.isWritePermission }
                isEnabled = folder != null && candidate != null && !candidate.authorized && (!writable || hasWriteGrant)
                setOnClickListener {
                    message = try {
                        if (StorageAccess.approve(this@StorageActivity, checkNotNull(candidate), checkNotNull(folder), writable)) {
                            "USB $mode access approved."
                        } else {
                            "Reconnect USB to approve access."
                        }
                    } catch (_: SecurityException) {
                        "Folder access expired. Choose the folder again."
                    } catch (_: StorageFailure) {
                        "Folder write access expired. Choose the folder again."
                    }
                    refresh()
                }
            })
        }
        layout.addView(Button(this).apply {
            text = "Share PlugFS workspace (read and write)"
            isEnabled = candidate != null && !candidate.authorized
            setOnClickListener {
                message = try {
                    if (StorageAccess.approveWorkspace(this@StorageActivity, checkNotNull(candidate))) {
                        "USB access approved for the private PlugFS workspace."
                    } else {
                        "Reconnect USB to approve access."
                    }
                } catch (_: java.io.IOException) {
                    "Could not open the PlugFS workspace."
                }
                refresh()
            }
        })
        layout.addView(Button(this).apply {
            text = "End USB access"
            isEnabled = candidate?.authorized == true
            setOnClickListener {
                endConnection()
                message = "USB access ended."
                refresh()
            }
        })
        layout.addView(Button(this).apply {
            text = "Revoke folder access"
            isEnabled = folder != null
            setOnClickListener {
                revoke()
                message = "Folder access revoked."
                refresh()
            }
        })
        setContentView(layout)
    }

    private fun endConnection() {
        StorageAccess.current?.let { connection ->
            val session = StorageAccess.end(connection)
            if (session != null) kotlin.concurrent.thread(name = "plugfs-revoke") { session.close() }
        }
    }

    private fun revoke() {
        endConnection()
        StorageAccess.folder(this)?.let { uri ->
            try {
                val grant = contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
                val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    (if (grant?.isWritePermission == true) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                contentResolver.releasePersistableUriPermission(uri, modes)
            } catch (_: SecurityException) {
                // Android already removed the grant.
            }
        }
    }

    @Deprecated("Platform activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_FOLDER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (!SafStorageTree.supported(uri)) {
            message = "Choose a folder on this device or an SD card."
            return
        }
        try {
            if (StorageAccess.folder(this) != uri) {
                if (StorageAccess.folder(this) != null) revoke()
            }
            val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                (if (data.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            contentResolver.takePersistableUriPermission(uri, modes)
            message = null
        } catch (_: SecurityException) {
            message = "Android did not grant persistent folder access."
        }
    }

    private companion object {
        const val GRANT_MODES = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        const val PICK_FOLDER = 1
    }
}
