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

data class CameraChoice(val id: String, val lensFacing: Int?, val label: String)

fun MainActivity.startCameraIfNeeded() {
    if (cameraBound || isFinishing || isDestroyed) return

    val providerFuture = ProcessCameraProvider.getInstance(this)
    providerFuture.addListener({
        if (isFinishing || isDestroyed || cameraBound) return@addListener
        try {
            val provider = providerFuture.get()
            if (cameraChoices.isEmpty()) {
                cameraChoices = buildCameraChoices(provider)
            }
            if (cameraChoices.isEmpty()) {
                showIndicator(getString(R.string.error_no_camera), IndicatorKind.ERROR)
                return@addListener
            }
            currentCameraIndex = preferredCameraIndex()
            bindCamera(provider, cameraChoices[currentCameraIndex])
        } catch (e: Exception) {
            Log.e(MainActivity.TAG, "Camera start failed", e)
            showIndicator(getString(R.string.error_camera_unavailable), IndicatorKind.ERROR)
        }
    }, mainThreadExecutor)
}

fun MainActivity.buildCameraChoices(provider: ProcessCameraProvider): List<CameraChoice> {
    val choices = mutableListOf<CameraChoice>()
    var backCount = 0
    var frontCount = 0
    var otherCount = 0

    for (info in provider.availableCameraInfos) {
        val cameraId = try {
            Camera2CameraInfo.from(info).cameraId
        } catch (e: Exception) {
            Log.w(MainActivity.TAG, "Could not read camera id", e)
            ""
        }
        val facing = info.lensFacing
        val label = when (facing) {
            CameraCharacteristics.LENS_FACING_BACK -> {
                backCount++
                if (backCount == 1) getString(R.string.camera_back)
                else getString(R.string.camera_back_n, backCount)
            }
            CameraCharacteristics.LENS_FACING_FRONT -> {
                frontCount++
                if (frontCount == 1) getString(R.string.camera_front)
                else getString(R.string.camera_front_n, frontCount)
            }
            else -> {
                otherCount++
                if (otherCount == 1) getString(R.string.camera_other)
                else getString(R.string.camera_other_n, otherCount)
            }
        }
        choices.add(CameraChoice(cameraId, facing, label))
    }

    // Back cameras first, then front, then other cameras.
    return choices.sortedBy {
        when (it.lensFacing) {
            CameraCharacteristics.LENS_FACING_BACK -> 0
            CameraCharacteristics.LENS_FACING_FRONT -> 1
            else -> 2
        }
    }
}

fun MainActivity.preferredCameraIndex(): Int {
    val backIndex = cameraChoices.indexOfFirst {
        it.lensFacing == CameraCharacteristics.LENS_FACING_BACK
    }
    return if (backIndex >= 0) backIndex else 0
}

fun MainActivity.bindCamera(provider: ProcessCameraProvider, choice: CameraChoice) {
    val preview = Preview.Builder()
        .build()
        .also { it.setSurfaceProvider(previewView.surfaceProvider) }

    val capture = ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        .setTargetRotation(previewView.display?.rotation ?: Surface.ROTATION_0)
        .build()

    provider.unbindAll()

    val bound = try {
        val selector = CameraSelector.Builder()
            .addCameraFilter { cameraInfos ->
                cameraInfos.filter { info ->
                    try {
                        Camera2CameraInfo.from(info).cameraId == choice.id
                    } catch (e: Exception) {
                        false
                    }
                }
            }
            .build()
        provider.bindToLifecycle(this, selector, preview, capture)
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not bind selected camera, using default", e)
        val fallback = when (choice.lensFacing) {
            CameraCharacteristics.LENS_FACING_FRONT -> CameraSelector.DEFAULT_FRONT_CAMERA
            else -> CameraSelector.DEFAULT_BACK_CAMERA
        }
        provider.bindToLifecycle(this, fallback, preview, capture)
    }

    camera = bound
    imageCapture = capture
    cameraBound = true
    torchEnabled = false
    flashButton.text = getString(R.string.flash_off)
    val hasFlash = try { bound.cameraInfo.hasFlashUnit() } catch (e: Exception) { false }
    flashButton.isEnabled = hasFlash
    flashButton.alpha = if (hasFlash) 1f else 0.45f
    observeZoom(bound)
    updateSwitchCameraButton()
}

