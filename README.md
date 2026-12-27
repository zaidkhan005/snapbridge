# SnapBridge Local Photo Bridge

SnapBridge sends photos from a phone to a computer or to another phone over the local network. It works on regular Wi-Fi and when the computer is connected to the phone's Mobile Hotspot. No IP address needs to be retyped when the network changes.

All apps speak the same protocol, so any sender works with any receiver:

| App | Folder | Role | Platform |
| --- | --- | --- | --- |
| SnapBridge Shutter | `android-shutter/` | Sender (take photos and send) | Android 8.0+ |
| SnapBridge Shutter | `ios-shutter/` | Sender (take photos and send) | iOS / iPadOS 16+ |
| SnapBridge (Mac) | `mac-receiver/` | Receiver | macOS 13+ |
| SnapBridge Receiver | `windows-receiver/` | Receiver | Windows 10 / 11 (x64) |
| SnapBridge Receiver | `android-receiver/` | Receiver | Android 8.0+ |
| SnapBridge Receiver | `ios-receiver/` | Receiver | iOS / iPadOS 16+ |

| Sender \ Receiver | Mac | Windows | Android | iPhone / iPad |
| --- | --- | --- | --- | --- |
| Android phone (SnapBridge Shutter) | yes | yes | yes | yes |
| iPhone / iPad (SnapBridge Shutter) | yes | yes | yes | yes |

- The Mac and Windows receivers run in the background (menu bar / notification area) and always listen.
- The Android and iOS receivers also listen in the background. The Android receiver runs a foreground service with a silent ongoing notice. The iOS receiver uses background audio mode with a silent notice. Photos that arrive while you use other apps pop up as a silent notification with the picture. You can turn background listening on or off in the iOS app; tap Stop in the Android notice to stop the receiver.
- Every receiver shows a 6-digit pairing code. A sender pairs with each receiver one time.
- Received photos are saved on every receiver. They are also copied to the clipboard on Mac, Windows and iOS (not on the Android receiver).

## Downloads

Ready-to-use packages are on the GitHub Releases page (the repo is public):

- Mac: https://github.com/zaidkhan005/snapbridge/releases/tag/mac-latest — download `SnapBridge-macOS.zip`, unzip it, and open `SnapBridge.app`.
- Windows: https://github.com/zaidkhan005/snapbridge/releases/tag/win-latest — download `SnapBridge-Windows.zip`, unzip it, and open `SnapBridge.exe`. The app starts in the notification area. If Windows Firewall asks, allow SnapBridge on private networks.
- Android sender: https://github.com/zaidkhan005/snapbridge/releases/tag/android-latest — download `SnapBridge-Shutter.apk` and open it on the phone.
- Android receiver: https://github.com/zaidkhan005/snapbridge/releases/tag/android-receiver-latest — download `SnapBridge-Receiver.apk` and open it on the phone or tablet.
- iPhone / iPad sender: https://github.com/zaidkhan005/snapbridge/releases/tag/ios-shutter-latest — download `SnapBridge-Shutter-iOS.ipa`.
- iPhone / iPad receiver: https://github.com/zaidkhan005/snapbridge/releases/tag/ios-receiver-latest — download `SnapBridge-Receiver-iOS.ipa`.

The Mac app is ad-hoc signed and not notarized. If macOS blocks the first start, open System Settings > Privacy & Security and click Open Anyway.

The Windows app has no code signature, so SmartScreen may warn on the first start. Click `More info` and then `Run anyway`.

The two iOS packages are unsigned IPAs (there is no Apple Developer certificate). Install them with a sideload tool such as AltStore, SideStore, or Sideloadly. The tool signs the app with your Apple ID. On the device, allow Camera access (sender) or Local Network, Notifications and Photos access (receiver) when iOS asks.

## In-app updates

The Mac, Android and Windows apps keep themselves up to date from their own releases. Each app checks only its own release:

