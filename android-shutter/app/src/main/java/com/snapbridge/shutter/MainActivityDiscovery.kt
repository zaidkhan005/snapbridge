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
import org.json.JSONArray
import org.json.JSONObject

data class DiscoveredMac(val id: String, val name: String, val endpoint: Endpoint)

fun MainActivity.startDiscovery() {
    stopDiscovery()
    val generation = discoveryGeneration
    discoveryAvailable = true
    isResolving = false
    resolveQueue.clear()
    pendingNames.clear()
    foundMacs.clear()
    resolvedEndpoint = null
    connectedName = null
    activeMacId = null
    chooserShown = false
    acquireMulticastLock()
    updatePill()
    updateChooseDeviceButton()

    val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) {
            Log.d(MainActivity.TAG, "NSD discovery started: $regType")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            runOnUiThread {
                if (generation != discoveryGeneration) return@runOnUiThread
                val type = serviceInfo.serviceType
                if (type != null && type.trimEnd('.') != MainActivity.SERVICE_TYPE) return@runOnUiThread
                enqueueResolve(serviceInfo, generation)
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            runOnUiThread {
                if (generation != discoveryGeneration) return@runOnUiThread
                pendingNames.remove(serviceInfo.serviceName)
                if (serviceInfo.serviceName == connectedName) {
                    connectedName = null
                    resolvedEndpoint = null
                    updatePill()
                }
            }
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.d(MainActivity.TAG, "NSD discovery stopped: $serviceType")
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(MainActivity.TAG, "NSD start failed: $errorCode")
            runOnUiThread {
                if (generation != discoveryGeneration) return@runOnUiThread
                handleDiscoveryFailure()
            }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(MainActivity.TAG, "NSD stop failed: $errorCode")
            runOnUiThread {
                if (generation != discoveryGeneration) return@runOnUiThread
                handleDiscoveryFailure()
            }
        }
    }

    discoveryListener = listener
    try {
        nsdManager.discoverServices(MainActivity.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    } catch (e: Exception) {
        Log.e(MainActivity.TAG, "Could not start NSD discovery", e)
        if (generation == discoveryGeneration) {
            handleDiscoveryFailure()
        }
    }
    scheduleProbe()
}

fun MainActivity.stopDiscovery() {
    // Bump the generation first so late callbacks from the old listener
    // and from in-flight resolve requests are ignored.
    discoveryGeneration++
    isResolving = false
    resolveQueue.clear()
    pendingNames.clear()
    cancelProbe()

    val listener = discoveryListener
    discoveryListener = null
    if (listener != null) {
        try {
            nsdManager.stopServiceDiscovery(listener)
        } catch (e: Exception) {
            Log.w(MainActivity.TAG, "Could not stop NSD discovery", e)
        }
    }
    releaseMulticastLock()
}

fun MainActivity.handleDiscoveryFailure() {
    discoveryGeneration++
    val listener = discoveryListener
    discoveryListener = null
    isResolving = false
    resolveQueue.clear()
    if (listener != null) {
        try {
            nsdManager.stopServiceDiscovery(listener)
        } catch (e: Exception) {
            Log.w(MainActivity.TAG, "NSD cleanup failed", e)
        }
    }
    releaseMulticastLock()
    discoveryAvailable = false
    updatePill()
}

fun MainActivity.acquireMulticastLock() {
    releaseMulticastLock()
    try {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("snapbridge-nsd")
        lock.setReferenceCounted(false)
        lock.acquire()
        multicastLock = lock
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not acquire multicast lock", e)
    }
}

fun MainActivity.releaseMulticastLock() {
    val lock = multicastLock ?: return
    multicastLock = null
    try {
        if (lock.isHeld) lock.release()
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not release multicast lock", e)
    }
}

fun MainActivity.enqueueResolve(serviceInfo: NsdServiceInfo, generation: Int) {
    if (generation != discoveryGeneration) return
    val name: String = serviceInfo.serviceName ?: return
    if (name.isEmpty() || !pendingNames.add(name)) return
    resolveQueue.addLast(serviceInfo)
    resolveNext(generation)
}

fun MainActivity.resolveNext(generation: Int) {
    if (generation != discoveryGeneration || isResolving) return
    val next = resolveQueue.removeFirstOrNull() ?: return
    isResolving = true

    try {
        nsdManager.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(MainActivity.TAG, "NSD resolve failed for ${serviceInfo.serviceName}: $errorCode")
                runOnUiThread {
                    if (generation != discoveryGeneration) return@runOnUiThread
                    pendingNames.remove(serviceInfo.serviceName)
                    isResolving = false
                    resolveNext(generation)
                }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                runOnUiThread {
                    if (generation != discoveryGeneration) return@runOnUiThread
                    pendingNames.remove(serviceInfo.serviceName)
                    isResolving = false
                    handleResolvedService(serviceInfo)
                    resolveNext(generation)
                }
            }
        })
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "resolveService failed", e)
        pendingNames.remove(next.serviceName)
        isResolving = false
        resolveNext(generation)
    }
}

