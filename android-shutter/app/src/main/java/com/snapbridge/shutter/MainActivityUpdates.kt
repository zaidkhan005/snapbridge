package com.snapbridge.shutter

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.ZoomState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

enum class UpdateStage { NONE, READY, DOWNLOADING, NEEDS_PERMISSION, INSTALLING, FAILED }

fun MainActivity.setupUpdateOverlay() {
    updateOverlay = findViewById(R.id.updateOverlay)
    updateMessage = findViewById(R.id.updateMessage)
    updateNotesView = findViewById(R.id.updateNotes)
    updateProgress = findViewById(R.id.updateProgress)
    updateButton = findViewById(R.id.updateButton)
    updateError = findViewById(R.id.updateError)
    updateButton.setOnClickListener {
        if (updater.hasPendingPackage()) {
            updater.installPending()
        } else {
            applyUpdateStage(UpdateStage.DOWNLOADING)
            updateProgress.isIndeterminate = true
            updater.downloadUpdate()
        }
    }

    val localVersion = getString(R.string.app_version)
    updater = AppUpdater(this, getString(R.string.build_id), localVersion, object : AppUpdater.Listener {
        override fun onUpdateAvailable(version: String, notes: List<String>) {
            if (isFinishing || isDestroyed) return
            sharedPrefs.edit().putString(MainActivity.PREF_REQUIRED_VERSION, version).apply()
            remoteVersion = version
            updateNotes = notes
            if (updateStage == UpdateStage.NONE) {
                showUpdateOverlay()
            } else {
                applyUpdateStage(updateStage)
            }
        }

        override fun onUpToDate() {
            if (isFinishing || isDestroyed) return
            sharedPrefs.edit().remove(MainActivity.PREF_REQUIRED_VERSION).apply()
            remoteVersion = ""
            updateNotes = emptyList()
            if (updateStage != UpdateStage.NONE) {
                hideUpdateOverlay()
            }
        }

        override fun onDownloadProgress(percent: Int?) {
            if (isFinishing || isDestroyed) return
            if (updateStage != UpdateStage.DOWNLOADING) return
            if (percent == null) {
                updateProgress.isIndeterminate = true
            } else {
                updateProgress.isIndeterminate = false
                updateProgress.progress = percent
            }
        }

        override fun onInstallPermissionNeeded() {
            if (isFinishing || isDestroyed) return
            applyUpdateStage(UpdateStage.NEEDS_PERMISSION)
        }

        override fun onInstalling() {
            if (isFinishing || isDestroyed) return
            applyUpdateStage(UpdateStage.INSTALLING)
        }

        override fun onUpdateFailed(message: String) {
            if (isFinishing || isDestroyed) return
            applyUpdateStage(UpdateStage.FAILED)
            updateError.text = message
            updateError.visibility = View.VISIBLE
        }
    })

    // An earlier run already found a newer version on GitHub. Block right away.
    val localBuild = getString(R.string.build_id)
    val savedVersion = sharedPrefs.getString(MainActivity.PREF_REQUIRED_VERSION, null)?.takeIf { it.isNotEmpty() }
    if (localBuild.isNotEmpty() && localBuild != "dev" && savedVersion != null) {
        if (compareVersions(savedVersion, localVersion) > 0) {
            remoteVersion = savedVersion
            updater.markUpdateRequired()
            showUpdateOverlay()
        } else {
            sharedPrefs.edit().remove(MainActivity.PREF_REQUIRED_VERSION).apply()
        }
    }
}

fun MainActivity.showUpdateOverlay() {
    stopDiscovery()
    updateOverlay.visibility = View.VISIBLE
    applyUpdateStage(UpdateStage.READY)
}

fun MainActivity.hideUpdateOverlay() {
    applyUpdateStage(UpdateStage.NONE)
    if (hasCameraPermission()) {
        permissionPanel.visibility = View.GONE
        startCameraIfNeeded()
    } else {
        updatePermissionPanel()
    }
    startDiscovery()
}

fun MainActivity.applyUpdateStage(stage: UpdateStage) {
    updateStage = stage
    updateOverlay.visibility = View.VISIBLE
    updateMessage.text = if (remoteVersion.isNotEmpty()) {
        getString(R.string.update_message_version, remoteVersion)
    } else {
        getString(R.string.update_message)
    }
    updateNotesView.text = updateNotes.joinToString("\n") { "• $it" }
    updateNotesView.visibility = if (updateNotes.isEmpty()) View.GONE else View.VISIBLE
    updateError.visibility = View.GONE
    when (stage) {
        UpdateStage.NONE -> {
            updateOverlay.visibility = View.GONE
        }

        UpdateStage.READY -> {
            updateProgress.visibility = View.GONE
            updateButton.text = getString(R.string.update_now)
            updateButton.isEnabled = true
        }

        UpdateStage.DOWNLOADING -> {
            updateProgress.visibility = View.VISIBLE
            updateButton.text = getString(R.string.update_downloading)
            updateButton.isEnabled = false
        }

        UpdateStage.NEEDS_PERMISSION -> {
            updateMessage.text = getString(R.string.update_allow_install_message)
            updateProgress.visibility = View.GONE
            updateButton.text = getString(R.string.update_install)
            updateButton.isEnabled = true
        }

        UpdateStage.INSTALLING -> {
            updateMessage.text = getString(R.string.update_waiting_install_message)
            updateProgress.visibility = View.GONE
            updateButton.text = getString(R.string.update_install)
            updateButton.isEnabled = true
        }

        UpdateStage.FAILED -> {
            updateProgress.visibility = View.GONE
            updateButton.text = getString(R.string.update_try_again)
            updateButton.isEnabled = true
        }
    }
}

fun MainActivity.startUpdateChecks() {
    updateHandler.removeCallbacks(updateTick)
    updateHandler.post(updateTick)
}

fun MainActivity.stopUpdateChecks() {
    updateHandler.removeCallbacks(updateTick)
}
