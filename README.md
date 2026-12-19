# SnapBridge Local Photo Bridge

SnapBridge sends photos from an Android phone to a Mac over the local network. It works on regular Wi-Fi and when the Mac is connected to the phone's Mobile Hotspot. No IP address needs to be retyped when the network changes.

- `mac-receiver/` — a Swift Package Manager menu bar app for macOS 13 or newer. It listens on port 8765, saves the JPEG, copies it to the clipboard, and shows a draggable thumbnail.
- `android-shutter/` — a single-activity Kotlin Android app (minSdk 26). It finds the Mac with Bonjour, captures with CameraX, and uploads with OkHttp.

## Downloads

Ready-to-use packages are on the GitHub Releases page (the repo is public):

- Mac: https://github.com/zaidkhan005/snapbridge/releases/tag/mac-latest — download `SnapBridge-macOS.zip`, unzip it, and open `SnapBridge.app`.
- Android: https://github.com/zaidkhan005/snapbridge/releases/tag/android-latest — download `SnapBridge-Shutter.apk` and open it on the phone.

The Mac app is ad-hoc signed and not notarized. If macOS blocks the first start, open System Settings > Privacy & Security and click Open Anyway.

## In-app updates (version 1.3)

Both apps keep themselves up to date from these two releases. Each app checks only its own release:

- The Mac app reads `version.txt` from `mac-latest` and downloads `SnapBridge-macOS.zip`.
- The Android app reads `version.txt` from `android-latest` and downloads `SnapBridge-Shutter.apk`.

How it works:

1. The build workflows write the commit SHA of the build into each package: `SnapBridgeBuildId` in the Mac app's `Info.plist` and the `build_id` string resource in the Android app. They also upload a `version.txt` file with the same SHA next to the package.
2. Each app fetches `version.txt` at launch, when it comes to the foreground, and every 2 minutes. The request has a short timeout. If GitHub cannot be reached, the app keeps working.
3. When the SHA in `version.txt` is different from the SHA inside the app, a full-screen update prompt covers the app. The prompt has an `Update now` button that downloads the package and installs it.
   - **Mac:** the receiver stops and the menu items do nothing. The button downloads the zip, unzips it, checks its `SnapBridgeBuildId`, replaces `SnapBridge.app`, and opens the new app. If SnapBridge runs from a temporary location (App Translocation), the prompt asks you to move the app to Applications first.
   - **Android:** discovery stops and the shutter does nothing. The button downloads the APK with a progress bar and opens the Android installer. If Android asks for permission to install unknown apps, the prompt shows an `Install update` button to open the permission screen first. The update restarts the app when it is installed.
4. The app works again only after the new package is installed. Its build id then matches `version.txt`.

Each app has its own release, so only the app that was rebuilt gets the prompt. A push that changes only `android-shutter/` prompts the Android app and not the Mac app. A push that changes only `mac-receiver/` prompts the Mac app and not the Android app. A push that changes both prompts both apps.

Local builds from source, and builds without the workflow properties, have the build id `dev`. They never show the update prompt. The first package with this feature must be installed by hand one time, because older builds do not check for updates.

## How it works

1. The Mac app listens on `0.0.0.0:8765` and advertises `_snapbridge._tcp` with Bonjour. The service name is the Mac's computer name. A Bonjour TXT record carries `id` (a stable id for this Mac) and `name`.
2. The Android app browses for `_snapbridge._tcp` with `NsdManager` on every resume. It resolves each Mac's current IP address and port, fills the `IP:Port` field, and turns the status pill green (`Connected: <Mac name>`).
3. Tapping the shutter takes a photo in memory. The app applies CameraX's rotation value, scales the width down to 1600 px if needed, compresses to 85% JPEG, and posts it to `http://<mac-ip>:<port>/upload` with a 3-second timeout. Each request carries `X-SnapBridge-Device-Id` and `X-SnapBridge-Device-Name` headers.
4. The Mac app writes the bytes to `/tmp/snap_latest.jpg`, writes both the `NSImage` and the file URL to the general pasteboard, and shows the floating thumbnail.