fun MainActivity.handleResolvedService(serviceInfo: NsdServiceInfo) {
    val host = serviceInfo.host?.hostAddress?.substringBefore('%') ?: return
    val port = serviceInfo.port
    if (port !in 1..65535) return

    val attributes = try {
        serviceInfo.attributes
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not read service attributes", e)
        null
    }
    val serviceName = serviceInfo.serviceName.orEmpty().trim()
    val txtId = txtValue(attributes, "id")
    val txtName = txtValue(attributes, "name")
    val macId = txtId.ifEmpty { "name:" + serviceName.ifEmpty { "SnapBridgeMac" } }
    val macName = txtName.ifEmpty { serviceName.ifEmpty { "SnapBridgeMac" } }
    val endpoint = Endpoint(host, port)

    // Drop a probe result for the same address so the receiver is listed once.
    val duplicates = foundMacs
        .filterValues { it.id.startsWith("host:") && it.endpoint == endpoint }
        .keys
    foundMacs.keys.removeAll(duplicates)
    foundMacs[macId] = DiscoveredMac(macId, macName, endpoint)
    cancelProbe()
    pickActiveMac()
}

fun MainActivity.txtValue(attributes: Map<String, ByteArray>?, key: String): String {
    val bytes = attributes?.get(key) ?: return ""
    return try {
        String(bytes, Charsets.UTF_8).trim()
    } catch (e: Exception) {
        ""
    }
}

fun MainActivity.pickActiveMac() {
    if (usingManual && foundMacs.isNotEmpty()) {
        // A receiver is visible now. Follow it automatically, for example
        // after switching to the phone hotspot.
        usingManual = false
    }
    if (usingManual) {
        updatePill()
        updateChooseDeviceButton()
        return
    }

    val saved = savedMacId?.let { foundMacs[it] }
    when {
        saved != null -> applyActiveMac(saved)
        foundMacs.size == 1 -> applyActiveMac(foundMacs.values.first())
        else -> {
            resolvedEndpoint = null
            connectedName = null
            activeMacId = null
        }
    }
    updatePill()
    updateChooseDeviceButton()
    maybeShowChooser()
}

fun MainActivity.applyActiveMac(mac: DiscoveredMac) {
    activeMacId = mac.id
    resolvedEndpoint = mac.endpoint
    connectedName = mac.name
    if (!usingManual) {
        manualEndpoint = mac.endpoint
        setManualText(mac.endpoint)
    }
    if (tokenForMac(mac) == null) {
        // Ask for the code from the Mac window one time.
        maybeShowPairingDialog(mac.id, mac.endpoint, mac.name)
    } else if (savedMacId == mac.id) {
        // When this Mac is the saved choice, tell the Mac that this phone picked it.
        notifyMacSelected(mac)
    }
}

fun MainActivity.selectMac(mac: DiscoveredMac, byUser: Boolean) {
    savedMacId = mac.id
    sharedPrefs.edit()
        .putString(MainActivity.PREF_SELECTED_MAC_ID, mac.id)
        .putString(MainActivity.PREF_SELECTED_MAC_NAME, mac.name)
        .apply()
    usingManual = false
    applyActiveMac(mac)
    updatePill()
    updateChooseDeviceButton()
    if (byUser) {
        showIndicator(getString(R.string.selected_device, mac.name), IndicatorKind.NEUTRAL)
    }
}

fun MainActivity.updateChooseDeviceButton() {
    val enabled = foundMacs.isNotEmpty()
    chooseDeviceButton.isEnabled = enabled
    chooseDeviceButton.alpha = if (enabled) 1f else 0.45f
}

fun MainActivity.encodePhoneName(): String {
    return try {
        URLEncoder.encode(phoneName, "UTF-8")
    } catch (e: Exception) {
        "Android%20phone"
    }
}

fun MainActivity.notifyMacSelected(mac: DiscoveredMac) {
    if (lastNotifiedMacId == mac.id) return
    val token = tokenForMac(mac) ?: return
    lastNotifiedMacId = mac.id
    val request = try {
        Request.Builder()
            .url(mac.endpoint.selectUrl)
            .header("X-SnapBridge-Device-Id", phoneId)
            .header("X-SnapBridge-Device-Name", encodePhoneName())
            .header("X-SnapBridge-Token", token)
            .post(ByteArray(0).toRequestBody(null))
            .build()
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not build select request", e)
        return
    }
    httpClient.newCall(request).enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            Log.w(MainActivity.TAG, "Could not tell Mac that this phone was selected", e)
        }

        override fun onResponse(call: Call, response: Response) {
            response.close()
        }
    })
}

