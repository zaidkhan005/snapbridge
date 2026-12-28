from pathlib import Path
import sys


def edit(path, old, new):
    p = Path(path)
    text = p.read_text(encoding="utf-8")
    count = text.count(old)
    if count != 1:
        print(f"FAILED {path}: pattern count {count}")
        sys.exit(1)
    p.write_text(text.replace(old, new, 1), encoding="utf-8")
    print("OK", path)


# 1. AndroidManifest.xml: package visibility for the AI chat apps.
edit(
    "android-receiver/app/src/main/AndroidManifest.xml",
    r'''    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />

    <application''',
    r'''    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />

    <queries>
        <package android:name="com.openai.chatgpt" />
        <package android:name="com.anthropic.claude" />
        <package android:name="com.google.android.apps.bard" />
        <package android:name="com.deepseek.chat" />
        <package android:name="ai.perplexity.app.android" />
        <package android:name="com.microsoft.copilot" />
        <package android:name="ai.x.grok" />
        <package android:name="com.facebook.stella" />
    </queries>

    <application''',
)

# 2. strings.xml: AI auto-open strings.
edit(
    "android-receiver/app/src/main/res/values/strings.xml",
    r'''    <string name="overlay_drag_hint">Hold + drag into your chat</string>''',
    r'''    <string name="ai_section">AI CHAT AUTO-OPEN</string>
    <string name="ai_auto_open_title">Open new photos in an AI chat app automatically</string>
    <string name="ai_auto_open_hint">A new photo opens the selected app with the photo attached and ready to send. SnapBridge Receiver cannot tap Send for you. Auto-open needs \"Display over other apps\" above. When auto-open is off, the photo pops up instead.</string>
    <string name="ai_none_installed">No supported AI chat app is installed. Install one, or use the floating photo popup.</string>
    <string name="ai_app_not_installed">%1$s  (not installed)</string>
    <string name="ai_app_selected">✓ %1$s</string>

    <string name="overlay_drag_hint">Hold + drag into your chat</string>''',
)

# 3. activity_main.xml: AI chat auto-open card before the pairing card.
edit(
    "android-receiver/app/src/main/res/layout/activity_main.xml",
    r'''            <LinearLayout
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:layout_marginTop="12dp"
                android:background="@drawable/bg_card"
                android:orientation="vertical"
                android:padding="18dp">

                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:letterSpacing="0.12"
                    android:text="@string/pairing_section"''',
    r'''            <LinearLayout
                android:id="@+id/aiAutoOpenCard"
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:layout_marginTop="12dp"
                android:background="@drawable/bg_card"
                android:orientation="vertical"
                android:padding="18dp">

                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:letterSpacing="0.12"
                    android:text="@string/ai_section"
                    android:textColor="@color/accent"
                    android:textSize="11sp"
                    android:textStyle="bold" />

                <LinearLayout
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginTop="8dp"
                    android:gravity="center_vertical"
                    android:orientation="horizontal">

                    <TextView
                        android:layout_width="0dp"
                        android:layout_height="wrap_content"
                        android:layout_weight="1"
                        android:text="@string/ai_auto_open_title"
                        android:textColor="@color/text"
                        android:textSize="14sp" />

                    <Switch
                        android:id="@+id/aiAutoOpenSwitch"
                        android:layout_width="wrap_content"
                        android:layout_height="wrap_content"
                        android:contentDescription="@string/ai_auto_open_title" />
                </LinearLayout>

                <LinearLayout
                    android:id="@+id/aiAppsContainer"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginTop="4dp"
                    android:orientation="vertical" />

                <TextView
                    android:id="@+id/aiAutoOpenHint"
                    android:layout_width="match_parent"
                    android:layout_height="wrap_content"
                    android:layout_marginTop="6dp"
                    android:lineSpacingExtra="2dp"
                    android:text="@string/ai_auto_open_hint"
                    android:textColor="@color/text_muted"
                    android:textSize="12sp" />
            </LinearLayout>

            <LinearLayout
                android:layout_width="match_parent"
                android:layout_height="wrap_content"
                android:layout_marginTop="12dp"
                android:background="@drawable/bg_card"
                android:orientation="vertical"
                android:padding="18dp">

                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:letterSpacing="0.12"
                    android:text="@string/pairing_section"''',
)

