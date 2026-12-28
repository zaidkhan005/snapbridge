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


main = "android-receiver/app/src/main/java/com/snapbridge/receiver/MainActivity.kt"
edit(
    main,
    r'''import android.Manifest
import android.content.ComponentName''',
    r'''import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName''',
)
edit(
    main,
    r'''    private var lastPhotoFrom = ""
    private var lastPhotoTime = ""''',
    r'''    private var lastPhotoFrom = ""
    private var lastPhotoTime = ""
    private var overlayDialog: AlertDialog? = null''',
)
edit(
    main,
    r'''            startUpdateChecks()
            return
        }
        startReceiver()
        startUpdateChecks()
    }''',
    r'''            startUpdateChecks()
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
    }''',
)
edit(
    main,
    r'''    override fun onDestroy() {
        stopUpdateChecks()''',
    r'''    override fun onDestroy() {
        dismissOverlayDialog()
        stopUpdateChecks()''',
)
edit(
    main,
    r'''    /** Opens the Android screen that allows SnapBridge Receiver to show popups over other apps. */''',
    r'''    /** Urges the user to allow popups over other apps. The receiver stays off until then. */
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

    /** Opens the Android screen that allows SnapBridge Receiver to show popups over other apps. */''',
)

edit(
    "android-receiver/app/src/main/res/values/strings.xml",
    r'''    <string name="overlay_permission_change">Change in settings</string>''',
    r'''    <string name="overlay_permission_change">Change in settings</string>
    <string name="permission_title">Permission needed</string>
    <string name="permission_message">SnapBridge Receiver needs \"Display over other apps\" to show new photos as a popup and to open your AI chat app by itself. Allow it in the next screen to use the receiver.</string>
    <string name="permission_allow">Allow</string>
    <string name="permission_not_now">Not now</string>''',
)

edit(
    "android-receiver/app/build.gradle.kts",
    r'''val snapbridgeVersionName = "1.7"''',
    r'''val snapbridgeVersionName = "1.8"''',
)

edit(
    "android-receiver/RELEASE_NOTES.txt",
    "Version 1.7:",
    r'''Version 1.8: if "Display over other apps" is not allowed, SnapBridge Receiver now shows a popup that asks for it and stays off until you allow it.
Version 1.7:''',
)

for helper in [
    ".github/scripts/patch_ai.py",
    ".github/workflows/patch-ai-auto-open.yml",
]:
    p = Path(helper)
    if p.exists():
        p.unlink()
print("PATCH DONE")
