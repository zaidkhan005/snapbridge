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
import android.view.KeyEvent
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

class MainActivity : ComponentActivity() {

    companion object {
        const val TAG = "SnapBridge"
        const val SERVICE_TYPE = "_snapbridge._tcp"
        const val PREFS_NAME = "snapbridge_settings"
        const val PREF_MANUAL_ENDPOINT = "manual_endpoint"
        const val PREF_CAMERA_ASKED = "camera_permission_requested"
        const val PREF_SELECTED_MAC_ID = "selected_mac_id"
        const val PREF_SELECTED_MAC_NAME = "selected_mac_name"
        const val PREF_PHONE_ID = "phone_device_id"
        const val PREF_REQUIRED_VERSION = "required_update_version"
        const val PREF_PAIR_TOKENS = "pair_tokens"
        const val PREF_PAIRED_MACS = "paired_macs"
        const val PREF_SHUTTER_X = "shutter_x"
        const val PREF_SHUTTER_Y = "shutter_y"
        const val MAX_UPLOAD_WIDTH = 1600
        const val JPEG_QUALITY = 85
        const val UPLOAD_TIMEOUT_SECONDS = 3L
        const val PROBE_PORT = 8765
        const val PROBE_DELAY_MS = 2500L
        const val PROBE_CONNECT_TIMEOUT_MS = 350
        const val PROBE_READ_TIMEOUT_MS = 700
        val JPEG_MEDIA_TYPE: MediaType = "image/jpeg".toMediaType()
    }


    // Views
    lateinit var previewView: PreviewView
    lateinit var flashView: View
    lateinit var topBar: View
    lateinit var bottomBar: View
    lateinit var statusPill: View
    lateinit var statusDot: View
    lateinit var statusText: TextView
    lateinit var manualInput: EditText
    lateinit var useManualButton: Button
    lateinit var shutterButton: View
    lateinit var resultIndicator: TextView
    lateinit var permissionPanel: View
    lateinit var permissionMessage: TextView
    lateinit var permissionButton: Button
    lateinit var zoomBar: SeekBar
    lateinit var zoomLabel: TextView
    lateinit var zoomOutButton: Button
    lateinit var zoomInButton: Button
    lateinit var switchCameraButton: Button
    lateinit var chooseDeviceButton: Button
    lateinit var flashButton: Button

    // Updates
    lateinit var updateOverlay: View
    lateinit var updateMessage: TextView
    lateinit var updateNotesView: TextView
    lateinit var updateProgress: ProgressBar
    lateinit var updateButton: Button
    lateinit var updateError: TextView
    lateinit var updater: AppUpdater
    val updateHandler = Handler(Looper.getMainLooper())
    val updateTick = object : Runnable {
        override fun run() {
            updater.check()
            updateHandler.postDelayed(this, AppUpdater.CHECK_INTERVAL_MS)
        }
    }
    var updateStage = UpdateStage.NONE
    var remoteVersion = ""
    var updateNotes: List<String> = emptyList()

    // Pairing with a Mac
    var pairingDialogShowing = false
    var pairingPromptedKey: String? = null

    // Storage and discovery
    lateinit var sharedPrefs: SharedPreferences
    lateinit var nsdManager: NsdManager
    var discoveryListener: NsdManager.DiscoveryListener? = null
    var discoveryGeneration = 0
    var discoveryAvailable = false
    var isResolving = false
    val resolveQueue = ArrayDeque<NsdServiceInfo>()
    val pendingNames = HashSet<String>()
    var multicastLock: WifiManager.MulticastLock? = null

    // Network changes (Wi-Fi to phone hotspot) and the fallback subnet probe
    lateinit var connectivityManager: ConnectivityManager
    var networkCallback: ConnectivityManager.NetworkCallback? = null
    var lastNetworkKey: String? = null
    var isForeground = false
    val probeExecutor: ExecutorService = Executors.newFixedThreadPool(24)
    var probeGeneration = 0

    // Endpoint state
    var resolvedEndpoint: Endpoint? = null
    var connectedName: String? = null
    var manualEndpoint: Endpoint? = null
    var usingManual = false
    var suppressManualWatcher = false