fun MainActivity.maybeShowChooser() {
    if (foundMacs.size <= 1 || activeMacId != null || chooserShown) return
    // Ask once per discovery when more than one Mac is on the network.
    chooserShown = true
    showChooserDialog()
}

fun MainActivity.showChooserDialog() {
    val macs = foundMacs.values.toList()
    if (macs.isEmpty()) {
        showIndicator(getString(R.string.no_devices_found), IndicatorKind.NEUTRAL)
        return
    }
    val labels = macs.map { mac ->
        val mark = if (mac.id == activeMacId) "  ✓" else ""
        "${mac.name}  (${mac.endpoint.display})$mark"
    }.toTypedArray()
    try {
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_device_title)
            .setItems(labels) { _, which -> selectMac(macs[which], byUser = true) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not show device chooser", e)
    }
}

fun MainActivity.activeMacKey(): String? {
    val target = activeTarget() ?: return null
    if (usingManual || resolvedEndpoint == null) return "manual:${target.display}"
    return activeMacId ?: "endpoint:${target.display}"
}

fun MainActivity.tokenFor(key: String): String? {
    val raw = sharedPrefs.getString(MainActivity.PREF_PAIR_TOKENS, null) ?: return null
    return try {
        JSONObject(raw).optString(key, "").takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        null
    }
}

fun MainActivity.tokenForMac(mac: DiscoveredMac): String? {
    tokenFor(mac.id)?.let { return it }
    for (key in endpointTokenKeys(mac.endpoint)) {
        val token = tokenFor(key) ?: continue
        saveToken(mac.id, token)
        return token
    }
    return null
}

fun MainActivity.endpointTokenKeys(endpoint: Endpoint): List<String> = listOf(
    "manual:${endpoint.display}",
    "endpoint:${endpoint.display}",
    "host:${endpoint.host}:${endpoint.port}"
)

fun MainActivity.pairedMacs(): MutableList<Pair<String, String>> {
    val raw = sharedPrefs.getString(MainActivity.PREF_PAIRED_MACS, null) ?: return mutableListOf()
    val list = mutableListOf<Pair<String, String>>()
    try {
        val arr = JSONArray(raw)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotEmpty() } ?: continue
            val name = o.optString("name").ifEmpty { id }
            list.add(id to name)
        }
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not read paired Macs", e)
    }
    return list
}

fun MainActivity.savePairedMacs(list: List<Pair<String, String>>) {
    val arr = JSONArray()
    for ((id, name) in list) {
        val o = JSONObject()
        o.put("id", id)
        o.put("name", name)
        arr.put(o)
    }
    sharedPrefs.edit().putString(MainActivity.PREF_PAIRED_MACS, arr.toString()).apply()
}

fun MainActivity.addPairedMac(id: String, name: String) {
    val list = pairedMacs()
    if (list.none { it.first == id }) list.add(id to name)
    savePairedMacs(list)
}

fun MainActivity.forgetPairedMac(id: String) {
    savePairedMacs(pairedMacs().filter { it.first != id })
    clearToken(id)
}

fun MainActivity.showPairedMacsDialog() {
    val paired = pairedMacs()
    if (paired.isEmpty()) {
        showIndicator(getString(R.string.no_paired_macs), IndicatorKind.NEUTRAL)
        return
    }
    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(8), dp(22), dp(8))
    }
    for ((id, name) in paired) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val label = TextView(this).apply {
            text = name
            textSize = 14f
            setTextColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val forget = Button(this).apply {
            text = getString(R.string.forget_device)
            textSize = 12f
            setOnClickListener {
                forgetPairedMac(id)
                (row.parent as? ViewGroup)?.removeView(row)
                showIndicator(getString(R.string.forgot_device, name), IndicatorKind.NEUTRAL)
            }
        }
        row.addView(label)
        row.addView(forget)
        container.addView(row)
    }
    try {
        AlertDialog.Builder(this)
            .setTitle(R.string.paired_devices_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    } catch (e: Exception) {
        Log.w(MainActivity.TAG, "Could not show paired devices dialog", e)
    }
}

fun MainActivity.saveToken(key: String, token: String) {
    val json = try {
        JSONObject(sharedPrefs.getString(MainActivity.PREF_PAIR_TOKENS, null) ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }
    json.put(key, token)
    sharedPrefs.edit().putString(MainActivity.PREF_PAIR_TOKENS, json.toString()).apply()
}

fun MainActivity.clearToken(key: String) {
    val json = try {
        JSONObject(sharedPrefs.getString(MainActivity.PREF_PAIR_TOKENS, null) ?: "{}")
    } catch (e: Exception) {
        JSONObject()
    }
    json.remove(key)
    sharedPrefs.edit().putString(MainActivity.PREF_PAIR_TOKENS, json.toString()).apply()
}