| App | Release tag | Package |
| --- | --- | --- |
| Mac receiver | `mac-latest` | `SnapBridge-macOS.zip` |
| Android sender | `android-latest` | `SnapBridge-Shutter.apk` |
| Android receiver | `android-receiver-latest` | `SnapBridge-Receiver.apk` |
| Windows receiver | `win-latest` | `SnapBridge-Windows.zip` |

The two iOS apps do not update themselves. Install the new IPA with your sideload tool when a newer version is on the release page.

How it works:

1. The build workflows write the commit SHA of the build into each package: `SnapBridgeBuildId` in the Mac and iOS app's `Info.plist` and the `build_id` string resource in the Android apps. They also upload `version.txt` (same SHA) for older installs, and `release.json` with the version name, the build id, the package size, the package SHA-256, and the lines of `RELEASE_NOTES.txt` in that app's folder.
2. Each app fetches `release.json` at launch, when it comes to the foreground, and every 2 minutes. The request has a short timeout. If GitHub cannot be reached, the app keeps working.
3. When the version name in `release.json` is newer than the version inside the app, a full-screen update prompt covers the app. The prompt shows the version name and a "What is new" list from `RELEASE_NOTES.txt`, and has an `Update now` button that downloads the package and installs it. A rebuild with the same version name does not prompt, so not every commit forces an update.
   - **Mac:** the receiver stops and the menu items do nothing. The button downloads the zip, checks its size and SHA-256 against `release.json`, unzips it, checks its `SnapBridgeBuildId`, replaces `SnapBridge.app`, and opens the new app. If SnapBridge runs from a temporary location (App Translocation), the prompt asks you to move the app to Applications first.
   - **Android (sender and receiver):** the receiver or the camera stops and the main controls do nothing. The button downloads the APK with a progress bar, checks its size and SHA-256 against `release.json`, and opens the Android installer. If Android asks for permission to install unknown apps, the prompt shows an `Install update` button to open the permission screen first. The update restarts the app when it is installed.
   - **Windows:** the app keeps running. The window shows a button with the new version name; it opens the `win-latest` release page in your browser so you can download the new zip.
4. The app works again only after the new package is installed. Its version name then matches `release.json`.

To release a new version, raise `CFBundleShortVersionString` in `mac-receiver/Sources/Info.plist`, `ios-shutter/project.yml` / `ios-receiver/project.yml` (`CFBundleShortVersionString`), `snapbridgeVersionName` in `android-shutter/app/build.gradle.kts` / `android-receiver/app/build.gradle.kts`, or `Version` in `windows-receiver/SnapBridgeWindows.csproj`, and write the changes in that app's `RELEASE_NOTES.txt`.

Each app has its own release, so only the app that was rebuilt gets the prompt. A push that changes only `android-shutter/` prompts the Android sender and not the other apps.

The two Android release APKs are signed with a fixed key that is stored in the repo (`android-shutter/signing/` and `android-receiver/signing/`). The workflow builds a `snapbridge.p12` key store from the key and certificate before the build, and Gradle signs the release APK with it. All APKs of one app therefore have the same signature, so an update installs over the old app. Installations of Android Shutter 1.5 or older (and Receiver 1.2 or older) were signed with a different key: uninstall the app one time and install the new APK from the release page.

Local builds from source, and builds without the workflow properties, have the build id `dev`. They never show the update prompt. Installations of version 1.3 or older must be replaced by hand one time, because they compare commit SHAs and not version names.

## How it works

All receivers and senders use the same network protocol:

1. Every receiver listens on TCP port `8765` (HTTP) and advertises `_snapbridge._tcp` with Bonjour (Mac, iOS, Android NSD) or a small built-in Multicast DNS responder (Windows). The service name is the device name. A TXT record carries `app=snapbridge`, `id` (a stable 12-character id for this receiver) and `name` (the name shown in the sender).
2. The sender browses for `_snapbridge._tcp` on every resume. It resolves each receiver's current address and port, fills in the `IP:Port` field, and turns the status pill green (`Connected: <receiver name>`). If several receivers are on the network, the sender keeps its saved choice. You can also type `IP:Port` by hand in the sender.
3. Tapping the shutter takes a photo in memory. The app applies the camera rotation, scales the width down to 1600 px if needed, and compresses it to 85% JPEG.
4. The sender posts the JPEG to `http://<receiver-ip>:<port>/upload` with a 3-second (Android) or 8-second (iOS) timeout. Each request carries `X-SnapBridge-Device-Id`, `X-SnapBridge-Device-Name`, and `X-SnapBridge-Token` headers.
5. The receiver checks the token, saves the JPEG, copies it to the clipboard (Mac, Windows, iOS), and shows the new photo.

