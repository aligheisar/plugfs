package com.plugfs.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.widget.TextView

class StorageActivity : Activity() {
    private var message: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private var shownComputer: String? = null
    private var shownConnection: StorageAccess.Connection? = null
    private var shownAuthorized = false
    private val connectionStatus = object : Runnable {
        override fun run() {
            val current = StorageAccess.current
            if (current !== shownConnection || current?.computer != shownComputer ||
                (current?.authorized == true) != shownAuthorized
            ) refresh()
            handler.postDelayed(this, 500)
        }
    }

    override fun onPause() {
        handler.removeCallbacks(connectionStatus)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        handler.post(connectionStatus)
    }

    private fun refresh() {
        val folder = StorageAccess.folder(this)
        val candidate = StorageAccess.current
        shownConnection = candidate
        shownComputer = candidate?.computer
        shownAuthorized = candidate?.authorized == true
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
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                ), PICK_FOLDER)
            }
        })
        layout.addView(Button(this).apply {
            text = "Allow read access for this USB connection"
            isEnabled = folder != null && candidate != null && !candidate.authorized
            setOnClickListener {
                message = try {
                    if (StorageAccess.approve(this@StorageActivity, checkNotNull(candidate), checkNotNull(folder))) {
                        "USB read access approved."
                    } else {
                        "Reconnect USB to approve access."
                    }
                } catch (_: SecurityException) {
                    "Folder access expired. Choose the folder again."
                }
                refresh()
            }
        })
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
            text = "Grant all-files access"
            isEnabled = !Environment.isExternalStorageManager()
            setOnClickListener {
                val settings = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                startActivity(settings)
            }
        })
        layout.addView(Button(this).apply {
            text = "Share phone storage for this USB connection (read and write)"
            isEnabled = Environment.isExternalStorageManager() && candidate != null && !candidate.authorized
            setOnClickListener {
                message = try {
                    if (StorageAccess.approveSharedStorage(checkNotNull(candidate))) {
                        "Phone storage is shared. The connected computer can change and delete shared files."
                    } else {
                        "Grant all-files access and reconnect USB."
                    }
                } catch (_: java.io.IOException) {
                    "Could not open phone storage."
                }
                refresh()
            }
        })
        val computer = candidate?.computer
        if (computer != null && Environment.isExternalStorageManager() && !candidate.authorized) {
            layout.addView(Button(this).apply {
                text = "Trust this computer for shared storage"
                setOnClickListener {
                    AlertDialog.Builder(this@StorageActivity)
                        .setTitle("Trust this computer?")
                        .setMessage("Compare this fingerprint with the PlugFS connection log on your computer. A matching computer can read and write shared storage on future USB connections.\n\n$computer")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Trust") { _, _ ->
                            message = try {
                                if (StorageAccess.trustComputer(this@StorageActivity, candidate, computer)) {
                                    "Computer trusted."
                                } else {
                                    "The USB connection changed. Reconnect and try again."
                                }
                            } catch (_: java.io.IOException) {
                                "Could not open phone storage."
                            }
                            refresh()
                        }.show()
                }
            })
        }
        if (StorageAccess.trustedComputer(this) != null) {
            layout.addView(Button(this).apply {
                text = "Forget trusted computer"
                setOnClickListener {
                    val session = StorageAccess.forgetComputer(this@StorageActivity)
                    if (session != null) kotlin.concurrent.thread(name = "plugfs-revoke") { session.close() }
                    message = "Computer forgotten."
                    refresh()
                }
            })
        }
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
        setContentView(ScrollView(this).apply { addView(layout) })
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
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            message = null
        } catch (_: SecurityException) {
            message = "Android did not grant persistent folder access."
        }
    }

    private companion object {
        const val PICK_FOLDER = 1
    }
}
