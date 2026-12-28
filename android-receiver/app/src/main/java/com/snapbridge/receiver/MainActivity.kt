package com.snapbridge.receiver

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private companion object {
        const val TAG = "SnapBridgeReceiver"
        const val PREFS_NAME = "snapbridge_receiver"
        const val PREF_REQUIRED_VERSION = "required_update_version"
        const val INDICATOR_MS = 3200L
        const val REQUEST_NOTIFICATIONS = 41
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
    private lateinit var overlayPermissionCard: View
    private lateinit var overlayPermissionHint: TextView
    private lateinit var overlayPermissionButton: Button
    private lateinit var aiAutoOpenSwitch: Switch
    private lateinit var aiAppsContainer: LinearLayout
    private lateinit var aiAutoOpenHint: TextView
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
    private var service: ReceiverService? = null
    private var bound = false
    private var latestPhotoFile: File? = null
    private var lastPhotoFrom = ""
    private var lastPhotoTime = ""
    private var overlayDialog: AlertDialog? = null

    private val indicatorHide = Runnable {
        indicator.animate().alpha(0f).setDuration(180).withEndAction {
            indicator.visibility = View.GONE
        }.start()
    }

    private val serviceListener = object : ReceiverService.Listener {
        override fun onReceiverStateChanged() {
            if (isFinishing || isDestroyed) return
            renderStatus()
        }

        override fun onPhotoReceived(file: File, from: String, time: String) {
            if (isFinishing || isDestroyed) return
            latestPhotoFile = file
            lastPhotoFrom = from
            lastPhotoTime = time
            renderLatestPhoto()
            renderSenders()
            showIndicator(getString(R.string.photo_received, from))
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val connected = (binder as? ReceiverService.LocalBinder)?.service ?: return
            service = connected
            bound = true
            connected.setListener(serviceListener)
            connected.setActivityVisible(true)
            renderAll()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
            renderStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContentView(R.layout.activity_main)

        store = ReceiverStore(this)

        bindViews()
        setupInsets()
        setupControls()
        setupUpdateOverlay()
        requestNotificationPermission()
        renderAll()
    }

    override fun onStart() {
        super.onStart()
        try {
            bound = bindService(
                Intent(this, ReceiverService::class.java),
                connection,
                Context.BIND_AUTO_CREATE
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not bind the receiver service", e)
        }
    }

    override fun onResume() {
        super.onResume()
        onReturnedToApp()
        renderOverlayPermission()
        if (updater.updateRequired) {
            stopReceiver()
            if (updateStage == UpdateStage.NONE) {
                showUpdateOverlay()
            }
            startUpdateChecks()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            stopReceiver()
            showOverlayRequiredDialog()
            startUpdateChecks()
            return
        }
        dismissOverlayDialog()
        startReceiver()
        startUpdateChecks()
    }

    override fun onPause() {
        stopUpdateChecks()
        super.onPause()
    }

    override fun onStop() {
        service?.setActivityVisible(false)
        service?.setListener(null)
        if (bound) {
            try {
                unbindService(connection)
            } catch (e: Exception) {
                Log.w(TAG, "Could not unbind the receiver service", e)
            }
        }
        bound = false
        service = null
        super.onStop()
    }

    override fun onDestroy() {
        dismissOverlayDialog()
        stopUpdateChecks()
        updater.release()
        updateHandler.removeCallbacksAndMessages(null)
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

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not ask for the notification permission", e)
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
        overlayPermissionCard = findViewById(R.id.overlayPermissionCard)
        overlayPermissionHint = findViewById(R.id.overlayPermissionHint)
        overlayPermissionButton = findViewById(R.id.overlayPermissionButton)
        aiAutoOpenSwitch = findViewById(R.id.aiAutoOpenSwitch)
        aiAppsContainer = findViewById(R.id.aiAppsContainer)
        aiAutoOpenHint = findViewById(R.id.aiAutoOpenHint)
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
            service?.refreshOngoingNotification()
        }
        clearSenderButton.setOnClickListener {
            store.selectSenderById(null)
            renderSenders()
        }
        overlayPermissionButton.setOnClickListener {
            openOverlayPermissionSettings()
        }
        aiAutoOpenSwitch.setOnCheckedChangeListener { _, checked ->
            if (store.aiAutoOpen != checked) {
                store.aiAutoOpen = checked
                renderAiApps()
            }
        }
    }

    /** Urges the user to allow popups over other apps. The receiver stays off until then. */
    private fun showOverlayRequiredDialog() {
        if (overlayDialog?.isShowing == true) return
        if (isFinishing || isDestroyed) return
        overlayDialog = AlertDialog.Builder(this)
            .setTitle(R.string.permission_title)
            .setMessage(R.string.permission_message)
            .setPositiveButton(R.string.permission_allow) { _, _ ->
                openOverlayPermissionSettings()
            }
            .setNegativeButton(R.string.permission_not_now, null)
            .setOnDismissListener { overlayDialog = null }
            .show()
    }

    private fun dismissOverlayDialog() {
        overlayDialog?.dismiss()
        overlayDialog = null
    }

    /** Opens the Android screen that allows SnapBridge Receiver to show popups over other apps. */
    private fun openOverlayPermissionSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the popup permission settings", e)
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (ignored: Exception) {
                Log.w(TAG, "Could not open the popup permission settings", ignored)
            }
        }
    }

    private fun showIndicator(message: String) {
        indicator.animate().cancel()
        updateHandler.removeCallbacks(indicatorHide)
        indicator.text = "✓ $message"
        indicator.visibility = View.VISIBLE
        indicator.alpha = 0f
        indicator.animate().alpha(1f).setDuration(140).start()
        updateHandler.postDelayed(indicatorHide, INDICATOR_MS)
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
    // Receiver service control
    // ---------------------------------------------------------------------

    private fun startReceiver() {
        ReceiverService.start(this)
        renderStatus()
    }

    private fun stopReceiver() {
        ReceiverService.stop(this)
        renderStatus()
    }

    // ---------------------------------------------------------------------
    // UI rendering
    // ---------------------------------------------------------------------

    private fun renderAll() {
        pairingCode.text = store.pairingCode
        renderOverlayPermission()
        renderAiApps()
        renderSenders()
        renderLatestPhoto()
        renderStatus()
    }

    /** Always shows the popup permission card so the setting stays easy to find. */
    private fun renderOverlayPermission() {
        val allowed = Settings.canDrawOverlays(this)
        overlayPermissionCard.visibility = View.VISIBLE
        overlayPermissionHint.text = getString(
            if (allowed) R.string.overlay_permission_allowed else R.string.overlay_permission_hint
        )
        overlayPermissionButton.text = getString(
            if (allowed) R.string.overlay_permission_change else R.string.overlay_permission_allow
        )
    }

    /** Shows the AI chat apps, with one installed app chosen to open new photos. */
    private fun renderAiApps() {
        aiAutoOpenSwitch.isChecked = store.aiAutoOpen
        val enabled = store.aiAutoOpen
        val installed = AiChatApps.ALL.filter { AiChatApps.isInstalled(this, it.packageName) }
        val target = AiChatApps.resolveTarget(this, store.aiTargetPackage)
        val installedPackages = installed.map { it.packageName }.toSet()

        aiAppsContainer.removeAllViews()
        for (app in AiChatApps.ALL) {
            val isInstalled = installedPackages.contains(app.packageName)
            val selected = isInstalled && target?.packageName == app.packageName
            val row = TextView(this).apply {
                text = when {
                    !isInstalled -> getString(R.string.ai_app_not_installed, app.name)
                    selected -> getString(R.string.ai_app_selected, app.name)
                    else -> app.name
                }
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        when {
                            !isInstalled -> R.color.text_muted
                            selected -> R.color.accent
                            else -> R.color.text
                        }
                    )
                )
                textSize = 14f
                setPadding(0, dp(10), 0, dp(10))
                alpha = if (isInstalled && enabled) 1f else 0.5f
                isClickable = isInstalled
                if (isInstalled) {
                    setOnClickListener {
                        store.setAiTargetPackage(app.packageName)
                        renderAiApps()
                    }
                }
            }
            aiAppsContainer.addView(row)
        }
        aiAutoOpenHint.text = if (installed.isEmpty()) {
            getString(R.string.ai_none_installed)
        } else {
            getString(R.string.ai_auto_open_hint)
        }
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
        val svc = service
        val running = svc?.isListening == true
        statusTitle.text = getString(if (running) R.string.status_on else R.string.status_off)

        val addresses = localIPv4Addresses()
        val addressText = if (addresses.isEmpty()) {
            getString(R.string.no_address)
        } else {
            addresses.joinToString(", ")
        }
        var detail = getString(R.string.status_detail, SnapBridgeProtocol.PORT, addressText)
        val error = svc?.lastError
        if (svc != null && !running && !error.isNullOrBlank()) {
            detail = getString(R.string.status_error, SnapBridgeProtocol.PORT, error)
        } else if (running && svc?.isDiscoveryOk == false) {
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