# 4. ReceiverStore.kt: save the auto-open switch and the chosen app.
edit(
    "android-receiver/app/src/main/java/com/snapbridge/receiver/ReceiverStore.kt",
    r'''        private const val KEY_SELECTED = "selected_sender_id"
        private const val MAX_TOKENS = 32''',
    r'''        private const val KEY_SELECTED = "selected_sender_id"
        private const val KEY_AI_AUTO_OPEN = "ai_auto_open"
        private const val KEY_AI_TARGET = "ai_target_package"
        private const val MAX_TOKENS = 32''',
)
edit(
    "android-receiver/app/src/main/java/com/snapbridge/receiver/ReceiverStore.kt",
    r'''    // MARK: - Senders''',
    r'''    // MARK: - AI chat auto-open

    /** True when a new photo should open the chosen AI chat app by itself. */
    var aiAutoOpen: Boolean
        @Synchronized get() = prefs.getBoolean(KEY_AI_AUTO_OPEN, true)
        @Synchronized set(value) {
            prefs.edit().putBoolean(KEY_AI_AUTO_OPEN, value).apply()
        }

    /** Package name of the chosen AI chat app. Null means pick the first installed one. */
    val aiTargetPackage: String?
        @Synchronized get() = prefs.getString(KEY_AI_TARGET, null)?.takeIf { it.isNotEmpty() }

    @Synchronized
    fun setAiTargetPackage(packageName: String?) {
        if (packageName.isNullOrBlank()) {
            prefs.edit().remove(KEY_AI_TARGET).apply()
        } else {
            prefs.edit().putString(KEY_AI_TARGET, packageName).apply()
        }
    }

    // MARK: - Senders''',
)

# 5. MainActivity.kt: show the AI chat list and save the choice.
main = "android-receiver/app/src/main/java/com/snapbridge/receiver/MainActivity.kt"
edit(
    main,
    r'''import android.widget.TextView
import androidx.activity.ComponentActivity''',
    r'''import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity''',
)
edit(
    main,
    r'''    private lateinit var overlayPermissionButton: Button
    private lateinit var latestPhoto: ImageView''',
    r'''    private lateinit var overlayPermissionButton: Button
    private lateinit var aiAutoOpenSwitch: Switch
    private lateinit var aiAppsContainer: LinearLayout
    private lateinit var aiAutoOpenHint: TextView
    private lateinit var latestPhoto: ImageView''',
)
edit(
    main,
    r'''        overlayPermissionButton = findViewById(R.id.overlayPermissionButton)
        latestPhoto = findViewById(R.id.latestPhoto)''',
    r'''        overlayPermissionButton = findViewById(R.id.overlayPermissionButton)
        aiAutoOpenSwitch = findViewById(R.id.aiAutoOpenSwitch)
        aiAppsContainer = findViewById(R.id.aiAppsContainer)
        aiAutoOpenHint = findViewById(R.id.aiAutoOpenHint)
        latestPhoto = findViewById(R.id.latestPhoto)''',
)
edit(
    main,
    r'''        overlayPermissionButton.setOnClickListener {
            openOverlayPermissionSettings()
        }
    }''',
    r'''        overlayPermissionButton.setOnClickListener {
            openOverlayPermissionSettings()
        }
        aiAutoOpenSwitch.setOnCheckedChangeListener { _, checked ->
            if (store.aiAutoOpen != checked) {
                store.aiAutoOpen = checked
                renderAiApps()
            }
        }
    }''',
)
edit(
    main,
    r'''    private fun renderAll() {
        pairingCode.text = store.pairingCode
        renderOverlayPermission()
        renderSenders()''',
    r'''    private fun renderAll() {
        pairingCode.text = store.pairingCode
        renderOverlayPermission()
        renderAiApps()
        renderSenders()''',
)
edit(
    main,
    r'''    private fun renderLatestPhoto() {''',
    r'''    /** Shows the AI chat apps, with one installed app chosen to open new photos. */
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

    private fun renderLatestPhoto() {''',
)

# 6. ReceiverService.kt: open the chosen AI app with the photo attached.
edit(
    "android-receiver/app/src/main/java/com/snapbridge/receiver/ReceiverService.kt",
    r'''        } else {
            showPhotoOverlay(file, from)
        }
    }

    // ---------------------------------------------------------------------
    // Floating photo popup over other apps''',
    r'''        } else if (!openInAiChatApp(file)) {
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
    // Floating photo popup over other apps''',
)

# 7. Version 1.7 and release notes.
edit(
    "android-receiver/app/build.gradle.kts",
    r'''val snapbridgeVersionName = "1.6"''',
    r'''val snapbridgeVersionName = "1.7"''',
)
edit(
    "android-receiver/RELEASE_NOTES.txt",
    "Version 1.6:",
    r'''Version 1.7: new photos can open your AI chat app by themselves with the photo attached. The receiver screen has a new "AI chat auto-open" card with ChatGPT, Claude, Gemini, DeepSeek, Perplexity, Microsoft Copilot, Grok and Meta AI. It selects an installed app for you; tap another app to change it. SnapBridge Receiver cannot tap Send for you, so tap Send in the chat app. Auto-open needs "Display over other apps".
Version 1.6:''',
)

# 8. Remove the one-time patch helpers.
for helper in [
    ".github/scripts/patch_ai.py",
    ".github/workflows/patch-ai-auto-open.yml",
]:
    p = Path(helper)
    if p.exists():
        p.unlink()
print("PATCH DONE")
