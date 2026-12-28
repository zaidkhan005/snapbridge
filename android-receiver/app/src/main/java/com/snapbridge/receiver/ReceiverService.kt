package com.snapbridge.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.DragEvent
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Keeps the receiver on while the app is not on screen. It runs as a
 * foreground service with a silent ongoing notification, so photos can
 * arrive while the user is in other apps, for example the sender app on the
 * same phone. New photos pop up in a floating window that the user can hold
 * and drag into another app, for example an AI chat. If popups over other
 * apps are not allowed, the photo shows as a silent notification instead.
 */
class ReceiverService : Service(), ReceiverHttpServer.Backend {

    interface Listener {
        fun onReceiverStateChanged()
        fun onPhotoReceived(file: File, from: String, time: String)
    }

    inner class LocalBinder : Binder() {
        val service: ReceiverService get() = this@ReceiverService
    }

    companion object {
        private const val TAG = "SnapBridgeReceiver"
        private const val ACTION_START = "com.snapbridge.receiver.action.START"
        private const val ACTION_STOP = "com.snapbridge.receiver.action.STOP"
        private const val CHANNEL_ONGOING = "snapbridge_listening"
        private const val CHANNEL_PHOTOS = "snapbridge_photos"
        private const val NOTIF_ONGOING = 8765
        private const val NOTIF_PHOTO = 8766
        private const val NSD_RETRY_MS = 5000L

        /** Starts the receiver as a foreground service. */
        fun start(context: Context) {
            val intent = Intent(context, ReceiverService::class.java).setAction(ACTION_START)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not start receiver service", e)
            }
        }