## Device selection (several Macs or phones on one network)

When more than one device runs SnapBridge on the same network, each app remembers which device is yours.

- **On the phone:** the `Devices` button next to the status pill opens a list of the Macs it finds, for example `Zaid's MacBook Pro (192.168.1.5:8765)`. The first time several Macs are found, the list opens by itself. Your choice is saved in `SharedPreferences` and reused after the app restarts. With only one Mac on the network, the app connects to it as before.
- **Shared choice:** when you choose a Mac on the phone, the phone sends `POST /select` with its own id and name to that Mac. The Mac saves your phone as its chosen phone at once, so you do not need to choose it again in the Mac app window.
- **On the Mac:** the `YOUR DEVICES` card in the main window shows `Your phone: <name>`, the Mac's own name (`This Mac: ...`), and a list of phones that have sent a photo or selected this Mac. You can pick another phone there or click `Clear`. The choice is saved in UserDefaults and survives restarts. Photos from any phone still arrive; the choice is only for convenience.

## 1. Build and run `mac-receiver`

Requirements: macOS 13 or newer and the Xcode Command Line Tools (`xcode-select --install`).

### Option A: build a double-click app (recommended)

```bash
cd mac-receiver
./package-app.sh
open SnapBridge.app
```

The script builds the release binary and packs it as `mac-receiver/SnapBridge.app`. Run it again after changing the code; it replaces the app. If the script does not run, start it with `bash package-app.sh`.

The app has only an ad-hoc signature. It is not notarized by Apple. If macOS blocks the first start, open System Settings > Privacy & Security and click Open Anyway, or run `open SnapBridge.app`.

### Option B: build and run from Terminal

```bash
cd mac-receiver
swift build -c release
swift run -c release
```

To start the already-built binary without rebuilding:

```bash
./.build/release/SnapBridgeMac
```

On the first run, allow Local Network access if macOS asks. Allow incoming connections in the firewall.

### Mac app window

The app opens a main window at launch. It shows:

- Receiver status ("Receiver is on", port, Mac address).
- Your devices (chosen phone and known phones, see above).
- Local Network Access status (allowed, denied, or unknown), with a button that opens System Settings and a Check again button.
- An "Open SnapBridge at login" toggle. It uses `SMAppService` and may show a note when macOS needs approval.

### Mac menu bar

The camera icon in the menu bar contains:

- `Open SnapBridge` (Cmd+O) — opens the main window.
- `Edit Last Photo` (Cmd+E) — opens the photo editor for `/tmp/snap_latest.jpg`.
- `Mac IP (en0): <ip>:8765` — the current IPv4 address, refreshed every 3 seconds and when the menu opens.
- `Test Thumbnail` — shows the floating thumbnail with a sample image.
- `Quit`.

### What a received photo does

- Saved to `/tmp/snap_latest.jpg`.
- Copied to the clipboard as an image plus a file URL. Press Cmd+V in a browser or chat app to paste the image.
- Shown in a 220x160 floating panel in the bottom-right corner of the main screen, 20 px from the edges.
- The panel closes after 15 seconds. Hovering over it pauses the timer. The X in the top-left closes it at once.
- Drag the thumbnail into Chrome, Safari, or Claude Desktop to attach the JPEG file.
- Click the thumbnail to open the photo editor. In the editor:
  - **Brush** is the default tool. Drag on the photo to draw freehand strokes with the selected color (red, yellow, green, blue, white, black) and thickness. Use Undo to remove the last stroke and Clear to remove all marks.
  - **Cut** keeps only the rectangular part you drag over the photo. Use full picture removes the cut.
  - The pulsing orange **HOLD + DRAG** card at the bottom shows the new picture (cut and brush strokes applied). A large arrow points right with the text INTO YOUR CHAT. Hold and drag the card into your chat; the app also copies the new picture to the clipboard and closes the editor when the drag ends. A plain click on the card copies the picture without closing the editor.

### Optional local test

