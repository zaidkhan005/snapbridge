package com.snapbridge.receiver

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity(), ReceiverHttpServer.Backend {

    private companion object {
        const val TAG = "SnapBridgeReceiver"
        const val PREFS_NAME = "snapbridge_receiver"
        const val PREF_REQUIRED_VERSION = "required_update_version"
        const val NSD_RETRY_MS = 5000L
        const val INDICATOR_MS = 3200L
    }

    // Views
    private lateinit var scrollContent: LinearLayout
    private lateinit var statusDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var pairingCode: TextView
    private lateinit var newCodeButton: Button
    private lateinit var chosenSender: TextView
    private lateinit var sendersContainer: LinearLayout
    private lateinit var clearSenderButton: Button
    private lateinit var latestPhoto: ImageView
    private lateinit var latestFrom: TextView
    private lateinit var latestTime: TextView
    private lateinit var indicator: TextView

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

    // Receiver
    private lateinit var store: ReceiverStore
    private lateinit var nsdManager: NsdManager
    private lateinit var server: ReceiverHttpServer
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var nsdActive = false
    private var discoveryOk = false
    private var multicastLock: WifiManager.MulticastLock? = null
    private var latestPhotoFile: File? = null
    private var lastPhotoFrom = ""
    private var lastPhotoTime = ""

    private val registerRetry = Runnable {
        if (nsdActive && !discoveryOk && !isFinishing && !isDestroyed) {
            registerService()
        }
    }

    private val indicatorHide = Runnable {
        indicator.animate().alpha(0f).setDuration(180).withEndAction {
            indicator.visibility = View.GONE
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        setContentView(R.layout.activity_main)

        store = ReceiverStore(this)
        nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
        server = ReceiverHttpServer(SnapBridgeProtocol.PORT, this) { message ->
            Log.w(TAG, message)
        }

        bindViews()
        setupInsets()
        setupControls()
        setupUpdateOverlay()
        clearRecentPhotos()
        renderAll()
    }

    override fun onResume() {
        super.onResume()
        onReturnedToApp()
        if (updater.updateRequired) {
            stopReceiver()
            if (updateStage == UpdateStage.NONE) {
                showUpdateOverlay()
            }
            startUpdateChecks()
            return
        }
        startReceiver()
        startUpdateChecks()
    }

    override fun onPause() {
        stopReceiver()
        stopUpdateChecks()
        super.onPause()
    }

    override fun onDestroy() {
        stopUpdateChecks()
        updater.release()
        updateHandler.removeCallbacksAndMessages(null)
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private val handler = Handler(Looper.getMainLooper())

    /** Continues the update when the user comes back from the permission screen. */
    private fun onReturnedToApp() {
        if (updateStage != UpdateStage.NEEDS_PERMISSION) return
        if (!updater.updateRequired || !updater.hasPendingPackage()) return
        if (packageManager.canRequestPackageInstalls()) {
            updater.installPending()
        }
    }

    private fun bindViews() {
        scrollContent = findViewById(R.id.scrollContent)
        statusDot = findViewById(R.id.statusDot)
        statusTitle = findViewById(R.id.statusTitle)
        statusDetail = findViewById(R.id.statusDetail)
        pairingCode = findViewById(R.id.pairingCode)
        newCodeButton = findViewById(R.id.newCodeButton)
        chosenSender = findViewById(R.id.chosenSender)
        sendersContainer = findViewById(R.id.sendersContainer)
        clearSenderButton = findViewById(R.id.clearSenderButton)
        latestPhoto = findViewById(R.id.latestPhoto)
        latestFrom = findViewById(R.id.latestFrom)
        latestTime = findViewById(R.id.latestTime)
        indicator = findViewById(R.id.indicator)
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(scrollContent) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = bars.top
                bottomMargin = bars.bottom
            }
            view.setPadding(
                view.paddingLeft,
                bars.top + dp(20),
                view.paddingRight,
                bars.bottom + dp(28)
            )
            insets
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun setupControls() {
        newCodeButton.setOnClickListener {
            pairingCode.text = store.newPairingCode()
        }
        clearSenderButton.setOnClickListener {
            store.selectSenderById(null)
            renderSenders()
        }
    }

    // ---------------------------------------------------------------------
    // Receiver backend: called from server threads
    // ---------------------------------------------------------------------

    override fun pair(code: String): String? = store.pair(code)

    override fun isPaired(token: String): Boolean = store.isPaired(token)

    override fun selectSender(id: String, name: String): Boolean {
        if (id.isBlank()) return false
        store.selectSender(id, name)
        runOnUiThread {
            if (!isFinishing && !isDestroyed) renderSenders()
        }
        return true
    }

    override fun receivePhoto(jpeg: ByteArray, id: String, name: String): Boolean {
        val saved = savePhoto(jpeg) ?: return false
        store.rememberSender(id, name, selectIfNone = true)
        val display = name.trim().ifEmpty { "Phone" }
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            latestPhotoFile = saved
            lastPhotoFrom = display
            lastPhotoTime = time
            renderLatestPhoto()
            renderSenders()
            showIndicator(getString(R.string.photo_received, display))
        }
        return true
    }

    // ---------------------------------------------------------------------
    // Photo files
    // ---------------------------------------------------------------------

    private fun recentDirectory(): File = File(filesDir, "recent")

    private fun clearRecentPhotos() {
        try {
            val dir = recentDirectory()
            if (dir.exists()) {
                for (file in dir.listFiles().orEmpty()) {
                    try {
                        file.delete()
                    } catch (e: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not clear old photos", e)
        }
    }

    /** Saves the photo to app storage and to Pictures/SnapBridge on Android 10+. */
    private fun savePhoto(jpeg: ByteArray): File? {
        return try {
            val dir = recentDirectory()
            if (!dir.exists()) dir.mkdirs()
            val stamp = System.currentTimeMillis()
            val file = File(dir, "snap_$stamp.jpg")
            file.writeBytes(jpeg)
            try {
                publishToGallery(jpeg, stamp)
            } catch (e: Exception) {
                Log.w(TAG, "Could not add photo to the gallery", e)
            }
            file
        } catch (e: Exception) {
            Log.e(TAG, "Could not save photo", e)
            null
        }
    }

    private fun publishToGallery(jpeg: ByteArray, stamp: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "snap_$stamp.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/SnapBridge"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
            try {
                resolver.openOutputStream(uri)?.use { output -> output.write(jpeg) }
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                try {
                    resolver.delete(uri, null, null)
                } catch (ignored: Exception) {
                }
                throw e
            }
        } else {
            val base = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: return
            val dir = File(base, "SnapBridge")
            if (!dir.exists()) dir.mkdirs()
            File(dir, "snap_$stamp.jpg").writeBytes(jpeg)
        }
    }

    // ---------------------------------------------------------------------
    // UI rendering
    // ---------------------------------------------------------------------

    private fun renderAll() {
        pairingCode.text = store.pairingCode
        renderSenders()
        renderLatestPhoto()
        renderStatus()
    }

    private fun renderLatestPhoto() {
        val file = latestPhotoFile
        if (file == null) {
            latestPhoto.setImageDrawable(null)
            latestFrom.text = getString(R.string.no_photo_yet)
            latestTime.text = getString(R.string.photo_hint)
            return
        }
        try {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            if (bitmap != null) latestPhoto.setImageBitmap(bitmap) else latestPhoto.setImageDrawable(null)
        } catch (e: Exception) {
            Log.w(TAG, "Could not show photo", e)
            latestPhoto.setImageDrawable(null)
        }
        latestFrom.text = getString(R.string.from_sender, lastPhotoFrom)
        latestTime.text = getString(R.string.received_at, lastPhotoTime)
    }

    private fun renderSenders() {
        val chosen = store.selectedSenderName
        chosenSender.text = if (chosen == null) {
            getString(R.string.chosen_none)
        } else {
            getString(R.string.chosen_sender, chosen)
        }

        sendersContainer.removeAllViews()
        val senders = store.knownSenders()
        if (senders.isEmpty()) {
            val empty = TextView(this).apply {
                text = getString(R.string.no_senders)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                textSize = 13f
            }
            sendersContainer.addView(empty)
        } else {
            val selectedId = store.selectedSenderId
            for (sender in senders) {
                val selected = sender.id == selectedId
                val row = TextView(this).apply {
                    text = if (selected) {
                        getString(R.string.sender_selected, sender.displayName, sender.id)
                    } else {
                        getString(R.string.sender_row, sender.displayName, sender.id)
                    }
                    setTextColor(
                        ContextCompat.getColor(
                            this@MainActivity,
                            if (selected) R.color.accent else R.color.text
                        )
                    )
                    textSize = 14f
                    setPadding(0, dp(10), 0, dp(10))
                    isClickable = true
                    setOnClickListener {
                        store.selectSenderById(sender.id)
                        renderSenders()
                    }
                }
                sendersContainer.addView(row)
            }
        }

        val canClear = store.selectedSenderId != null
        clearSenderButton.isEnabled = canClear
        clearSenderButton.alpha = if (canClear) 1f else 0.45f
    }

    private fun renderStatus() {
        val running = server.isRunning
        statusTitle.text = getString(if (running) R.string.status_on else R.string.status_off)

        val addresses = localIPv4Addresses()
        val addressText = if (addresses.isEmpty()) {
            getString(R.string.no_address)
        } else {
            addresses.joinToString(", ")
        }
        var detail = getString(R.string.status_detail, SnapBridgeProtocol.PORT, addressText)
        val error = server.lastError
        if (!running && !error.isNullOrBlank()) {
            detail = getString(R.string.status_error, SnapBridgeProtocol.PORT, error)
        } else if (running && !discoveryOk) {
            detail = getString(R.string.status_discovery_off, detail)
        }
        statusDetail.text = detail

        ViewCompat.setBackgroundTintList(
            statusDot,
            ColorStateList.valueOf(
                ContextCompat.getColor(this, if (running) R.color.good else R.color.bad)
            )
        )
    }

    private fun showIndicator(message: String) {
        indicator.animate().cancel()
        handler.removeCallbacks(indicatorHide)
        indicator.text = "✓ $message"
        indicator.visibility = View.VISIBLE
        indicator.alpha = 0f
        indicator.animate().alpha(1f).setDuration(140).start()
        handler.postDelayed(indicatorHide, INDICATOR_MS)
    }

    private fun localIPv4Addresses(): List<String> {
        val result = ArrayList<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (address in ni.inetAddresses) {
                    if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                        val text = address.hostAddress ?: continue
                        if (!result.contains(text)) result.add(text)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not list network addresses", e)
        }
        return result
    }

    // ---------------------------------------------------------------------
    // Receiver start and stop, Bonjour via Android NSD
    // ---------------------------------------------------------------------

    private fun startReceiver() {
        try {
            server.start()
        } catch (e: Exception) {
            Log.w(TAG, "Could not start receiver", e)
        }
        registerService()
        acquireMulticastLock()
        renderStatus()
    }

    private fun stopReceiver() {
        handler.removeCallbacks(registerRetry)
        nsdActive = false
        stopRegistration()
        discoveryOk = false
        releaseMulticastLock()
        try {
            server.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Could not stop receiver", e)
        }
    }

    private fun deviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isEmpty()) "Android device" else model
    }

    private fun registerService() {
        stopRegistration()
        nsdActive = true

        val name = deviceName()
        val info = NsdServiceInfo().apply {
            serviceName = if (name.length > 48) name.substring(0, 48) else name
            serviceType = SnapBridgeProtocol.SERVICE_TYPE
            port = SnapBridgeProtocol.PORT
            try {
                setAttribute("app", "snapbridge")
                setAttribute("id", store.deviceId)
                setAttribute("name", name)
            } catch (e: Exception) {
                Log.w(TAG, "Could not add NSD attributes", e)
            }
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                discoveryOk = true
                postStatus()
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: $errorCode")
                discoveryOk = false
                postStatus()
                handler.removeCallbacks(registerRetry)
                handler.postDelayed(registerRetry, NSD_RETRY_MS)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }

        registrationListener = listener
        try {
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "Could not register NSD service", e)
            registrationListener = null
            discoveryOk = false
            postStatus()
            handler.removeCallbacks(registerRetry)
            handler.postDelayed(registerRetry, NSD_RETRY_MS)
        }
    }

    private fun stopRegistration() {
        val listener = registrationListener
        registrationListener = null
        if (listener != null) {
            try {
                nsdManager.unregisterService(listener)
            } catch (e: Exception) {
                Log.w(TAG, "Could not unregister NSD service", e)
            }
        }
    }

    private fun postStatus() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) renderStatus()
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireMulticastLock() {
        releaseMulticastLock()
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("snapbridge-receiver")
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

    // ---------------------------------------------------------------------
    // Updates: check the android-receiver-latest release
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

        val sharedPrefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val localVersion = getString(R.string.app_version)
        updater = AppUpdater(
            this,
            getString(R.string.build_id),
            localVersion,
            object : AppUpdater.Listener {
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
            }
        )

        // An earlier run already found a newer version on GitHub. Block right away.
        val localBuild = getString(R.string.build_id)
        val savedVersion = sharedPrefs.getString(PREF_REQUIRED_VERSION, null)?.takeIf { it.isNotEmpty() }
        if (localBuild.isNotEmpty() && localBuild != "dev" && savedVersion != null) {
            if (compareVersions(savedVersion, localVersion) > 0) {
                remoteVersion = savedVersion
                updater.markUpdateRequired()
                applyUpdateStage(UpdateStage.READY)
            } else {
                sharedPrefs.edit().remove(PREF_REQUIRED_VERSION).apply()
            }
        }
    }

    private fun showUpdateOverlay() {
        stopReceiver()
        updateOverlay.visibility = View.VISIBLE
        applyUpdateStage(UpdateStage.READY)
    }

    private fun hideUpdateOverlay() {
        updateOverlay.visibility = View.GONE
        updateStage = UpdateStage.NONE
        startReceiver()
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