        /** Stops listening and removes the ongoing notice. */
        fun stop(context: Context) {
            try {
                context.startService(Intent(context, ReceiverService::class.java).setAction(ACTION_STOP))
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop receiver service", e)
            }
        }
    }

    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var store: ReceiverStore
    private lateinit var nsdManager: NsdManager
    private lateinit var server: ReceiverHttpServer
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var nsdActive = false
    private var discoveryOk = false
    private var multicastLock: WifiManager.MulticastLock? = null
    private var listening = false
    private var activityVisible = false
    private var listener: Listener? = null
    private var lastPhotoFrom = ""
    private var lastPhotoTime = ""
    private var latestPhotoFile: File? = null
    private val networkCallbacks = ArrayList<ConnectivityManager.NetworkCallback>()

    // Floating photo popup over other apps
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayFile: File? = null
    private var overlayBitmap: Bitmap? = null
    private var overlayLongPress: Runnable? = null

    private val registerRetry = Runnable {
        if (nsdActive && !discoveryOk) {
            registerService()
        }
    }

    private val networkRefresh = Runnable {
        if (!listening) return@Runnable
        // The phone moved to a new network, for example to its hotspot.
        // Listen on the new address and advertise again so senders find it.
        acquireMulticastLock()
        registerService()
    }

    val isListening: Boolean
        get() = listening && server.isRunning

    val lastError: String?
        get() = server.lastError

    val isDiscoveryOk: Boolean
        get() = discoveryOk

    override fun onCreate() {
        super.onCreate()
        store = ReceiverStore(this)
        nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
        server = ReceiverHttpServer(SnapBridgeProtocol.PORT, this) { message ->
            Log.w(TAG, message)
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        createChannels()
        clearRecentPhotos()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopListeningNow()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!enterForeground()) return START_NOT_STICKY
        if (!listening) {
            startListening()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        removePhotoOverlay()
        stopListeningNow()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** Stops the server, Bonjour and the ongoing notice. Keeps the service object alive. */
    private fun stopListeningNow() {
        handler.removeCallbacks(registerRetry)
        handler.removeCallbacks(networkRefresh)
        removePhotoOverlay()
        listening = false
        stopNetworkWatch()
        stopRegistration()
        releaseMulticastLock()
        try {
            server.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Could not stop receiver", e)
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.w(TAG, "Could not remove the ongoing notice", e)
        }
        notifyState()
    }

    // ---------------------------------------------------------------------
    // Calls from MainActivity
    // ---------------------------------------------------------------------

    fun setListener(value: Listener?) {
        listener = value
    }

    fun setActivityVisible(visible: Boolean) {
        activityVisible = visible
        if (visible) {
            NotificationManagerCompat.from(this).cancel(NOTIF_PHOTO)
            removePhotoOverlay()
        }
    }

    /** Rebuilds the ongoing notification, for example after a new pair code. */
    fun refreshOngoingNotification() {
        if (!listening) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            manager.notify(NOTIF_ONGOING, buildOngoingNotification())
        } catch (e: SecurityException) {
            Log.w(TAG, "Notifications are not allowed", e)
        }
    }

    // ---------------------------------------------------------------------
    // Foreground service
    // ---------------------------------------------------------------------

    private fun enterForeground(): Boolean {
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ONGOING, buildOngoingNotification(), type)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the foreground service", e)
            stopSelf()
            false
        }
    }

    private fun createChannels() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // The ongoing notice is silent and quiet in the shade.
        val ongoing = NotificationChannel(
            CHANNEL_ONGOING,
            getString(R.string.channel_listening),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_listening_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        // Fallback photo notices pop up at the top of the screen, without sound.
        val photos = NotificationChannel(
            CHANNEL_PHOTOS,
            getString(R.string.channel_photos),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.channel_photos_description)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }

        manager.createNotificationChannel(ongoing)
        manager.createNotificationChannel(photos)
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOngoingNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ReceiverService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notice_listening_title))
            .setContentText(getString(R.string.notice_listening_text, store.pairingCode))
            .setContentIntent(openAppIntent())
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.notice_stop), stopIntent)
            .build()
    }

    /** Fallback when popups over other apps are not allowed: shows the photo at the top of the screen. */
    private fun postPhotoNotification(file: File, from: String) {
        val bitmap: Bitmap? = try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (e: Exception) {
            Log.w(TAG, "Could not decode photo for the notice", e)
            null
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_PHOTOS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notice_photo_title))
            .setContentText(getString(R.string.notice_photo_text, from))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        if (bitmap != null) {
            builder.setLargeIcon(bitmap)
            builder.setStyle(
                NotificationCompat.BigPictureStyle()
                    .bigPicture(bitmap)
                    .bigLargeIcon(null as Bitmap?)
            )
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            manager.notify(NOTIF_PHOTO, builder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "Notifications are not allowed", e)
        }
    }

    // ---------------------------------------------------------------------
    // Server, Bonjour and multicast
    // ---------------------------------------------------------------------

    private fun startListening() {
        listening = true
        try {
            server.start()
        } catch (e: Exception) {
            Log.w(TAG, "Could not start receiver", e)
        }
        registerService()
        acquireMulticastLock()
        startNetworkWatch()
        notifyState()
    }

    private fun scheduleNetworkRefresh() {
        handler.removeCallbacks(networkRefresh)
        handler.postDelayed(networkRefresh, 900L)
    }

    private fun startNetworkWatch() {
        stopNetworkWatch()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkRefresh()
            override fun onLost(network: Network) = scheduleNetworkRefresh()
            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties
            ) = scheduleNetworkRefresh()
        }
        try {
            cm.registerDefaultNetworkCallback(listener)
            networkCallbacks.add(listener)
        } catch (e: Exception) {
            Log.w(TAG, "Could not watch network changes", e)
        }
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            val local = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = scheduleNetworkRefresh()
                override fun onLost(network: Network) = scheduleNetworkRefresh()
                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties
                ) = scheduleNetworkRefresh()
            }
            cm.registerNetworkCallback(request, local)
            networkCallbacks.add(local)
        } catch (e: Exception) {
            Log.w(TAG, "Could not watch local networks", e)
        }
    }

    private fun stopNetworkWatch() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        for (callback in networkCallbacks) {
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop network watch", e)
            }
        }
        networkCallbacks.clear()
    }

    private fun deviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isEmpty()) "Android device" else model
    }

    private fun registerService() {
        stopRegistration()
        nsdActive = true
        discoveryOk = false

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
                notifyState()
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed: $errorCode")
                discoveryOk = false
                notifyState()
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
            notifyState()
            handler.removeCallbacks(registerRetry)
            handler.postDelayed(registerRetry, NSD_RETRY_MS)
        }
    }

    private fun stopRegistration() {
        val listener = registrationListener
        registrationListener = null
        nsdActive = false
        if (listener != null) {
            try {
                nsdManager.unregisterService(listener)
            } catch (e: Exception) {
                Log.w(TAG, "Could not unregister NSD service", e)
            }
        }
    }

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
    // Receiver backend: called from server threads
    // ---------------------------------------------------------------------

    override fun pair(code: String): String? = store.pair(code)

    override fun isPaired(token: String): Boolean = store.isPaired(token)

    override fun selectSender(id: String, name: String): Boolean {
        if (id.isBlank()) return false
        store.selectSender(id, name)
        handler.post { notifyState() }
        return true
    }

    override fun receivePhoto(jpeg: ByteArray, id: String, name: String): Boolean {
        val saved = savePhoto(jpeg) ?: return false
        store.rememberSender(id, name, selectIfNone = true)
        val display = name.trim().ifEmpty { "Phone" }
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        handler.post { deliverPhoto(saved, display, time) }
        return true
    }

    private fun deliverPhoto(file: File, from: String, time: String) {
        latestPhotoFile = file
        lastPhotoFrom = from
        lastPhotoTime = time
        if (activityVisible) {
            listener?.onPhotoReceived(file, from, time)
            listener?.onReceiverStateChanged()
        } else if (!openInAiChatApp(file)) {
            showPhotoOverlay(file, from)
        }
    }

    /**
     * Opens the chosen AI chat app with the photo attached, so the user can send
     * it without dragging. Returns true when the app opened. Android needs
     * "Display over other apps" to open an app from the background.
     */
    private fun openInAiChatApp(file: File): Boolean {
        if (!store.aiAutoOpen) return false
        if (!Settings.canDrawOverlays(this)) return false
        val target = AiChatApps.resolveTarget(this, store.aiTargetPackage) ?: return false
        val uri = try {
            FileProvider.getUriForFile(this, "$packageName.updates", file)
        } catch (e: Exception) {
            Log.w(TAG, "Could not share the photo with ${target.packageName}", e)
            return false
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(
                contentResolver,
                getString(R.string.overlay_photo_title),
                uri
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(target.packageName)
        }
        if (send.resolveActivity(packageManager) == null) {
            Log.w(TAG, "No share screen in ${target.packageName}")
            return false
        }
        return try {
            grantUriPermission(target.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(send)
            removePhotoOverlay()
            NotificationManagerCompat.from(this).cancel(NOTIF_PHOTO)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not open ${target.packageName}", e)
            false
        }
    }

    // ---------------------------------------------------------------------
    // Floating photo popup over other apps
    // ---------------------------------------------------------------------

    /** Shows the photo in a floating popup. Falls back to a notification when popups are not allowed. */
    private fun showPhotoOverlay(file: File, from: String) {
        if (!Settings.canDrawOverlays(this)) {
            postPhotoNotification(file, from)
            return
        }
        val wm = windowManager ?: getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val bitmap = decodeOverlayPhoto(file)
        if (wm == null || bitmap == null) {
            postPhotoNotification(file, from)
            return
        }
        overlayFile = file
        val existing = overlayView
        if (existing != null) {
            val oldBitmap = overlayBitmap
            overlayBitmap = bitmap
            existing.findViewById<ImageView>(R.id.overlayPhoto).setImageBitmap(bitmap)
            existing.findViewById<TextView>(R.id.overlayFrom).text =
                getString(R.string.overlay_from, from)
            existing.animate().cancel()
            existing.alpha = 0f
            existing.animate().alpha(1f).setDuration(160).start()
            try {
                oldBitmap?.recycle()
            } catch (e: Exception) {
            }
            return
        }
        try {
            val view = LayoutInflater.from(this).inflate(R.layout.overlay_photo, null)
            val photo = view.findViewById<ImageView>(R.id.overlayPhoto)
            photo.setImageBitmap(bitmap)
            view.findViewById<TextView>(R.id.overlayFrom).text =
                getString(R.string.overlay_from, from)
            view.findViewById<TextView>(R.id.overlayHint).text = getString(R.string.overlay_drag_hint)
            view.findViewById<View>(R.id.overlayClose).setOnClickListener { removePhotoOverlay() }
            attachOverlayTouch(view, photo)
            val params = buildOverlayParams()
            wm.addView(view, params)
            overlayView = view
            overlayParams = params
            overlayBitmap = bitmap
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(160).start()
        } catch (e: Exception) {
            Log.w(TAG, "Could not show the photo popup", e)
            overlayView = null
            overlayParams = null
            try {
                bitmap.recycle()
            } catch (ignored: Exception) {
            }
            postPhotoNotification(file, from)
        }
    }

    /** The photo popup is small, so a scaled copy is enough. */
    private fun decodeOverlayPhoto(file: File): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / (sample * 2) >= 720) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (e: Exception) {
            Log.w(TAG, "Could not decode the popup photo", e)
            null
        }
    }

    private fun buildOverlayParams(): WindowManager.LayoutParams {
        val metrics = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = (metrics.widthPixels - dp(196)).coerceAtLeast(0)
        params.y = dp(96)
        return params
    }

    /** Touch on the popup: move it around, or hold it to drag the photo into another app. */
    private fun attachOverlayTouch(root: View, photo: ImageView) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var startParamX = 0
        var startParamY = 0
        var moved = false
        var dragging = false

        val longPress = Runnable {
            if (overlayView !== root || moved || dragging) return@Runnable
            val file = overlayFile ?: return@Runnable
            if (startPhotoDrag(photo, file)) {
                dragging = true
                root.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
            }
        }
        overlayLongPress = longPress

        photo.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> true
                DragEvent.ACTION_DRAG_ENDED -> {
                    dragging = false
                    root.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    true
                }
                else -> true
            }
        }

        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    val p = overlayParams
                    startParamX = p?.x ?: 0
                    startParamY = p?.y ?: 0
                    moved = false
                    dragging = false
                    overlayLongPress?.let { handler.removeCallbacks(it) }
                    handler.postDelayed(longPress, 320L)
                    root.animate().cancel()
                    root.alpha = 1f
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (dragging) return@setOnTouchListener true
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        overlayLongPress?.let { handler.removeCallbacks(it) }
                    }
                    if (moved) {
                        val p = overlayParams ?: return@setOnTouchListener true
                        val wm = windowManager ?: return@setOnTouchListener true
                        val metrics = resources.displayMetrics
                        val maxX = (metrics.widthPixels - root.width).coerceAtLeast(0)
                        val maxY = (metrics.heightPixels - root.height).coerceAtLeast(0)
                        p.x = (startParamX + dx.toInt()).coerceIn(0, maxX)
                        p.y = (startParamY + dy.toInt()).coerceIn(0, maxY)
                        try {
                            wm.updateViewLayout(root, p)
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not move the photo popup", e)
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    overlayLongPress?.let { handler.removeCallbacks(it) }
                    true
                }

                else -> true
            }
        }
    }

    /** Starts a global drag of the photo file, so a chat app can take the drop. */
    private fun startPhotoDrag(photo: View, file: File): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(this, "$packageName.updates", file)
            val clip = ClipData.newUri(
                contentResolver,
                getString(R.string.overlay_photo_title),
                uri
            )
            val flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
            photo.startDragAndDrop(clip, View.DragShadowBuilder(photo), null, flags)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the photo drag", e)
            false
        }
    }

    private fun removePhotoOverlay() {
        overlayLongPress?.let { handler.removeCallbacks(it) }
        overlayLongPress = null
        overlayFile = null
        val view = overlayView
        overlayView = null
        overlayParams = null
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (e: Exception) {
                Log.w(TAG, "Could not remove the photo popup", e)
            }
        }
        val bitmap = overlayBitmap
        overlayBitmap = null
        try {
            bitmap?.recycle()
        } catch (e: Exception) {
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun notifyState() {
        if (activityVisible) {
            listener?.onReceiverStateChanged()
        }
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
}
