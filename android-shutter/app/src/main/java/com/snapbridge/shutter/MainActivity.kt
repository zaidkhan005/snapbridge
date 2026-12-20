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
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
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

    private companion object {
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
        const val MAX_UPLOAD_WIDTH = 1600
        const val JPEG_QUALITY = 85
        const val UPLOAD_TIMEOUT_SECONDS = 3L
        val JPEG_MEDIA_TYPE: MediaType = "image/jpeg".toMediaType()
    }

    private enum class IndicatorKind {
        SUCCESS, ERROR, NEUTRAL
    }

    // Views
    private lateinit var previewView: PreviewView
    private lateinit var flashView: View
    private lateinit var topBar: View
    private lateinit var bottomBar: View
    private lateinit var statusPill: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var manualInput: EditText
    private lateinit var useManualButton: Button
    private lateinit var shutterButton: View
    private lateinit var resultIndicator: TextView
    private lateinit var permissionPanel: View
    private lateinit var permissionMessage: TextView
    private lateinit var permissionButton: Button
    private lateinit var zoomBar: SeekBar
    private lateinit var zoomLabel: TextView
    private lateinit var zoomOutButton: Button
    private lateinit var zoomInButton: Button
    private lateinit var switchCameraButton: Button
    private lateinit var chooseDeviceButton: Button

    // Updates
    private lateinit var updateOverlay: View
    private lateinit var updateMessage: TextView
    private lateinit var updateNotesView: TextView
    private lateinit var updateProgress: ProgressBar
    private lateinit var updateButton: Button
    private lateinit var updateError: TextView
    private lateinit var updater: AppUpdater
    private val updateHandler = Handler(Looper.getMainLooper())
    private val updateTick = object : Runnable {
        override fun run() {
            updater.check()
            updateHandler.postDelayed(this, AppUpdater.CHECK_INTERVAL_MS)
        }
    }
    private enum class UpdateStage { NONE, READY, DOWNLOADING, NEEDS_PERMISSION, INSTALLING, FAILED }
    private var updateStage = UpdateStage.NONE
    private var remoteVersion = ""
    private var updateNotes: List<String> = emptyList()

    // Pairing with a Mac
    private var pairingDialogShowing = false
    private var pairingPromptedKey: String? = null

    // Storage and discovery
    private lateinit var sharedPrefs: SharedPreferences
    private lateinit var nsdManager: NsdManager
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var discoveryGeneration = 0
    private var discoveryAvailable = false
    private var isResolving = false
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val pendingNames = HashSet<String>()
    private var multicastLock: WifiManager.MulticastLock? = null

    // Endpoint state
    private var resolvedEndpoint: Endpoint? = null
    private var connectedName: String? = null
    private var manualEndpoint: Endpoint? = null
    private var usingManual = false
    private var suppressManualWatcher = false

    // Device selection
    private data class DiscoveredMac(val id: String, val name: String, val endpoint: Endpoint)
    private val foundMacs = LinkedHashMap<String, DiscoveredMac>()
    private var savedMacId: String? = null
    private var activeMacId: String? = null
    private var chooserShown = false
    private var lastNotifiedMacId: String? = null
    private lateinit var phoneId: String
    private val phoneName: String by lazy {
        val model = Build.MODEL?.trim().orEmpty()
        if (model.isEmpty()) "Android phone" else model
    }

    // Camera
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var cameraBound = false
    private var isSending = false
    private var permissionAsked = false

    private data class CameraChoice(val id: String, val lensFacing: Int?, val label: String)
    private var cameraChoices: List<CameraChoice> = emptyList()
    private var currentCameraIndex = 0
    private var zoomSource: LiveData<ZoomState>? = null
    private var zoomObserver: Observer<ZoomState>? = null

    private val imageExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    // Resolved lazily: field initializers run in the constructor, before the
    // activity is attached to a context, and getMainExecutor() needs that context.
    // The name avoids a JVM signature clash with Activity.getMainExecutor().
    private val mainThreadExecutor by lazy { ContextCompat.getMainExecutor(this) }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private val hideIndicatorRunnable = Runnable {
        resultIndicator.animate()
            .alpha(0f)
            .setDuration(180)
            .withEndAction { resultIndicator.visibility = View.INVISIBLE }
            .start()
    }

    private val cameraPermissionLauncher = registerForActivityResult(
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
        stopDiscovery()
        stopUpdateChecks()
        super.onPause()
    }

    override fun onDestroy() {
        stopUpdateChecks()
        updater.release()
        resultIndicator.removeCallbacks(hideIndicatorRunnable)
        imageExecutor.shutdownNow()
        super.onDestroy()
    }

    /** Continues the update when the user comes back from the permission screen. */
    private fun onReturnedToApp() {
        if (updateStage != UpdateStage.NEEDS_PERMISSION) return
        if (!updater.updateRequired || !updater.hasPendingPackage()) return
        if (packageManager.canRequestPackageInstalls()) {
            updater.installPending()
        }
    }

    private fun bindViews() {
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
    }

    private fun setupInsets() {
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    // ---------------------------------------------------------------------
    // UI state
    // ---------------------------------------------------------------------

    private fun setupManualInput() {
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

    private fun setupControls() {
        useManualButton.setOnClickListener { applyManualEndpoint() }
        shutterButton.setOnClickListener { onShutterPressed() }
        permissionButton.setOnClickListener { onPermissionButtonClicked() }
        switchCameraButton.setOnClickListener { switchCamera() }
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
        chooseDeviceButton.isEnabled = false
        chooseDeviceButton.alpha = 0.45f
        statusPill.setOnClickListener { if (foundMacs.isNotEmpty()) showChooserDialog() }
    }

    private fun setManualText(endpoint: Endpoint) {
        suppressManualWatcher = true
        manualInput.setText(endpoint.display)
        manualInput.setSelection(manualInput.text?.length ?: 0)
        suppressManualWatcher = false
        manualEndpoint = endpoint
        sharedPrefs.edit().putString(PREF_MANUAL_ENDPOINT, endpoint.display).apply()
    }

    private fun applyManualEndpoint() {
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

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(manualInput.windowToken, 0)
    }

    private fun updatePill() {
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

    private fun setPill(text: String, backgroundColorRes: Int, dotColorRes: Int) {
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

    private fun setShutterBusy(busy: Boolean) {
        shutterButton.isEnabled = !busy
        shutterButton.alpha = if (busy) 0.55f else 1f
    }

    private fun playShutterFlash() {
        flashView.animate().cancel()
        flashView.alpha = 0.78f
        flashView.animate().alpha(0f).setDuration(280).start()
    }

    private fun showIndicator(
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

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun askForCameraPermission() {
        permissionAsked = true
        sharedPrefs.edit().putBoolean(PREF_CAMERA_ASKED, true).apply()
        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun onPermissionButtonClicked() {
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

    private fun updatePermissionPanel() {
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

    private fun openAppSettings() {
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

    private fun startCameraIfNeeded() {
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
                Log.e(TAG, "Camera start failed", e)
                showIndicator(getString(R.string.error_camera_unavailable), IndicatorKind.ERROR)
            }
        }, mainThreadExecutor)
    }

    private fun buildCameraChoices(provider: ProcessCameraProvider): List<CameraChoice> {
        val choices = mutableListOf<CameraChoice>()
        var backCount = 0
        var frontCount = 0
        var otherCount = 0

        for (info in provider.availableCameraInfos) {
            val cameraId = try {
                Camera2CameraInfo.from(info).cameraId
            } catch (e: Exception) {
                Log.w(TAG, "Could not read camera id", e)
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

    private fun preferredCameraIndex(): Int {
        val backIndex = cameraChoices.indexOfFirst {
            it.lensFacing == CameraCharacteristics.LENS_FACING_BACK
        }
        return if (backIndex >= 0) backIndex else 0
    }

    private fun bindCamera(provider: ProcessCameraProvider, choice: CameraChoice) {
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
            Log.w(TAG, "Could not bind selected camera, using default", e)
            val fallback = when (choice.lensFacing) {
                CameraCharacteristics.LENS_FACING_FRONT -> CameraSelector.DEFAULT_FRONT_CAMERA
                else -> CameraSelector.DEFAULT_BACK_CAMERA
            }
            provider.bindToLifecycle(this, fallback, preview, capture)
        }

        camera = bound
        imageCapture = capture
        cameraBound = true
        observeZoom(bound)
        updateSwitchCameraButton()
    }

    private fun updateSwitchCameraButton() {
        val enabled = cameraBound && cameraChoices.size > 1
        switchCameraButton.isEnabled = enabled
        switchCameraButton.alpha = if (enabled) 1f else 0.45f
    }

    private fun switchCamera() {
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
                Log.e(TAG, "Camera switch failed", e)
                showIndicator(getString(R.string.error_camera_unavailable), IndicatorKind.ERROR)
            }
        }, mainThreadExecutor)
    }

    // ---------------------------------------------------------------------
    // Zoom
    // ---------------------------------------------------------------------

    private fun observeZoom(bound: Camera) {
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

    private fun updateZoomUi(state: ZoomState?, bound: Camera) {
        val min = state?.minZoomRatio ?: 1f
        val max = state?.maxZoomRatio ?: 1f
        val supported = state != null && max > min + 0.01f
        setZoomControlsEnabled(supported)
        zoomLabel.text = getString(R.string.zoom_label, state?.zoomRatio ?: 1f)
    }

    private fun setZoomControlsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1f else 0.45f
        zoomBar.isEnabled = enabled
        zoomBar.alpha = alpha
        zoomOutButton.isEnabled = enabled
        zoomOutButton.alpha = alpha
        zoomInButton.isEnabled = enabled
        zoomInButton.alpha = alpha
    }

    private fun stepZoom(delta: Int) {
        if (!zoomBar.isEnabled) return
        val next = (zoomBar.progress + delta).coerceIn(0, zoomBar.max)
        zoomBar.progress = next
        camera?.cameraControl?.setLinearZoom(next / 100f)
    }

    private fun setupFocus() {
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
                        Log.w(TAG, "Tap-to-focus failed", e)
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

    private fun activeTarget(): Endpoint? {
        return when {
            usingManual -> manualEndpoint
            resolvedEndpoint != null -> resolvedEndpoint
            else -> manualEndpoint
        }
    }

    private fun onShutterPressed() {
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
                            Log.e(TAG, "Image processing failed", e)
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
                        Log.e(TAG, "Capture failed", exception)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            finishSending(false, getString(R.string.error_capture_failed))
                        }
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not start capture", e)
            finishSending(false, getString(R.string.error_capture_failed))
        }
    }

    /**
     * CameraX delivers the captured JPEG without rotation applied.
     * `imageInfo.rotationDegrees` is the clockwise rotation to apply, so the
     * bitmap is rotated directly instead of reading an EXIF orientation tag.
     * The result is capped at 1600 px wide and compressed to 85% JPEG.
     */
    private fun encodeForUpload(image: ImageProxy): ByteArray {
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
        while (bounds.outWidth / (sampleSize * 2) >= MAX_UPLOAD_WIDTH) {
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

            if (bitmap.width > MAX_UPLOAD_WIDTH) {
                val targetHeight = (
                    bitmap.height * (MAX_UPLOAD_WIDTH.toFloat() / bitmap.width)
                    ).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(
                    bitmap, MAX_UPLOAD_WIDTH, targetHeight, true
                )
                if (scaled !== bitmap) {
                    bitmap.recycle()
                    bitmap = scaled
                }
            }

            val output = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) {
                throw IOException("Could not encode upload JPEG")
            }
            return output.toByteArray()
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun uploadPhoto(jpeg: ByteArray, target: Endpoint, token: String, macKey: String) {
        val request = try {
            Request.Builder()
                .url(target.uploadUrl)
                .header("X-SnapBridge-Device-Id", phoneId)
                .header("X-SnapBridge-Device-Name", encodePhoneName())
                .header("X-SnapBridge-Token", token)
                .post(jpeg.toRequestBody(JPEG_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            finishSending(false, getString(R.string.error_invalid_address))
            return
        }

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "Upload failed", e)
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
                        pairingPromptedKey = null
                        finishSending(false, getString(R.string.error_pairing_needed))
                    } else {
                        finishSending(false, getString(R.string.error_http, code))
                    }
                }
            }
        })
    }

    private fun friendlyError(error: IOException): String {
        return when (error) {
            is SocketTimeoutException -> getString(R.string.error_timeout)
            is UnknownHostException -> getString(R.string.error_unknown_host)
            is ConnectException -> getString(R.string.error_cannot_reach)
            else -> (error.message ?: error.javaClass.simpleName).take(48)
        }
    }

    private fun finishSending(success: Boolean, message: String) {
        isSending = false
        setShutterBusy(false)
        showIndicator(
            message,
            if (success) IndicatorKind.SUCCESS else IndicatorKind.ERROR
        )
    }

    // ---------------------------------------------------------------------
    // Bonjour / NSD discovery and manual fallback
    // ---------------------------------------------------------------------

    private fun startDiscovery() {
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
                Log.d(TAG, "NSD discovery started: $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                runOnUiThread {
                    if (generation != discoveryGeneration) return@runOnUiThread
                    val type = serviceInfo.serviceType
                    if (type != null && type.trimEnd('.') != SERVICE_TYPE) return@runOnUiThread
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
                Log.d(TAG, "NSD discovery stopped: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD start failed: $errorCode")
                runOnUiThread {
                    if (generation != discoveryGeneration) return@runOnUiThread
                    handleDiscoveryFailure()
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stop failed: $errorCode")
                runOnUiThread {
                    if (generation != discoveryGeneration) return@runOnUiThread
                    handleDiscoveryFailure()
                }
            }
        }

        discoveryListener = listener
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start NSD discovery", e)
            if (generation == discoveryGeneration) {
                handleDiscoveryFailure()
            }
        }
    }

    private fun stopDiscovery() {
        // Bump the generation first so late callbacks from the old listener
        // and from in-flight resolve requests are ignored.
        discoveryGeneration++
        isResolving = false
        resolveQueue.clear()
        pendingNames.clear()

        val listener = discoveryListener
        discoveryListener = null
        if (listener != null && ::nsdManager.isInitialized) {
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop NSD discovery", e)
            }
        }
        releaseMulticastLock()
    }

    private fun handleDiscoveryFailure() {
        discoveryGeneration++
        val listener = discoveryListener
        discoveryListener = null
        isResolving = false
        resolveQueue.clear()
        if (listener != null) {
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                Log.w(TAG, "NSD cleanup failed", e)
            }
        }
        releaseMulticastLock()
        discoveryAvailable = false
        updatePill()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireMulticastLock() {
        releaseMulticastLock()
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("snapbridge-nsd")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire multicast lock", e)
        }
    }

    private fun releaseMulticastLock() {
        val lock = multicastLock ?: return
        multicastLock = null
        try {
            if (lock.isHeld) lock.release()
        } catch (e: Exception) {
            Log.w(TAG, "Could not release multicast lock", e)
        }
    }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo, generation: Int) {
        if (generation != discoveryGeneration) return
        val name: String = serviceInfo.serviceName ?: return
        if (name.isEmpty() || !pendingNames.add(name)) return
        resolveQueue.addLast(serviceInfo)
        resolveNext(generation)
    }

    private fun resolveNext(generation: Int) {
        if (generation != discoveryGeneration || isResolving) return
        val next = resolveQueue.removeFirstOrNull() ?: return
        isResolving = true

        try {
            nsdManager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD resolve failed for ${serviceInfo.serviceName}: $errorCode")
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
            Log.w(TAG, "resolveService failed", e)
            pendingNames.remove(next.serviceName)
            isResolving = false
            resolveNext(generation)
        }
    }

    private fun handleResolvedService(serviceInfo: NsdServiceInfo) {
        val host = serviceInfo.host?.hostAddress?.substringBefore('%') ?: return
        val port = serviceInfo.port
        if (port !in 1..65535) return

        val attributes = try {
            serviceInfo.attributes
        } catch (e: Exception) {
            Log.w(TAG, "Could not read service attributes", e)
            null
        }
        val serviceName = serviceInfo.serviceName.orEmpty().trim()
        val txtId = txtValue(attributes, "id")
        val txtName = txtValue(attributes, "name")
        val macId = txtId.ifEmpty { "name:" + serviceName.ifEmpty { "SnapBridgeMac" } }
        val macName = txtName.ifEmpty { serviceName.ifEmpty { "SnapBridgeMac" } }

        foundMacs[macId] = DiscoveredMac(macId, macName, Endpoint(host, port))
        pickActiveMac()
    }

    private fun txtValue(attributes: Map<String, ByteArray>?, key: String): String {
        val bytes = attributes?.get(key) ?: return ""
        return try {
            String(bytes, Charsets.UTF_8).trim()
        } catch (e: Exception) {
            ""
        }
    }

    private fun pickActiveMac() {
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

    private fun applyActiveMac(mac: DiscoveredMac) {
        activeMacId = mac.id
        resolvedEndpoint = mac.endpoint
        connectedName = mac.name
        if (!usingManual) {
            manualEndpoint = mac.endpoint
            setManualText(mac.endpoint)
        }
        if (tokenFor(mac.id) == null) {
            // Ask for the code from the Mac window one time.
            maybeShowPairingDialog(mac.id, mac.endpoint, mac.name)
        } else if (savedMacId == mac.id) {
            // When this Mac is the saved choice, tell the Mac that this phone picked it.
            notifyMacSelected(mac)
        }
    }

    private fun selectMac(mac: DiscoveredMac, byUser: Boolean) {
        savedMacId = mac.id
        sharedPrefs.edit()
            .putString(PREF_SELECTED_MAC_ID, mac.id)
            .putString(PREF_SELECTED_MAC_NAME, mac.name)
            .apply()
        usingManual = false
        applyActiveMac(mac)
        updatePill()
        updateChooseDeviceButton()
        if (byUser) {
            showIndicator(getString(R.string.selected_device, mac.name), IndicatorKind.NEUTRAL)
        }
    }

    private fun updateChooseDeviceButton() {
        val enabled = foundMacs.isNotEmpty()
        chooseDeviceButton.isEnabled = enabled
        chooseDeviceButton.alpha = if (enabled) 1f else 0.45f
    }

    private fun encodePhoneName(): String {
        return try {
            URLEncoder.encode(phoneName, "UTF-8")
        } catch (e: Exception) {
            "Android%20phone"
        }
    }

    private fun notifyMacSelected(mac: DiscoveredMac) {
        if (lastNotifiedMacId == mac.id) return
        val token = tokenFor(mac.id) ?: return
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
            Log.w(TAG, "Could not build select request", e)
            return
        }
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "Could not tell Mac that this phone was selected", e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    private fun maybeShowChooser() {
        if (foundMacs.size <= 1 || activeMacId != null || chooserShown) return
        // Ask once per discovery when more than one Mac is on the network.
        chooserShown = true
        showChooserDialog()
    }

    private fun showChooserDialog() {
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
            Log.w(TAG, "Could not show device chooser", e)
        }
    }

    // ---------------------------------------------------------------------
    // Pairing: the phone sends the 6-digit code from the Mac window once,
    // then keeps the long token the Mac returns.
    // ---------------------------------------------------------------------

    private fun activeMacKey(): String? {
        val target = activeTarget() ?: return null
        if (usingManual || resolvedEndpoint == null) return "manual:${target.display}"
        return activeMacId ?: "endpoint:${target.display}"
    }

    private fun tokenFor(key: String): String? {
        val raw = sharedPrefs.getString(PREF_PAIR_TOKENS, null) ?: return null
        return try {
            JSONObject(raw).optString(key, "").takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    private fun saveToken(key: String, token: String) {
        val json = try {
            JSONObject(sharedPrefs.getString(PREF_PAIR_TOKENS, null) ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
        json.put(key, token)
        sharedPrefs.edit().putString(PREF_PAIR_TOKENS, json.toString()).apply()
    }

    private fun clearToken(key: String) {
        val json = try {
            JSONObject(sharedPrefs.getString(PREF_PAIR_TOKENS, null) ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
        json.remove(key)
        sharedPrefs.edit().putString(PREF_PAIR_TOKENS, json.toString()).apply()
    }

    private fun maybeShowPairingDialog(key: String, endpoint: Endpoint, name: String) {
        if (pairingDialogShowing || pairingPromptedKey == key) return
        pairingPromptedKey = key
        showPairingDialog(key, endpoint, name)
    }

    private fun showPairingDialog(key: String, endpoint: Endpoint, name: String) {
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
            Log.w(TAG, "Could not show pairing dialog", e)
        }
    }

    private fun pairWith(endpoint: Endpoint, code: String, onResult: (String?, String?) -> Unit) {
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
                Log.w(TAG, "Pairing failed", e)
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

    // ---------------------------------------------------------------------
    // Updates: check the android-latest release and install new packages
    // ---------------------------------------------------------------------

    private fun setupUpdateOverlay() {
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
                sharedPrefs.edit().putString(PREF_REQUIRED_VERSION, version).apply()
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
                sharedPrefs.edit().remove(PREF_REQUIRED_VERSION).apply()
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
        val savedVersion = sharedPrefs.getString(PREF_REQUIRED_VERSION, null)?.takeIf { it.isNotEmpty() }
        if (localBuild.isNotEmpty() && localBuild != "dev" && savedVersion != null) {
            if (compareVersions(savedVersion, localVersion) > 0) {
                remoteVersion = savedVersion
                updater.markUpdateRequired()
                showUpdateOverlay()
            } else {
                sharedPrefs.edit().remove(PREF_REQUIRED_VERSION).apply()
            }
        }
    }

    private fun showUpdateOverlay() {
        stopDiscovery()
        updateOverlay.visibility = View.VISIBLE
        applyUpdateStage(UpdateStage.READY)
    }

    private fun hideUpdateOverlay() {
        applyUpdateStage(UpdateStage.NONE)
        if (hasCameraPermission()) {
            permissionPanel.visibility = View.GONE
            startCameraIfNeeded()
        } else {
            updatePermissionPanel()
        }
        startDiscovery()
    }

    private fun applyUpdateStage(stage: UpdateStage) {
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

    private fun startUpdateChecks() {
        updateHandler.removeCallbacks(updateTick)
        updateHandler.post(updateTick)
    }

    private fun stopUpdateChecks() {
        updateHandler.removeCallbacks(updateTick)
    }
}