    // Device selection
    val foundMacs = LinkedHashMap<String, DiscoveredMac>()
    var savedMacId: String? = null
    var activeMacId: String? = null
    var chooserShown = false
    var lastNotifiedMacId: String? = null
    lateinit var phoneId: String
    val phoneName: String by lazy {
        val model = Build.MODEL?.trim().orEmpty()
        if (model.isEmpty()) "Android phone" else model
    }

    // Camera
    var imageCapture: ImageCapture? = null
    var camera: Camera? = null
    var cameraBound = false
    var torchEnabled = false
    var isSending = false
    var permissionAsked = false

    var cameraChoices: List<CameraChoice> = emptyList()
    var currentCameraIndex = 0
    var zoomSource: LiveData<ZoomState>? = null
    var zoomObserver: Observer<ZoomState>? = null

    val imageExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    // Resolved lazily: field initializers run in the constructor, before the
    // activity is attached to a context, and getMainExecutor() needs that context.
    // The name avoids a JVM signature clash with Activity.getMainExecutor().
    val mainThreadExecutor by lazy { ContextCompat.getMainExecutor(this) }

    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    val hideIndicatorRunnable = Runnable {
        resultIndicator.animate()
            .alpha(0f)
            .setDuration(180)
            .withEndAction { resultIndicator.visibility = View.INVISIBLE }
            .start()
    }

