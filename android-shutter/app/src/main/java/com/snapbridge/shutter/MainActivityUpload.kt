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

fun MainActivity.activeTarget(): Endpoint? {
    return when {
        usingManual -> manualEndpoint
        resolvedEndpoint != null -> resolvedEndpoint
        else -> manualEndpoint
    }
}

fun MainActivity.onShutterPressed() {
    if (updater.updateRequired) return
    if (isSending) return

    val target = activeTarget()
    if (target == null) {
        val raw = manualInput.text?.toString().orEmpty()
        val message = if (raw.isNotBlank()) {
            getString(R.string.enter_valid_endpoint)
        } else {
            getString(R.string.error_no_target)
        }
        showIndicator(message, IndicatorKind.ERROR)
        return
    }

    if (!hasCameraPermission()) {
        updatePermissionPanel()
        showIndicator(getString(R.string.error_camera_permission), IndicatorKind.ERROR)
        return
    }

    // The Mac only accepts photos from paired phones.
    val macKey = activeMacKey() ?: "manual:${target.display}"
    val token = tokenFor(macKey)
    if (token == null) {
        showPairingDialog(macKey, target, connectedName ?: target.display)
        return
    }

    val capture = imageCapture
    if (capture == null) {
        showIndicator(getString(R.string.error_camera_not_ready), IndicatorKind.ERROR)
        return
    }

    isSending = true
    setShutterBusy(true)
    playShutterFlash()

    try {
        capture.takePicture(
            imageExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val encoded: ByteArray = try {
                        encodeForUpload(image)
                    } catch (e: Exception) {
                        Log.e(MainActivity.TAG, "Image processing failed", e)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            finishSending(false, getString(R.string.error_process_photo))
                        }
                        return
                    } finally {
                        image.close()
                    }

                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        showIndicator(
                            getString(R.string.sending_to, target.display),
                            IndicatorKind.NEUTRAL,
                            autoHide = false
                        )
                        uploadPhoto(encoded, target, token, macKey)
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(MainActivity.TAG, "Capture failed", exception)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        finishSending(false, getString(R.string.error_capture_failed))
                    }
                }
            }
        )
    } catch (e: Exception) {
        Log.e(MainActivity.TAG, "Could not start capture", e)
        finishSending(false, getString(R.string.error_capture_failed))
    }
}

fun MainActivity.encodeForUpload(image: ImageProxy): ByteArray {
    val buffer = image.planes[0].buffer
    buffer.rewind()
    val source = ByteArray(buffer.remaining())
    buffer.get(source)

    val rotationDegrees = image.imageInfo.rotationDegrees

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        throw IOException("Could not read captured JPEG size")
    }

    // Decode at the smallest power-of-two sample size that still leaves
    // at least 1600 px of width. This limits peak memory without upscaling.
    var sampleSize = 1
    while (bounds.outWidth / (sampleSize * 2) >= MainActivity.MAX_UPLOAD_WIDTH) {
        sampleSize *= 2
    }

    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    var bitmap: Bitmap = BitmapFactory.decodeByteArray(source, 0, source.size, options)
        ?: throw IOException("Could not decode captured JPEG")

    try {
        if (rotationDegrees != 0) {
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            val rotated = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
            )
            if (rotated !== bitmap) {
                bitmap.recycle()
                bitmap = rotated
            }
        }

        if (bitmap.width > MainActivity.MAX_UPLOAD_WIDTH) {
            val targetHeight = (
                bitmap.height * (MainActivity.MAX_UPLOAD_WIDTH.toFloat() / bitmap.width)
                ).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(
                bitmap, MainActivity.MAX_UPLOAD_WIDTH, targetHeight, true
            )
            if (scaled !== bitmap) {
                bitmap.recycle()
                bitmap = scaled
            }
        }

        val output = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, MainActivity.JPEG_QUALITY, output)) {
            throw IOException("Could not encode upload JPEG")
        }
        return output.toByteArray()
    } finally {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}

fun MainActivity.uploadPhoto(jpeg: ByteArray, target: Endpoint, token: String, macKey: String) {
    val request = try {
        Request.Builder()
            .url(target.uploadUrl)
            .header("X-SnapBridge-Device-Id", phoneId)
            .header("X-SnapBridge-Device-Name", encodePhoneName())
            .header("X-SnapBridge-Token", token)
            .post(jpeg.toRequestBody(MainActivity.JPEG_MEDIA_TYPE))
            .build()
    } catch (e: IllegalArgumentException) {
        finishSending(false, getString(R.string.error_invalid_address))
        return
    }

    httpClient.newCall(request).enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            Log.w(MainActivity.TAG, "Upload failed", e)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                finishSending(false, getString(R.string.error_send_failed, friendlyError(e)))
            }
        }

        override fun onResponse(call: Call, response: Response) {
            val code = response.code
            val successful = response.isSuccessful
            response.close()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (successful) {
                    finishSending(true, getString(R.string.sent_success))
                } else if (code == 401) {
                    // The Mac forgot this phone, for example after a reset.
                    clearToken(macKey)
                    for (key in endpointTokenKeys(target)) clearToken(key)
                    pairingPromptedKey = null
                    finishSending(false, getString(R.string.error_pairing_needed))
                } else {
                    finishSending(false, getString(R.string.error_http, code))
                }
            }
        }
    })
}

fun MainActivity.friendlyError(error: IOException): String {
    return when (error) {
        is SocketTimeoutException -> getString(R.string.error_timeout)
        is UnknownHostException -> getString(R.string.error_unknown_host)
        is ConnectException -> getString(R.string.error_cannot_reach)
        else -> (error.message ?: error.javaClass.simpleName).take(48)
    }
}

fun MainActivity.finishSending(success: Boolean, message: String) {
    isSending = false
    setShutterBusy(false)
    showIndicator(
        message,
        if (success) IndicatorKind.SUCCESS else IndicatorKind.ERROR
    )
}