fun MainActivity.updateSwitchCameraButton() {
    val enabled = cameraBound && cameraChoices.size > 1
    switchCameraButton.isEnabled = enabled
    switchCameraButton.alpha = if (enabled) 1f else 0.45f
}

fun MainActivity.switchCamera() {
    if (isSending) return
    if (cameraChoices.size < 2) {
        showIndicator(getString(R.string.camera_only_one), IndicatorKind.NEUTRAL)
        return
    }

    val nextIndex = (currentCameraIndex + 1) % cameraChoices.size
    val choice = cameraChoices[nextIndex]
    val providerFuture = ProcessCameraProvider.getInstance(this)
    providerFuture.addListener({
        if (isFinishing || isDestroyed) return@addListener
        try {
            val provider = providerFuture.get()
            currentCameraIndex = nextIndex
            bindCamera(provider, choice)
            zoomBar.progress = 0
            showIndicator(getString(R.string.camera_switched, choice.label), IndicatorKind.NEUTRAL)
        } catch (e: Exception) {
            Log.e(MainActivity.TAG, "Camera switch failed", e)
            showIndicator(getString(R.string.error_camera_unavailable), IndicatorKind.ERROR)
        }
    }, mainThreadExecutor)
}

fun MainActivity.observeZoom(bound: Camera) {
    zoomObserver?.let { observer -> zoomSource?.removeObserver(observer) }
    zoomObserver = null
    zoomSource = null

    zoomBar.progress = 0
    setZoomControlsEnabled(false)

    val live = bound.cameraInfo.zoomState
    val observer = Observer<ZoomState> { state -> updateZoomUi(state, bound) }
    zoomSource = live
    zoomObserver = observer
    live.observe(this, observer)
}

fun MainActivity.updateZoomUi(state: ZoomState?, bound: Camera) {
    val min = state?.minZoomRatio ?: 1f
    val max = state?.maxZoomRatio ?: 1f
    val supported = state != null && max > min + 0.01f
    setZoomControlsEnabled(supported)
    zoomLabel.text = getString(R.string.zoom_label, state?.zoomRatio ?: 1f)
}

fun MainActivity.setZoomControlsEnabled(enabled: Boolean) {
    val alpha = if (enabled) 1f else 0.45f
    zoomBar.isEnabled = enabled
    zoomBar.alpha = alpha
    zoomOutButton.isEnabled = enabled
    zoomOutButton.alpha = alpha
    zoomInButton.isEnabled = enabled
    zoomInButton.alpha = alpha
}

fun MainActivity.stepZoom(delta: Int) {
    if (!zoomBar.isEnabled) return
    val next = (zoomBar.progress + delta).coerceIn(0, zoomBar.max)
    zoomBar.progress = next
    camera?.cameraControl?.setLinearZoom(next / 100f)
}

fun MainActivity.setupFocus() {
    previewView.setOnTouchListener { view, event ->
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val control = camera?.cameraControl
            if (control != null) {
                try {
                    val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                    val action = FocusMeteringAction.Builder(
                        point,
                        FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                    )
                        .setAutoCancelDuration(3, TimeUnit.SECONDS)
                        .build()
                    control.startFocusAndMetering(action)
                } catch (e: Exception) {
                    Log.w(MainActivity.TAG, "Tap-to-focus failed", e)
                }
            }
            view.performClick()
        }
        true
    }

    previewView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        previewView.display?.rotation?.let { rotation ->
            imageCapture?.targetRotation = rotation
        }
    }
}