    val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            permissionPanel.visibility = View.GONE
            startCameraIfNeeded()
        } else {
            updatePermissionPanel()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        setContentView(R.layout.activity_main)

        sharedPrefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        permissionAsked = sharedPrefs.getBoolean(PREF_CAMERA_ASKED, false)
        phoneId = sharedPrefs.getString(PREF_PHONE_ID, null)?.takeIf { it.isNotEmpty() }
            ?: UUID.randomUUID().toString().replace("-", "").take(12).also {
                sharedPrefs.edit().putString(PREF_PHONE_ID, it).apply()
            }
        savedMacId = sharedPrefs.getString(PREF_SELECTED_MAC_ID, null)?.takeIf { it.isNotEmpty() }

        bindViews()
        setupInsets()
        setupManualInput()
        setupControls()
        setupFocus()
        setupUpdateOverlay()
        updatePill()

        // An outdated app does not start the camera. Only the update prompt shows.
        if (!updater.updateRequired) {
            if (hasCameraPermission()) {
                permissionPanel.visibility = View.GONE
                startCameraIfNeeded()
            } else {
                updatePermissionPanel()
                // Ask automatically only on the very first launch. Later launches
                // show the panel so a permanent denial does not loop the dialog.
                if (!permissionAsked) {
                    askForCameraPermission()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        onReturnedToApp()
        isForeground = true
        lastNetworkKey = currentNetworkKey()
        registerNetworkCallback()
        if (updater.updateRequired) {
            if (updateStage == UpdateStage.NONE) {
                showUpdateOverlay()
            }
            startUpdateChecks()
            return
        }
        if (hasCameraPermission()) {
            permissionPanel.visibility = View.GONE
            startCameraIfNeeded()
        } else {
            updatePermissionPanel()
        }
        startDiscovery()
        startUpdateChecks()
    }

    override fun onPause() {
        isForeground = false
        unregisterNetworkCallback()
        updateHandler.removeCallbacks(networkCheckRunnable)
        stopDiscovery()
        stopUpdateChecks()
        super.onPause()
    }

    override fun onDestroy() {
        stopUpdateChecks()
        updater.release()
        resultIndicator.removeCallbacks(hideIndicatorRunnable)
        imageExecutor.shutdownNow()
        probeExecutor.shutdownNow()
        super.onDestroy()
    }

    /** Use the volume keys as a shutter trigger while this app is in front. */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (!updater.updateRequired && cameraBound && !isSending) {
                onShutterPressed()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Continues the update when the user comes back from the permission screen. */
    fun onReturnedToApp() {
        if (updateStage != UpdateStage.NEEDS_PERMISSION) return
        if (!updater.updateRequired || !updater.hasPendingPackage()) return
        if (packageManager.canRequestPackageInstalls()) {
            updater.installPending()
        }
    }

    fun bindViews() {
        previewView = findViewById(R.id.previewView)
        flashView = findViewById(R.id.flashView)
        topBar = findViewById(R.id.topBar)
        bottomBar = findViewById(R.id.bottomBar)
        statusPill = findViewById(R.id.statusPill)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        manualInput = findViewById(R.id.manualEndpoint)
        useManualButton = findViewById(R.id.useManualButton)
        shutterButton = findViewById(R.id.shutterButton)
        resultIndicator = findViewById(R.id.resultIndicator)
        permissionPanel = findViewById(R.id.permissionPanel)
        permissionMessage = findViewById(R.id.permissionMessage)
        permissionButton = findViewById(R.id.permissionButton)
        zoomBar = findViewById(R.id.zoomBar)
        zoomLabel = findViewById(R.id.zoomLabel)
        zoomOutButton = findViewById(R.id.zoomOutButton)
        zoomInButton = findViewById(R.id.zoomInButton)
        switchCameraButton = findViewById(R.id.switchCameraButton)
        chooseDeviceButton = findViewById(R.id.chooseDeviceButton)
        flashButton = findViewById(R.id.flashButton)
    }

    fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(topBar) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = bars.top + dp(12)
            }
            insets
        }

        ViewCompat.setOnApplyWindowInsetsListener(bottomBar) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = bars.bottom + dp(20)
            }
            insets
        }
    }

    fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    // ---------------------------------------------------------------------
    // UI state
    // ---------------------------------------------------------------------

    fun setupManualInput() {
        val saved = sharedPrefs.getString(PREF_MANUAL_ENDPOINT, "").orEmpty()
        manualEndpoint = parseEndpoint(saved)
        if (saved.isNotEmpty()) {
            suppressManualWatcher = true
            manualInput.setText(saved)
            manualInput.setSelection(saved.length)
            suppressManualWatcher = false
        }

        manualInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                val raw = s?.toString().orEmpty()
                sharedPrefs.edit().putString(PREF_MANUAL_ENDPOINT, raw).apply()
                if (suppressManualWatcher) return

                manualEndpoint = parseEndpoint(raw)
                // A valid edit selects the manual endpoint immediately. An
                // incomplete edit keeps automatic discovery in control.
                usingManual = manualEndpoint != null
                updatePill()
            }
        })

        manualInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                applyManualEndpoint()
                true
            } else {
                false
            }
        }
    }

    fun setupControls() {
        useManualButton.setOnClickListener { applyManualEndpoint() }
        shutterButton.setOnClickListener { onShutterPressed() }
        setupDraggableShutter()
        permissionButton.setOnClickListener { onPermissionButtonClicked() }
        switchCameraButton.setOnClickListener { switchCamera() }
        flashButton.setOnClickListener { toggleTorch() }
        zoomOutButton.setOnClickListener { stepZoom(-10) }
        zoomInButton.setOnClickListener { stepZoom(10) }
        zoomBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    camera?.cameraControl?.setLinearZoom(progress / 100f)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        setZoomControlsEnabled(false)
        switchCameraButton.isEnabled = false
        switchCameraButton.alpha = 0.45f
        chooseDeviceButton.setOnClickListener { showChooserDialog() }
        chooseDeviceButton.setOnLongClickListener {
            showPairedMacsDialog()
            true
        }
        chooseDeviceButton.isEnabled = false
        chooseDeviceButton.alpha = 0.45f
        statusPill.setOnClickListener { if (foundMacs.isNotEmpty()) showChooserDialog() }
    }

    fun setupDraggableShutter() {
        // Restore the position the user chose before.
        shutterButton.translationX = sharedPrefs.getFloat(PREF_SHUTTER_X, 0f)
        shutterButton.translationY = sharedPrefs.getFloat(PREF_SHUTTER_Y, 0f)

        var downRawX = 0f
        var downRawY = 0f
        var startTransX = 0f
        var startTransY = 0f
        var dragging = false

        shutterButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTransX = view.translationX
                    startTransY = view.translationY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (kotlin.math.abs(dx) > 10f || kotlin.math.abs(dy) > 10f)) {
                        dragging = true
                    }
                    if (dragging) {
                        val parent = view.parent as? View
                        val maxX = ((parent?.width ?: view.width) - view.width) / 2f
                        val maxY = ((parent?.height ?: view.height) - view.height) / 2f
                        view.translationX = (startTransX + dx).coerceIn(-maxX, maxX)
                        view.translationY = (startTransY + dy).coerceIn(-maxY, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        sharedPrefs.edit()
                            .putFloat(PREF_SHUTTER_X, view.translationX)
                            .putFloat(PREF_SHUTTER_Y, view.translationY)
                            .apply()
                    } else {
                        view.performClick()
                    }
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    fun setManualText(endpoint: Endpoint) {
        suppressManualWatcher = true
        manualInput.setText(endpoint.display)
        manualInput.setSelection(manualInput.text?.length ?: 0)
        suppressManualWatcher = false
        manualEndpoint = endpoint
        sharedPrefs.edit().putString(PREF_MANUAL_ENDPOINT, endpoint.display).apply()
    }

    fun applyManualEndpoint() {
        val parsed = parseEndpoint(manualInput.text?.toString().orEmpty())
        manualEndpoint = parsed
        usingManual = true
        sharedPrefs.edit()
            .putString(PREF_MANUAL_ENDPOINT, manualInput.text?.toString().orEmpty().trim())
            .apply()
        updatePill()

        if (parsed == null) {
            showIndicator(getString(R.string.enter_valid_endpoint), IndicatorKind.ERROR)
        } else {
            manualInput.clearFocus()
            hideKeyboard()
            showIndicator(
                getString(R.string.using_manual_endpoint, parsed.display),
                IndicatorKind.NEUTRAL
            )
        }
    }

    fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(manualInput.windowToken, 0)
    }

    fun updatePill() {
        val connected = resolvedEndpoint
        val manual = manualEndpoint
        val raw = manualInput.text?.toString().orEmpty().trim()

        when {
            usingManual && manual != null -> setPill(
                getString(R.string.status_manual, manual.display),
                R.color.pill_manual,
                R.color.dot_light
            )
            usingManual -> setPill(
                getString(R.string.status_enter_endpoint),
                R.color.pill_error,
                R.color.dot_light
            )
            connected != null -> setPill(
                getString(R.string.status_connected, connectedName ?: "SnapBridgeMac"),
                R.color.pill_connected,
                R.color.dot_light
            )
            foundMacs.size > 1 -> setPill(
                getString(R.string.status_choose_mac, foundMacs.size),
                R.color.pill_fallback,
                R.color.dot_searching
            )
            manual != null -> setPill(
                getString(R.string.status_manual_fallback, manual.display),
                R.color.pill_fallback,
                R.color.dot_searching
            )
            raw.isNotEmpty() -> setPill(
                getString(R.string.status_invalid),
                R.color.pill_error,
                R.color.dot_light
            )
            !discoveryAvailable -> setPill(
                getString(R.string.status_discovery_unavailable),
                R.color.pill_fallback,
                R.color.dot_searching
            )
            else -> setPill(
                getString(R.string.status_searching),
                R.color.pill_searching,
                R.color.dot_searching
            )
        }
    }

    fun setPill(text: String, backgroundColorRes: Int, dotColorRes: Int) {
        statusText.text = text
        ViewCompat.setBackgroundTintList(
            statusPill,
            ColorStateList.valueOf(ContextCompat.getColor(this, backgroundColorRes))
        )
        ViewCompat.setBackgroundTintList(
            statusDot,
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColorRes))
        )
    }

    fun toggleTorch() {
        val control = camera?.cameraControl ?: return
        torchEnabled = !torchEnabled
        try {
            control.enableTorch(torchEnabled)
        } catch (e: Exception) {
            Log.w(TAG, "Torch toggle failed", e)
            torchEnabled = !torchEnabled
        }
        flashButton.text = getString(if (torchEnabled) R.string.flash_on else R.string.flash_off)
    }

    fun setShutterBusy(busy: Boolean) {
        shutterButton.isEnabled = !busy
        shutterButton.alpha = if (busy) 0.55f else 1f
    }

    fun playShutterFlash() {
        flashView.animate().cancel()
        flashView.alpha = 0.78f
        flashView.animate().alpha(0f).setDuration(280).start()
    }

    fun showIndicator(
        message: String,
        kind: IndicatorKind,
        autoHide: Boolean = true
    ) {
        resultIndicator.animate().cancel()
        resultIndicator.removeCallbacks(hideIndicatorRunnable)

        val colorRes = when (kind) {
            IndicatorKind.SUCCESS -> R.color.indicator_success
            IndicatorKind.ERROR -> R.color.indicator_error
            IndicatorKind.NEUTRAL -> R.color.indicator_neutral
        }
        val shownText = if (kind == IndicatorKind.SUCCESS) "✓ $message" else message

        resultIndicator.text = shownText
        ViewCompat.setBackgroundTintList(
            resultIndicator,
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        )
        resultIndicator.visibility = View.VISIBLE
        resultIndicator.alpha = 0f
        resultIndicator.animate().alpha(1f).setDuration(140).start()

        if (autoHide) {
            resultIndicator.postDelayed(hideIndicatorRunnable, 3200L)
        }
    }

    // ---------------------------------------------------------------------
    // Camera permission
    // ---------------------------------------------------------------------

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun askForCameraPermission() {
        permissionAsked = true
        sharedPrefs.edit().putBoolean(PREF_CAMERA_ASKED, true).apply()
        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    fun onPermissionButtonClicked() {
        if (hasCameraPermission()) {
            permissionPanel.visibility = View.GONE
            startCameraIfNeeded()
            return
        }
        val needsSettings = permissionAsked &&
            !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        if (needsSettings) {
            openAppSettings()
        } else {
            askForCameraPermission()
        }
    }

    fun updatePermissionPanel() {
        permissionPanel.visibility = View.VISIBLE
        val needsSettings = permissionAsked &&
            !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        permissionMessage.text = getString(
            if (needsSettings) R.string.permission_message_settings else R.string.permission_message
        )
        permissionButton.text = getString(
            if (needsSettings) R.string.permission_settings else R.string.permission_allow
        )
    }

    fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not open app settings", e)
        }
    }

    // ---------------------------------------------------------------------
    // CameraX preview, tap-to-focus, and capture
    // ---------------------------------------------------------------------







    // ---------------------------------------------------------------------
    // Zoom
    // ---------------------------------------------------------------------








    /**
     * CameraX delivers the captured JPEG without rotation applied.
     * `imageInfo.rotationDegrees` is the clockwise rotation to apply, so the
     * bitmap is rotated directly instead of reading an EXIF orientation tag.
     * The result is capped at 1600 px wide and compressed to 85% JPEG.
     */




    // ---------------------------------------------------------------------
    // Network changes and hotspot fallback
    // ---------------------------------------------------------------------

    /** A short key of the local interface addresses. It changes on a Wi-Fi or hotspot switch. */

    val networkCheckRunnable = Runnable {
        if (!isForeground || updater.updateRequired) return@Runnable
        val key = currentNetworkKey()
        if (key == lastNetworkKey) return@Runnable
        lastNetworkKey = key
        // The receiver has a new address on the new network. Go back to
        // automatic discovery instead of keeping the old address.
        usingManual = false
        startDiscovery()
    }




    val probeDelayRunnable = Runnable {
        if (!isForeground || usingManual || foundMacs.isNotEmpty()) return@Runnable
        startProbe()
    }



    /**
     * Some networks, such as a phone hotspot, block the multicast packets
     * that Bonjour uses. When discovery finds nothing, try port 8765 on the
     * local subnet and on this phone, so the receiver is found without
     * typing an address.
     */


    /** True when the address answers like a SnapBridge receiver without a token. */


    // ---------------------------------------------------------------------
    // Bonjour / NSD discovery and manual fallback
    // ---------------------------------------------------------------------


















    // ---------------------------------------------------------------------
    // Pairing: the phone sends the 6-digit code from the Mac window once,
    // then keeps the long token the Mac returns.
    // ---------------------------------------------------------------------



    /**
     * Tokens are saved per receiver id. A token that was saved for a typed
     * address or a probe result moves to the receiver id when discovery
     * finds the receiver at the same address.
     */







    // ---------------------------------------------------------------------
    // Updates: check the android-latest release and install new packages
    // ---------------------------------------------------------------------






}

enum class IndicatorKind {
    SUCCESS, ERROR, NEUTRAL
}
