import AppKit
import Combine
import Foundation

/// Phase of the in-app update.
enum UpdatePhase: Equatable {
    case idle
    case downloading(Double)
    case preparing
    case failed(String)
}

/// Checks the mac-latest release on GitHub for a newer Mac package.
/// When GitHub has a new package, the app asks the user to update and
/// blocks normal use until the new app is running.
final class UpdateManager: NSObject, ObservableObject, URLSessionDownloadDelegate {
    static let versionURLBase = "https://github.com/zaidkhan005/snapbridge/releases/download/mac-latest/version.txt"
    static let packageURLBase = "https://github.com/zaidkhan005/snapbridge/releases/download/mac-latest/SnapBridge-macOS.zip"
    static let releasePageURL = URL(string: "https://github.com/zaidkhan005/snapbridge/releases/tag/mac-latest")!
    static let checkInterval: TimeInterval = 120

    /// Build id from Info.plist. The release workflow sets it to the commit SHA.
    static var localBuildId: String {
        let raw = Bundle.main.object(forInfoDictionaryKey: "SnapBridgeBuildId") as? String ?? ""
        return raw.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    @Published private(set) var updateRequired = false
    @Published private(set) var phase: UpdatePhase = .idle

    private var timer: Timer?
    private var observer: NSObjectProtocol?
    private var firstCheckDone = false
    private var firstCheckCallbacks: [(Bool) -> Void] = []
    private var checkTask: URLSessionDataTask?
    private var checking = false
    private var downloading = false
    private var latestBuildId = ""
    private var downloadSession: URLSession?
    private var downloadTask: URLSessionDownloadTask?
    private var workDirectory: URL?

    private lazy var checkSession: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 6
        config.timeoutIntervalForResource = 10
        config.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        config.urlCache = nil
        return URLSession(configuration: config)
    }()

    override init() {
        super.init()
    }

    deinit {
        timer?.invalidate()
        if let observer {
            NotificationCenter.default.removeObserver(observer)
        }
        downloadTask?.cancel()
    }

    /// Starts the update check. `onFirstCheck` gets true when the app may start
    /// its work now, or false when an update is required.
    func start(onFirstCheck: @escaping (Bool) -> Void) {
        firstCheckCallbacks.append(onFirstCheck)

        let observer = NotificationCenter.default.addObserver(
            forName: NSApplication.didBecomeActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            self?.checkNow()
        }
        self.observer = observer

        let timer = Timer(timeInterval: Self.checkInterval, repeats: true) { [weak self] _ in
            self?.checkNow()
        }
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer

        checkNow()
    }

    /// Fetches version.txt from the mac-latest release.
    func checkNow() {
        guard !checking, checkTask == nil, !downloading else { return }

        let local = Self.localBuildId
        // Source builds and local packages have no build id. Do not block them.
        guard !local.isEmpty, local != "dev" else {
            finishFirstCheck(allowed: true)
            return
        }
        // Once an update is required, the check only confirms the build id.
        if updateRequired {
            finishFirstCheck(allowed: false)
            return
        }

        let stamp = Int(Date().timeIntervalSince1970)
        guard let url = URL(string: "\(Self.versionURLBase)?ts=\(stamp)") else {
            finishFirstCheck(allowed: true)
            return
        }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalAndRemoteCacheData, timeoutInterval: 8)
        request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")

