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

fun MainActivity.maybeShowPairingDialog(key: String, endpoint: Endpoint, name: String) {
    if (pairingDialogShowing || pairingPromptedKey == key) return
    pairingPromptedKey = key
    showPairingDialog(key, endpoint, name)
}

fun MainActivity.showPairingDialog(key: String, endpoint: Endpoint, name: String) {
    if (pairingDialogShowing || isFinishing || isDestroyed) return
    pairingDialogShowing = true

    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(8), dp(22), 0)
    }
    val hint = TextView(this).apply {
        text = getString(R.string.pairing_message, name)
        textSize = 14f
        setTextColor(Color.BLACK)
    }
    val codeInput = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        filters = arrayOf<InputFilter>(InputFilter.LengthFilter(6))
        setHint("000000")
        setSingleLine()
        setTextColor(Color.BLACK)
        setHintTextColor(Color.GRAY)
    }
    val errorText = TextView(this).apply {
        setTextColor(Color.parseColor("#C62828"))
        textSize = 12f
        visibility = View.GONE
    }
    container.addView(hint)
    container.addView(codeInput)
    container.addView(errorText)

    val dialog = AlertDialog.Builder(this)
        .setTitle(R.string.pairing_title)
        .setView(container)
        .setPositiveButton(R.string.pairing_button, null)
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    dialog.setOnDismissListener {
        pairingDialogShowing = false
    }
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val code = codeInput.text?.toString().orEmpty().trim()
            if (code.length != 6) {
                errorText.text = getString(R.string.pairing_error_code)
                errorText.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            button.isEnabled = false
            errorText.visibility = View.GONE
            pairWith(endpoint, code) { token, message ->
                if (isFinishing || isDestroyed) return@pairWith
                if (token != null) {
                    saveToken(key, token)
                    addPairedMac(key, name)
                    pairingPromptedKey = null
                    dialog.dismiss()
                    showIndicator(getString(R.string.pairing_success), IndicatorKind.SUCCESS)
                    lastNotifiedMacId = null
                    foundMacs[key]?.let { mac -> notifyMacSelected(mac) }
                } else if (dialog.isShowing) {
                    button.isEnabled = true
                    errorText.text = message ?: getString(R.string.pairing_error_wrong)
                    errorText.visibility = View.VISIBLE
                }
            }
        }
    }
    try {
        dialog.show()
    } catch (e: Exception) {
        pairingDialogShowing = false
        Log.w(MainActivity.TAG, "Could not show pairing dialog", e)
    }
}

fun MainActivity.pairWith(endpoint: Endpoint, code: String, onResult: (String?, String?) -> Unit) {
    val request = try {
        Request.Builder()
            .url(endpoint.pairUrl)
            .header("X-SnapBridge-Device-Id", phoneId)
            .header("X-SnapBridge-Device-Name", encodePhoneName())
            .header("X-SnapBridge-Pair-Code", code)
            .post(ByteArray(0).toRequestBody(null))
            .build()
    } catch (e: Exception) {
        onResult(null, getString(R.string.error_invalid_address))
        return
    }
    httpClient.newCall(request).enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            Log.w(MainActivity.TAG, "Pairing failed", e)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                onResult(null, getString(R.string.error_send_failed, friendlyError(e)))
            }
        }

        override fun onResponse(call: Call, response: Response) {
            val status = response.code
            val token = if (response.isSuccessful) {
                try {
                    response.body?.string()?.trim().orEmpty()
                } catch (e: Exception) {
                    ""
                }
            } else {
                ""
            }
            response.close()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    token.isNotEmpty() -> onResult(token, null)
                    status == 401 -> onResult(null, getString(R.string.pairing_error_wrong))
                    else -> onResult(null, getString(R.string.error_http, status))
                }
            }
        }
    })
}
