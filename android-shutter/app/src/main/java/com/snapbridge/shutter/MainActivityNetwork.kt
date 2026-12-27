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

fun MainActivity.currentNetworkKey(): String {
    val parts = ArrayList<String>()
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        if (interfaces != null) {
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (address in ni.inetAddresses) {
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    val host = address.hostAddress?.substringBefore('%') ?: continue
                    parts.add("${ni.name}:$host")
                }
            }
        }
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not read network addresses", e)
    }
    parts.sort()
    val active = try {
        connectivityManager.activeNetwork?.toString() ?: "none"
    } catch (e: Exception) {
        "none"
    }
    return active + "|" + parts.joinToString(",")
}

fun MainActivity.scheduleNetworkCheck() {
    updateHandler.removeCallbacks(networkCheckRunnable)
    updateHandler.postDelayed(networkCheckRunnable, 700L)
}

fun MainActivity.registerNetworkCallback() {
    unregisterNetworkCallback()
    try {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkCheck()
            override fun onLost(network: Network) = scheduleNetworkCheck()
            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) = scheduleNetworkCheck()

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties
            ) = scheduleNetworkCheck()
        }
        connectivityManager.registerDefaultNetworkCallback(callback)
        networkCallback = callback
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not watch network changes", e)
    }
}

fun MainActivity.unregisterNetworkCallback() {
    val callback = networkCallback ?: return
    networkCallback = null
    try {
        connectivityManager.unregisterNetworkCallback(callback)
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not stop network watch", e)
    }
}

fun MainActivity.scheduleProbe() {
    probeGeneration++
    updateHandler.removeCallbacks(probeDelayRunnable)
    updateHandler.postDelayed(probeDelayRunnable, MainActivity.PROBE_DELAY_MS)
}

fun MainActivity.cancelProbe() {
    probeGeneration++
    updateHandler.removeCallbacks(probeDelayRunnable)
}

fun MainActivity.startProbe() {
    val generation = probeGeneration
    val hosts = probeCandidates()
    if (hosts.isEmpty()) return
    for (host in hosts) {
        try {
            probeExecutor.execute {
                if (generation != probeGeneration || !isForeground) return@execute
                if (probeHost(host)) {
                    runOnUiThread { onProbeFound(generation, host) }
                }
            }
        } catch (e: Exception) {
            break
        }
    }
}

fun MainActivity.probeCandidates(): List<String> {
    val hosts = LinkedHashSet<String>()
    // The receiver on the same phone listens on the loopback address too.
    hosts.add("127.0.0.1")
    val subnets = LinkedHashSet<String>()
    try {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        if (interfaces != null) {
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase(Locale.US)
                // Skip cellular interfaces. A phone data subnet is not local.
                if (name.startsWith("rmnet") || name.startsWith("ccmni") ||
                    name.startsWith("pdp") || name.startsWith("v4-") ||
                    name.startsWith("clat")
                ) continue
                for (address in ni.inetAddresses) {
                    if (address !is Inet4Address) continue
                    if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
                    val bytes = address.address
                    val prefix = "${bytes[0].toInt() and 0xFF}." +
                        "${bytes[1].toInt() and 0xFF}." +
                        "${bytes[2].toInt() and 0xFF}"
                    subnets.add(prefix)
                }
            }
        }
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not list local subnets", e)
    }
    for (prefix in subnets.take(3)) {
        for (last in 1..254) hosts.add("$prefix.$last")
    }
    return hosts.toList()
}

fun MainActivity.probeHost(host: String): Boolean {
    return try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, MainActivity.PROBE_PORT), MainActivity.PROBE_CONNECT_TIMEOUT_MS)
            socket.soTimeout = MainActivity.PROBE_READ_TIMEOUT_MS
            val request = "POST /select HTTP/1.1\r\n" +
                "Host: $host\r\n" +
                "X-SnapBridge-Device-Id: snapbridge-probe\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val input = socket.getInputStream()
            val response = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (response.size() < 4096) {
                val count = input.read(buffer)
                if (count <= 0) break
                response.write(buffer, 0, count)
            }
            val text = response.toString("UTF-8")
            text.contains(" 401 ") && text.contains("Pairing needed")
        }
    } catch (e: Exception) {
        false
    }
}

fun MainActivity.onProbeFound(generation: Int, host: String) {
    if (generation != probeGeneration || !isForeground || usingManual) return
    val endpoint = Endpoint(host, MainActivity.PROBE_PORT)
    if (foundMacs.values.any { it.endpoint == endpoint }) return
    val name = if (host == "127.0.0.1") {
        getString(R.string.probe_local_receiver)
    } else {
        getString(R.string.probe_receiver)
    }
    val mac = DiscoveredMac("host:$host:${MainActivity.PROBE_PORT}", name, endpoint)
    foundMacs[mac.id] = mac
    pickActiveMac()
}
