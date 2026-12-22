package com.snapbridge.receiver

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/** Compares two dotted version names such as "1.0" and "1.10". */
fun compareVersions(a: String, b: String): Int {
    fun parts(text: String): List<Int> =
        text.trim().split(".", "-").mapNotNull { it.trim().toIntOrNull() }

    val left = parts(a)
    val right = parts(b)
    val count = maxOf(left.size, right.size)
    for (i in 0 until count) {
        val l = left.getOrElse(i) { 0 }
        val r = right.getOrElse(i) { 0 }
        if (l != r) return if (l > r) 1 else -1
    }
    return 0
}

/**
 * Checks the android-receiver-latest release on GitHub for a newer package,
 * downloads it, checks its size and SHA-256, and opens the Android installer.
 * Version names decide when an update is needed, so a rebuild with the same
 * version does not force an update.
 */
class AppUpdater(
    private val activity: Activity,
    private val localBuildId: String,
    private val localVersion: String,
    private val listener: Listener
) {
    interface Listener {
        /** GitHub has a newer version than this app. */
        fun onUpdateAvailable(version: String, notes: List<String>)

        /** GitHub now has the same version as this app. */
        fun onUpToDate()

        /** Download progress in percent. Null when the size is not known yet. */
        fun onDownloadProgress(percent: Int?)

        /** The installer needs the "install unknown apps" permission first. */
        fun onInstallPermissionNeeded()

        /** The Android installer is opening. */
        fun onInstalling()

        /** The update cannot continue. The message is ready to show. */
        fun onUpdateFailed(message: String)
    }

    companion object {
        private const val TAG = "SnapBridgeReceiver"
        private const val RELEASE_INFO_URL =
            "https://github.com/zaidkhan005/snapbridge/releases/download/android-receiver-latest/release.json"
        private const val PACKAGE_URL =
            "https://github.com/zaidkhan005/snapbridge/releases/download/android-receiver-latest/SnapBridge-Receiver.apk"
        const val RELEASE_PAGE_URL =
            "https://github.com/zaidkhan005/snapbridge/releases/tag/android-receiver-latest"
        const val CHECK_INTERVAL_MS = 2 * 60 * 1000L
    }

    private data class ReleaseInfo(
        val version: String,
        val buildId: String,
        val size: Long,
        val sha256: String,
        val notes: List<String>
    )

    var updateRequired = false
        private set

    private var checking = false
    private var downloading = false
    private var pendingFile: File? = null
    private var checkCall: Call? = null
    private var downloadCall: Call? = null
    private var remoteSize = -1L
    private var remoteSha256 = ""

    private val checkClient: OkHttpClient = OkHttpClient.Builder()
        .cache(null)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    private val downloadClient: OkHttpClient = OkHttpClient.Builder()
        .cache(null)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    /** Source builds have no build id. Do not block them. */
    private val canCheck: Boolean
        get() = localBuildId.isNotEmpty() && localBuildId != "dev"

    /** Call when an earlier run already found a newer version on GitHub. */
    fun markUpdateRequired() {
        if (canCheck) updateRequired = true
    }

    /** Fetches release.json from the android-receiver-latest release. */
    fun check() {
        if (!canCheck || checking || downloading) return
        checking = true
        val stamp = System.currentTimeMillis()
        val request = try {
            Request.Builder()
                .url("$RELEASE_INFO_URL?ts=$stamp")
                .header("Cache-Control", "no-cache")
                .build()
        } catch (e: Exception) {
            checking = false
            return
        }
        val call = checkClient.newCall(request)
        checkCall = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                checking = false
                if (!call.isCanceled()) Log.w(TAG, "Update check failed", e)
            }

            override fun onResponse(call: Call, response: Response) {
                checking = false
                val body = try {
                    if (response.isSuccessful) response.body?.string().orEmpty() else ""
                } catch (e: Exception) {
                    ""
                } finally {
                    response.close()
                }
                val info = parseReleaseInfo(body) ?: return
                if (info.version.isEmpty()) return
                if (compareVersions(info.version, localVersion) > 0) {
                    remoteSize = info.size
                    remoteSha256 = info.sha256
                    updateRequired = true
                    activity.runOnUiThread { listener.onUpdateAvailable(info.version, info.notes) }
                } else if (updateRequired) {
                    updateRequired = false
                    activity.runOnUiThread { listener.onUpToDate() }
                }
            }
        })
    }

    private fun parseReleaseInfo(body: String): ReleaseInfo? {
        if (body.isBlank()) return null
        return try {
            val json = JSONObject(body)
            val notes = mutableListOf<String>()
            val array = json.optJSONArray("notes")
            if (array != null) {
                for (i in 0 until array.length()) {
                    val note = array.optString(i, "").trim()
                    if (note.isNotEmpty()) notes.add(note)
                }
            }
            ReleaseInfo(
                version = json.optString("version", "").trim(),
                buildId = json.optString("buildId", "").trim(),
                size = json.optLong("size", -1L),
                sha256 = json.optString("sha256", "").trim().lowercase(),
                notes = notes
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not read release info", e)
            null
        }
    }

    /** True when the package is downloaded and waits for the installer. */
    fun hasPendingPackage(): Boolean = pendingFile != null

    /** Downloads the android-receiver-latest package, then opens the installer. */
    fun downloadUpdate() {
        if (downloading || !updateRequired) return
        downloading = true
        val stamp = System.currentTimeMillis()
        val request = try {
            Request.Builder()
                .url("$PACKAGE_URL?ts=$stamp")
                .header("Cache-Control", "no-cache")
                .build()
        } catch (e: Exception) {
            downloading = false
            fail(activity.getString(R.string.update_error_address))
            return
        }
        val call = downloadClient.newCall(request)
        downloadCall = call
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                downloading = false
                if (call.isCanceled()) return
                Log.w(TAG, "Update download failed", e)
                fail(activity.getString(R.string.update_error_download))
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.body
                if (!response.isSuccessful || body == null) {
                    val code = response.code
                    response.close()
                    downloading = false
                    fail(activity.getString(R.string.update_error_http, code))
                    return
                }

                val file = File(File(activity.cacheDir, "update"), "SnapBridge-Receiver.apk")
                try {
                    val dir = file.parentFile
                    if (dir != null && !dir.exists()) dir.mkdirs()
                    if (file.exists()) file.delete()
                    val total = body.contentLength()
                    var lastPercent = -1
                    body.byteStream().use { input ->
                        file.outputStream().use { output ->
                            val buffer = ByteArray(16 * 1024)
                            var written = 0L
                            while (true) {
                                if (call.isCanceled()) throw IOException("Canceled")
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                written += read
                                if (total > 0) {
                                    val percent = ((written * 100) / total).toInt().coerceIn(0, 100)
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        activity.runOnUiThread {
                                            if (!call.isCanceled()) listener.onDownloadProgress(percent)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    response.close()
                    downloading = false
                    if (file.exists()) file.delete()
                    if (call.isCanceled()) return
                    Log.w(TAG, "Could not save update package", e)
                    fail(activity.getString(R.string.update_error_save))
                    return
                }
                response.close()
                downloading = false
                if (file.length() <= 0L) {
                    if (file.exists()) file.delete()
                    fail(activity.getString(R.string.update_error_empty))
                    return
                }
                // Check the size and SHA-256 from release.json before install.
                if (remoteSize > 0 && file.length() != remoteSize) {
                    if (file.exists()) file.delete()
                    fail(activity.getString(R.string.update_error_verify))
                    return
                }
                if (remoteSha256.isNotEmpty() && sha256Hex(file) != remoteSha256) {
                    if (file.exists()) file.delete()
                    fail(activity.getString(R.string.update_error_verify))
                    return
                }
                pendingFile = file
                activity.runOnUiThread {
                    if (!call.isCanceled() && updateRequired) installPending()
                }
            }
        })
    }

    private fun sha256Hex(file: File): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Could not check update package", e)
            ""
        }
    }

    /**
     * Opens the Android installer for the downloaded package. When Android
     * blocks installs from this app, it opens the permission screen first.
     */
    fun installPending() {
        val file = pendingFile ?: return
        if (!updateRequired) return
        if (!file.exists() || file.length() <= 0L) {
            pendingFile = null
            listener.onUpdateFailed(activity.getString(R.string.update_error_empty))
            return
        }
        if (!activity.packageManager.canRequestPackageInstalls()) {
            listener.onInstallPermissionNeeded()
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                activity.startActivity(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not open install permission settings", e)
            }
            return
        }

        val uri: Uri = try {
            FileProvider.getUriForFile(activity, "${activity.packageName}.updates", file)
        } catch (e: Exception) {
            Log.w(TAG, "Could not share update package", e)
            listener.onUpdateFailed(activity.getString(R.string.update_error_installer))
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            activity.startActivity(intent)
            listener.onInstalling()
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the Android installer", e)
            listener.onUpdateFailed(activity.getString(R.string.update_error_installer))
        }
    }

    /** Cancels running network work. Safe to call more than once. */
    fun release() {
        checkCall?.cancel()
        downloadCall?.cancel()
        checkCall = null
        downloadCall = null
    }

    private fun fail(message: String) {
        activity.runOnUiThread { listener.onUpdateFailed(message) }
    }
}