        checking = true
        let task = checkSession.dataTask(with: request) { [weak self] data, response, error in
            DispatchQueue.main.async {
                guard let self else { return }
                self.checking = false
                self.checkTask = nil

                var remote = ""
                if error == nil,
                   let http = response as? HTTPURLResponse,
                   http.statusCode == 200,
                   let data {
                    remote = String(data: data, encoding: .utf8)?
                        .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                }

                if !remote.isEmpty, remote != local {
                    self.latestBuildId = remote
                    self.updateRequired = true
                    self.timer?.invalidate()
                    self.timer = nil
                    self.finishFirstCheck(allowed: false)
                } else {
                    self.finishFirstCheck(allowed: true)
                }
            }
        }
        checkTask = task
        task.resume()
    }

    private func finishFirstCheck(allowed: Bool) {
        guard !firstCheckDone else { return }
        firstCheckDone = true
        let callbacks = firstCheckCallbacks
        firstCheckCallbacks.removeAll()
        for callback in callbacks {
            callback(allowed)
        }
    }

    // MARK: - Download and install

    /// Downloads the mac-latest package, replaces this app, and opens the new app.
    func startUpdate() {
        guard updateRequired, !downloading else { return }
        downloading = true
        phase = .downloading(0)

        let work = FileManager.default.temporaryDirectory
            .appendingPathComponent("SnapBridgeUpdate-\(UUID().uuidString)", isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: work, withIntermediateDirectories: true)
        } catch {
            downloading = false
            phase = .failed("Could not prepare the download. \(error.localizedDescription)")
            return
        }
        workDirectory = work

        let stamp = Int(Date().timeIntervalSince1970)
        guard let url = URL(string: "\(Self.packageURLBase)?ts=\(stamp)") else {
            downloading = false
            phase = .failed("Could not build the download address.")
            return
        }

        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 600
        config.requestCachePolicy = .reloadIgnoringLocalAndRemoteCacheData
        config.urlCache = nil
        let session = URLSession(configuration: config, delegate: self, delegateQueue: .main)
        downloadSession = session

        var request = URLRequest(url: url)
        request.setValue("no-cache", forHTTPHeaderField: "Cache-Control")
        let task = session.downloadTask(with: request)
        downloadTask = task
        task.resume()
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        guard session === downloadSession, totalBytesExpectedToWrite > 0 else { return }
        let fraction = min(1, Double(totalBytesWritten) / Double(totalBytesExpectedToWrite))
        phase = .downloading(fraction)
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        guard session === downloadSession, let work = workDirectory else { return }
        let status = (downloadTask.response as? HTTPURLResponse)?.statusCode ?? 0
        guard status == 200 else {
            downloading = false
            phase = .failed("GitHub did not send the update package (HTTP \(status)). Try again.")
            return
        }

        let zipURL = work.appendingPathComponent("SnapBridge-macOS.zip")
        do {
            try? FileManager.default.removeItem(at: zipURL)
            try FileManager.default.moveItem(at: location, to: zipURL)
        } catch {
            downloading = false
            phase = .failed("Could not save the update package. \(error.localizedDescription)")
            return
        }

        phase = .preparing
        let expected = latestBuildId
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let message = Self.install(zipURL: zipURL, work: work, expectedBuild: expected)
            DispatchQueue.main.async {
                guard let self else { return }
                self.downloading = false
                if let message {
                    try? FileManager.default.removeItem(at: work)
                    self.phase = .failed(message)
                }
            }
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard session === downloadSession else { return }
        if let error, (error as NSError).code != NSURLErrorCancelled {
            switch phase {
            case .downloading(_), .preparing:
                downloading = false
                phase = .failed("The download failed. Check your internet connection and try again.")
            case .idle, .failed(_):
                break
            }
        }
        downloadSession = nil
        downloadTask = nil
        session.finishTasksAndInvalidate()
    }

    /// Unzips the package, checks it, and starts a helper script that waits for
    /// this app to quit, then swaps the app bundle and opens the new app.
    /// Returns nil when the helper started. The app then quits.
    private static func install(zipURL: URL, work: URL, expectedBuild: String) -> String? {
        let extract = work.appendingPathComponent("extracted", isDirectory: true)
        let ditto = Process()
        ditto.executableURL = URL(fileURLWithPath: "/usr/bin/ditto")
        ditto.arguments = ["-x", "-k", zipURL.path, extract.path]
        do {
            try ditto.run()
            ditto.waitUntilExit()
        } catch {
            return "Could not unpack the update package. \(error.localizedDescription)"
        }
        guard ditto.terminationStatus == 0 else {
            return "Could not unpack the update package."
        }

        let newApp = extract.appendingPathComponent("SnapBridge.app", isDirectory: true)
        let newPlist = newApp.appendingPathComponent("Contents/Info.plist")
        guard let plist = NSDictionary(contentsOfFile: newPlist.path),
              let newBuild = (plist["SnapBridgeBuildId"] as? String)?
                .trimmingCharacters(in: .whitespacesAndNewlines),
              !newBuild.isEmpty, newBuild != "dev",
              expectedBuild.isEmpty || newBuild == expectedBuild else {
            return "The update package is not valid. Try again."
        }

        let appURL = Bundle.main.bundleURL
        guard appURL.pathExtension == "app" else {
            return "SnapBridge is not running from an app bundle. Download SnapBridge-macOS.zip from GitHub and replace the app by hand."
        }
        if appURL.path.contains("/AppTranslocation/") {
            return "SnapBridge is running from a temporary location. Move SnapBridge.app to Applications, open it from there, and update again."
        }
        let parent = appURL.deletingLastPathComponent()
        guard FileManager.default.isWritableFile(atPath: parent.path) else {
            return "SnapBridge cannot replace itself in \(parent.path). Move SnapBridge.app to Applications and update again."
        }

        let script = work.appendingPathComponent("install.sh")
        let scriptText = """
        #!/bin/sh
        APP="$SNAPBRIDGE_APP"
        NEW="$SNAPBRIDGE_NEW_APP"
        WORK="$SNAPBRIDGE_WORK_DIR"
        PID="$SNAPBRIDGE_PID"
        i=0
        while kill -0 "$PID" 2>/dev/null; do
          sleep 0.2
          i=$((i + 1))
          if [ "$i" -gt 150 ]; then
            exit 1
          fi
        done
        BACKUP="$APP.old"
        rm -rf "$BACKUP"
        if ! mv "$APP" "$BACKUP" 2>/dev/null; then
          exit 1
        fi
        if ! /usr/bin/ditto "$NEW" "$APP"; then
          rm -rf "$APP"
          mv "$BACKUP" "$APP"
          exit 1
        fi
        rm -rf "$BACKUP"
        /usr/bin/xattr -dr com.apple.quarantine "$APP" >/dev/null 2>&1
        /usr/bin/open "$APP"
        rm -rf "$WORK"
        exit 0
        """
        do {
            try scriptText.write(to: script, atomically: true, encoding: .utf8)
        } catch {
            return "Could not start the installer. \(error.localizedDescription)"
        }

        let helper = Process()
        helper.executableURL = URL(fileURLWithPath: "/bin/sh")
        helper.arguments = [script.path]
        var env = ProcessInfo.processInfo.environment
        env["SNAPBRIDGE_APP"] = appURL.path
        env["SNAPBRIDGE_NEW_APP"] = newApp.path
        env["SNAPBRIDGE_WORK_DIR"] = work.path
        env["SNAPBRIDGE_PID"] = String(ProcessInfo.processInfo.processIdentifier)
        helper.environment = env
        helper.standardInput = FileHandle.nullDevice
        helper.standardOutput = FileHandle.nullDevice
        helper.standardError = FileHandle.nullDevice
        do {
            try helper.run()
        } catch {
            return "Could not start the installer. \(error.localizedDescription)"
        }

        // The helper waits for this process to exit, then swaps the bundle.
        DispatchQueue.main.async {
            NSApp.terminate(nil)
        }
        return nil
    }
}