What each receiver does with a photo:

- **Mac:** writes `/tmp/snap_latest.jpg` and a file in `/tmp/snapbridge_recent/`, writes the image and file URL to the pasteboard, and shows a draggable floating thumbnail with a photo editor. See the Mac section below.
- **Windows:** writes `%LOCALAPPDATA%\SnapBridge\latest.jpg` and a file in `%LOCALAPPDATA%\SnapBridge\recent\`, puts the image and the file on the clipboard, shows the photo in the window, and shows a tray notification.
- **Android:** writes a file in the app's `recent` folder, adds the photo to `Pictures/SnapBridge` in the gallery (Android 10 and newer; on Android 8–9 it goes to the app's external Pictures folder), shows it in the app, and shows a silent notification with the picture when the app is not on screen.
- **iPhone / iPad:** writes a file in the app's Documents folder and shows the photo and the sender name. It copies the image to the clipboard and adds the photo to your photo library when Photos access is allowed. When the app is in the background, the photo pops up as a silent notification with the picture.

## Pairing (6-digit code)

Port 8765 is not open to every device on the network. A sender must pair with each receiver one time.

1. The receiver shows a 6-digit code: the Mac window and menu bar, the Windows window, the Android receiver screen, or the iOS receiver screen. The code is saved and survives restarts. `New code` makes a different code; senders that are already paired keep working.
2. The first time a sender finds a receiver (or when you press the shutter before pairing), SnapBridge Shutter asks for the code. Type the 6 digits. The sender sends `POST /pair` with `X-SnapBridge-Pair-Code`, `X-SnapBridge-Device-Id`, and `X-SnapBridge-Device-Name`.
3. When the code matches, the receiver returns a long random token. The sender saves it for that receiver and sends it as `X-SnapBridge-Token` with `/upload` and `/select`. Receivers keep up to 32 tokens.
4. A request without a valid token gets `401 Unauthorized`. If the receiver answers 401, the sender forgets its token and asks for the code again.
5. A wrong code gets `401` with the text `Wrong pairing code`. The sender shows `Wrong code. Check the code in the SnapBridge window on your receiver.`

## Device selection (several senders or receivers on one network)

When more than one SnapBridge device runs on the same network, each app remembers which device is yours.

- **On the sender:** the `Devices` button next to the status pill opens a list of the receivers it finds, for example `Zaid's MacBook Pro (192.168.1.5:8765)`. The first time several receivers are found, the list opens by itself. Your choice is saved and reused after the app restarts. With only one receiver on the network, the sender connects to it as before.
- **Shared choice:** when you choose a receiver on the sender, the sender sends `POST /select` with its own id and name to that receiver. The receiver saves your sender as its chosen one at once, so you do not need to choose it again in the receiver window.
- **On the receiver:** the `YOUR SENDERS` card shows `Chosen sender: <name>` and a list of senders that have sent a photo or selected this receiver. You can pick another sender there or click `Clear`. The choice is saved and survives restarts. Photos from any sender still arrive; the choice is only for convenience.

## 1. Mac receiver (`mac-receiver`)

Requirements: macOS 13 or newer and the Xcode Command Line Tools (`xcode-select --install`).

### Build and run

Option A: build a double-click app (recommended):

```bash
cd mac-receiver
./package-app.sh
open SnapBridge.app
```

The script builds the release binary and packs it as `mac-receiver/SnapBridge.app`. Run it again after changing the code; it replaces the app. If the script does not run, start it with `bash package-app.sh`.

Option B: build and run from Terminal:

```bash
cd mac-receiver
swift build -c release
swift run -c release
```