With the Mac app running, this command sends a JPEG without using the phone:

```bash
curl -v -X POST \
  -H "Content-Type: image/jpeg" \
  -H "X-SnapBridge-Device-Id: testphone" \
  -H "X-SnapBridge-Device-Name: Test%20Phone" \
  --data-binary @/path/to/photo.jpg \
  http://127.0.0.1:8765/upload
```

To select this Mac from a test phone:

```bash
curl -v -X POST \
  -H "X-SnapBridge-Device-Id: testphone" \
  -H "X-SnapBridge-Device-Name: Test%20Phone" \
  -H "Content-Length: 0" \
  http://127.0.0.1:8765/select
```

The server also accepts clients that send `Expect: 100-continue`. The body size limit is 25 MB.

## 2. Build and install `android-shutter`

Requirements:

- JDK 17
- Android SDK Platform 35
- Android SDK Build-Tools 35.0.0
- Android SDK Platform-Tools (`adb`)
- `ANDROID_HOME` or `ANDROID_SDK_ROOT` set to the Android SDK path

The included Gradle wrapper downloads Gradle 8.9 and the project's build plugins.

Build the debug APK:

```bash
cd android-shutter
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Install it on a connected phone with USB debugging enabled:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows, use `gradlew.bat assembleDebug` instead of `./gradlew assembleDebug`.

You can also build and install in one step:

```bash
./gradlew installDebug
```

## Using the phone app (version 1.3)

1. Connect the phone and the Mac to the same Wi-Fi network, **or** turn on the phone's Mobile Hotspot and join it from the Mac.
2. Start the Mac receiver.
3. Open SnapBridge Shutter and allow camera access.
4. Wait for the top pill to turn green: `Connected: <Mac name>`. If several Macs are on the network, tap `Devices` (or the pill) and pick your Mac. The app remembers your choice.
5. Tap the large shutter button. A white flash confirms the capture. The indicator above the shutter shows `✓ Sent to Mac clipboard` on success, or a red error message on failure.
6. Tap the preview to focus before taking a photo.

### Camera switch and zoom

- The `Flip` button to the left of the shutter moves to the next camera on the phone: Back, then other back cameras, then Front. A message shows the camera name. The button is dim when the phone has only one camera.
- The row above the shutter has a slider, `-` and `+` buttons, and a zoom label such as `1.5×`. The slider runs from 1.0x to the phone's maximum zoom. The row is dim when the camera has no zoom.
- The captured photo uses the selected camera and zoom.

### Manual fallback

If discovery is blocked on the network, the app keeps an editable `IP:Port` field under the status pill.

1. Read the Mac's address and port from the menu bar, for example `192.168.43.27:8765`.
2. Type it into the field, or edit the auto-filled value.
3. Tap `Use` or press the keyboard's Done key.

The value is saved in `SharedPreferences` and reused after the app restarts. A valid edit selects manual mode at once. On the next resume, automatic discovery runs again and replaces the manual value when it finds the Mac. If discovery finds nothing, the saved manual value is used as a fallback.

## Network notes and troubleshooting

- Hotspot mode: start the Android hotspot first, then join it from the Mac. The Mac receiver listens on all interfaces, so the phone finds it on the hotspot network. When the hotspot gives the Mac a new address, the next discovery fills the new address automatically.
- Status stays on "Searching": make sure both devices are on the same network and that client isolation is off on the Wi-Fi router. Check that the Mac's Local Network permission is allowed in System Settings, and allow incoming connections in the firewall. Then use the manual `IP:Port` fallback.
- Several Macs on one network: the phone lists all of them under `Devices`. The list marks the chosen Mac with a check mark. If your saved Mac is not on the network now, the app asks you to choose again.
- `POST /upload` returns 404 or 405: use `POST` and the exact path `/upload`.
- `POST /select` returns 400: send the `X-SnapBridge-Device-Id` header.
- Security: this bridge has no pairing or authentication. Anyone on the same local network can post an image to port 8765. Use it only on trusted networks.