To start the already-built binary without rebuilding: `./.build/release/SnapBridgeMac`.

On the first run, allow Local Network access if macOS asks. Allow incoming connections in the firewall.

### Mac app window and menu bar

The app starts silently in the menu bar and does not open a window at launch. Choose `Open SnapBridge` in the menu bar icon (or click the app icon again) to show the main window. The window shows receiver status, your devices, the `PAIRING` card with the 6-digit code and a `New code` button, Local Network Access status, and an "Open SnapBridge at login" toggle.

The camera icon in the menu bar contains:

- `Open SnapBridge` (Cmd+O) — opens the main window.
- `Edit Last Photo` (Cmd+E) — opens the photo editor for `/tmp/snap_latest.jpg`.
- `Mac IP (en0): <ip>:8765` — the current IPv4 address, refreshed every 3 seconds and when the menu opens.
- `Pairing code: <code>` — the code to type in the sender app.
- `Test Thumbnail` — shows the floating thumbnail with a sample image.
- `Quit`.

### What a received photo does

- Saved to `/tmp/snap_latest.jpg` and to a separate file in `/tmp/snapbridge_recent/`.
- Copied to the clipboard as an image plus a file URL. Press Cmd+V in a browser or chat app to paste the image.
- Shown in a 220x160 floating panel in the bottom-right corner of the main screen, 20 px from the edges.
- When several photos arrive close together, they stack in a column: the newest photo stays at the bottom and older photos peek out above it, one step of 46 px each. Up to 5 photos stay in the column; a sixth photo removes the oldest one. The `Test Thumbnail` menu item replaces the column with one test card.
- Each card closes after 15 seconds on its own. Hovering over a card pauses its timer. The X in the top-left closes that card at once, and the cards below move down.
- Drag a thumbnail into Chrome, Safari, or Claude Desktop to attach the JPEG file. Older cards keep their own file, so their exposed top strip can still be dragged or clicked.
- Click a thumbnail to open the photo editor. `/tmp/snapbridge_recent/` is cleared at the next app start. In the editor:
  - **Brush** is the default tool. Drag on the photo to draw freehand strokes with the selected color (red, yellow, green, blue, white, black) and thickness (thin, medium, thick). Use Undo to remove the last stroke and Clear to remove all marks. The canvas redraws only the stroke in progress, and the small preview card in the footer uses a scaled-down copy of the photo, so drawing stays smooth on large photos.
  - **Cut** keeps only the rectangular part you drag over the photo. Use full picture removes the cut.
  - The pulsing orange **HOLD + DRAG** card at the bottom shows the new picture (cut and brush strokes applied). A large arrow points right with the text INTO YOUR CHAT. Hold and drag the card into your chat; the app also copies the new picture to the clipboard and closes the editor when the drag ends. A plain click on the card copies the picture without closing the editor.

## 2. Windows receiver (`windows-receiver`)

Requirements: Windows 10 or 11 (x64). The release zip contains one file, `SnapBridge.exe`, which includes the .NET runtime; nothing else needs to be installed.

1. Unzip `SnapBridge-Windows.zip` and open `SnapBridge.exe`.
2. If Windows Firewall asks, allow SnapBridge on private networks. Without this, senders cannot reach port 8765 or find the PC.
3. The app starts in the notification area (camera icon). Double-click the icon, or right-click it and choose `Open SnapBridge`, to show the window. Closing the window hides it; the receiver keeps running. Right-click the icon and choose `Quit` to stop it.
4. The window shows the receiver status (`Port 8765` and the PC's IPv4 addresses), the `PAIRING` card with the 6-digit code and `New code`, `YOUR SENDERS` with the chosen sender, `Choose` and `Clear`, and the last photo with `Copy again` and `Open folder`.
5. When a photo arrives, the app saves it, copies the image and the file to the clipboard, shows it in the window, and shows a notification in the notification area.
6. Photos are saved in `%LOCALAPPDATA%\SnapBridge\recent\`, and the newest one is also saved as `%LOCALAPPDATA%\SnapBridge\latest.jpg`. Old photos in the `recent` folder are removed at the next app start.
7. The discovery app name is the PC name (`Environment.MachineName`). The Windows app uses a small built-in Multicast DNS responder with the Bonjour host name `snapbridge-<id>.local`.

Build from source (needs the .NET 8 SDK on Windows):

```bash
dotnet build windows-receiver/SnapBridgeWindows.csproj -c Release
dotnet publish windows-receiver/SnapBridgeWindows.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -p:DebugType=none -o publish
```

## 3. Android receiver (`android-receiver`)

Requirements to build: JDK 17, Android SDK Platform 35, Android Build-Tools 35.0.0, and `ANDROID_HOME` (or `ANDROID_SDK_ROOT`) set. The Gradle wrapper downloads Gradle 8.9 and the build plugins. The wrapper jar is shared with `android-shutter`: `gradlew` and `gradlew.bat` use the copy in `../android-shutter/gradle/wrapper/` when `android-receiver/gradle/wrapper/gradle-wrapper.jar` is not present.

```bash
cd android-receiver
./gradlew assembleDebug
./gradlew testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows, use `gradlew.bat`.

Using the app (version 1.3):

1. Open SnapBridge Receiver. It starts a foreground service and shows a silent ongoing notice, `SnapBridge Receiver is listening`, with the pair code. The receiver stays on when you switch to other apps, including SnapBridge Shutter on the same phone. Tap `Stop` in the notice to stop the receiver; it starts again the next time you open the app.
2. Allow the notification permission when Android asks (Android 13 and newer). Without it, photos still arrive and are saved, but no notice is shown.
3. The top card shows `Receiver is on`, port `8765`, and the device's IPv4 addresses. The `PAIRING` card shows the 6-digit code; type it in the sender app.
4. Photos from paired senders appear in `LAST PHOTO`, with the sender name and time. When the app is not on screen, each new photo pops up as a silent notification with the picture; tap it to open the app. Each photo is saved to the app's `recent` folder and added to `Pictures/SnapBridge` in the gallery on Android 10 and newer (on Android 8–9 it goes to the app's external Pictures folder).
5. `YOUR SENDERS` lists the senders that paired or sent a photo. Tap a row to choose that sender, or tap `Clear`.
6. The app advertises `_snapbridge._tcp` with Android network discovery (NSD), retries automatically if registration fails, and advertises again when the phone joins another Wi-Fi network or turns on its Mobile Hotspot. Senders can always use the manual `IP:Port` fallback.
7. Phones with strong battery saving may stop background services. Allow SnapBridge Receiver to run in the background in the phone's battery settings if the receiver stops.

## 4. iPhone / iPad receiver (`ios-receiver`)

Requirements to build: macOS with Xcode 15 or newer and XcodeGen (`brew install xcodegen`).

```bash
cd ios-receiver
xcodegen generate
open SnapBridgeReceiver.xcodeproj
```

Select your team under Signing & Capabilities, pick a connected iPhone or iPad, and press Run. The GitHub release contains an unsigned IPA for sideload tools.

Using the app (version 1.1):

1. Open SnapBridge Receiver. `Keep listening in the background` is on by default. The receiver then stays on when you switch to other apps, including SnapBridge Shutter on the same phone. iOS shows a silent notice, `SnapBridge Receiver is listening`, while the app is in the background. Turn the switch off to stop the receiver when you leave the app.
2. Allow Local Network access, Notifications and Photos add access when iOS asks. Notifications let photos pop up while you use other apps; without them, photos still arrive and are saved.
3. The status card shows `Receiver is on`, port `8765`, and the Wi-Fi address. Type the 6-digit code from `PAIRING` in the sender app. `New code` makes a different code; paired senders keep working.
4. When a photo arrives, it appears in `LAST PHOTO` with the sender name and time. The app copies the image to the clipboard and adds the photo to your photo library when Photos add access is allowed. It also keeps a copy in the app's Documents folder.
5. `YOUR SENDERS` lists senders that paired or sent a photo. Tap a row to choose a sender, or tap `Clear`.
6. The receiver advertises `_snapbridge._tcp` with Bonjour, so senders on the same Wi-Fi find it without an IP address.
7. When the app is not on screen, each new photo pops up as a silent notification with the picture. Tap it to open the app.
8. Background listening uses silent audio playback, which keeps the app running in the background. Nothing is audible.

## 5. Android sender (`android-shutter`)

Requirements: JDK 17, Android SDK Platform 35, Android SDK Build-Tools 35.0.0, Android SDK Platform-Tools (`adb`), and `ANDROID_HOME` or `ANDROID_SDK_ROOT` set. The Gradle wrapper downloads Gradle 8.9.

```bash
cd android-shutter
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

On Windows, use `gradlew.bat assembleDebug`.

Using the phone app (version 1.6):

1. Connect the phone and the receiver to the same Wi-Fi network, **or** turn on the phone's Mobile Hotspot and join it from the receiver. You can switch between them while the app stays open: the sender finds the receiver again and fills in the new address by itself.
2. Open SnapBridge Shutter and allow camera access.
3. Wait for the top pill to turn green: `Connected: <receiver name>`. If several receivers are on the network, tap `Devices` (or the pill) and pick yours. The app remembers your choice. The app works with the Mac, Windows, Android and iOS receivers. When NSD finds nothing after about 2.5 seconds, the sender also tries port 8765 on the local subnet and on this phone, so a receiver is found on a hotspot or on the same phone even when the network blocks Bonjour.
4. Type the 6-digit code from the receiver screen when the `Pair with your Mac` dialog shows. The phone remembers the pairing, so this is needed one time per receiver. For a manual `IP:Port`, the code dialog shows when you press the shutter.
5. Tap the large shutter button. A white flash confirms the capture. The indicator above the shutter shows `✓ Sent to Mac clipboard` on success, or a red error message on failure.
6. Tap the preview to focus before taking a photo.

Camera switch and zoom: the `Flip` button moves to the next camera (Back, other back cameras, Front). The row above the shutter has a slider, `-` and `+` buttons, and a zoom label such as `1.5×`. The captured photo uses the selected camera and zoom.

Manual fallback: if discovery is blocked, type the receiver address and port (for example `192.168.1.5:8765`) into the field under the status pill, then tap `Use` or the keyboard's Done key. The value is saved. If discovery finds nothing, the saved manual value is used as a fallback. When the sender finds a receiver again, it goes back to the automatic address and replaces the old typed address. A pairing token saved for a typed address moves to the receiver when it is found, so you do not need to pair again.

## 6. iPhone / iPad sender (`ios-shutter`)

Requirements to build: macOS with Xcode 15 or newer and XcodeGen (`brew install xcodegen`).

```bash
cd ios-shutter
xcodegen generate
open SnapBridgeShutter.xcodeproj
```

Select your team under Signing & Capabilities, pick a connected iPhone or iPad, and press Run. The GitHub release contains an unsigned IPA for sideload tools.

Using the app (version 1.1):

1. Allow Camera access when iOS asks. Allow Local Network access too; it is needed to find receivers with Bonjour.
2. Wait for the top pill to turn green: `Connected: <receiver name>`. Tap `Devices` (or the pill) to pick another receiver when several are on the network. The choice is saved. When the network changes, for example to the phone's Mobile Hotspot, the app searches again and fills in the new receiver address by itself.
3. Type the 6-digit code from the receiver screen when `Pair with your receiver` shows. You need to do this one time per receiver. The app remembers the pairing.
4. Tap the round shutter button. The screen flashes, and the photo is sent. The message above the shutter shows `✓ Sent to receiver`, or an error.
5. `Flip` switches between the back and front camera.
6. If discovery is blocked, type the receiver address and port (`192.168.1.5:8765`) in the field under the status pill and tap `Use`. A valid address switches to manual mode at once. Clear the field to return to automatic discovery. When the app finds a receiver again, it goes back to the automatic address by itself.
7. The iOS sender does not zoom; use the receiver or the phone's camera app if you need a different view. The app does not save photos to your library; it only sends them.

## Local test without a phone

With any receiver running on port 8765, pair a test sender with the 6-digit code from the receiver screen:

```bash
TOKEN=$(curl -s -X POST \
  -H "X-SnapBridge-Device-Id: testphone" \
  -H "X-SnapBridge-Device-Name: Test%20Phone" \
  -H "X-SnapBridge-Pair-Code: 123456" \
  -H "Content-Length: 0" \
  http://127.0.0.1:8765/pair)
echo "$TOKEN"
```

Then send a JPEG with the returned token:

```bash
curl -v -X POST \
  -H "Content-Type: image/jpeg" \
  -H "X-SnapBridge-Device-Id: testphone" \
  -H "X-SnapBridge-Device-Name: Test%20Phone" \
  -H "X-SnapBridge-Token: $TOKEN" \
  --data-binary @/path/to/photo.jpg \
  http://127.0.0.1:8765/upload
```

To select this receiver from the test sender:

```bash
curl -v -X POST \
  -H "X-SnapBridge-Device-Id: testphone" \
  -H "X-SnapBridge-Device-Name: Test%20Phone" \
  -H "X-SnapBridge-Token: $TOKEN" \
  -H "Content-Length: 0" \
  http://127.0.0.1:8765/select
```

All receivers accept `Expect: 100-continue` and have a 25 MB body limit. `/upload` and `/select` without a paired token return `401`; `/pair` without a device id or with a wrong code returns `401`; `/upload` with a body that does not start with a JPEG marker returns `400`; a non-`image/jpeg` upload returns `415`; a missing `Content-Length` returns `411`; a wrong method returns `405`; an unknown path returns `404`. The device name in `X-SnapBridge-Device-Name` uses URL encoding; a `+` is read as a space.

## Network notes and troubleshooting

- Hotspot mode: start the phone hotspot first, then join it from the computer. Receivers listen on all interfaces, so the sender finds the receiver on the hotspot network. When the network changes, the sender searches again at once and fills in the new address automatically. The Android sender and receiver also listen for network changes and advertise again. If the hotspot blocks Bonjour, the Android sender tries port 8765 on the local subnet and on this phone when NSD finds nothing, so you do not need to type the address.
- Status stays on "Searching": make sure both devices are on the same network and that client isolation is off on the Wi-Fi router. Check that Local Network permission is allowed (Mac: System Settings > Privacy & Security > Local Network; iPhone/iPad: Settings > SnapBridge > Local Network), and allow incoming connections in the firewall. Then use the manual `IP:Port` fallback.
- Windows: if senders cannot connect, allow `SnapBridge.exe` on private networks in Windows Defender Firewall (Inbound rules for TCP 8765 and UDP 5353). If Bonjour discovery still does not work on your network, type the PC's `IP:Port` in the sender.
- Several receivers on one network: the sender lists all of them under `Devices` and marks the chosen one with a check mark. If your saved receiver is not on the network now, the sender asks you to choose again.
- Android receiver on a network with multicast blocked: the Android sender finds it with the port 8765 fallback search. The iOS sender may need the manual `IP:Port`.
- iPhone / iPad receiver: keep `Keep listening in the background` on and allow Notifications, or keep the app on screen. If photos do not arrive, check Local Network permission. If the phone was locked for a long time and the app was unloaded, open the app again. Android receiver: allow notifications and background running in the battery settings.
- Android says `App not installed as package conflicts with an existing package`: the installed app was signed with a different key. Uninstall the old SnapBridge app one time, then install the new APK from the release page. Newer updates install from the app.
- `POST /upload` returns 404 or 405: use `POST` and the exact path `/upload`.
- `POST /select` returns 400: send the `X-SnapBridge-Device-Id` header.
- Security: a sender must pair with the 6-digit code before it can upload or select. The code and the tokens travel as plain HTTP headers on the local network, so use SnapBridge only on trusted networks. `New code` does not remove paired senders. On the Mac, to remove all paired senders, delete the SnapBridge preferences (for example with `defaults delete com.snapbridge.mac`). On the other receivers, paired senders are kept until you clear the app's data or reinstall it.
