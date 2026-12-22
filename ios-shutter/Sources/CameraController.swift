import AVFoundation
import Combine
import Foundation

/// Owns the camera session: preview, front/back switching and photo capture.
final class CameraController: NSObject, ObservableObject, AVCapturePhotoCaptureDelegate {
    let session = AVCaptureSession()

    @Published var authorized = false
    @Published var needsPermission = false
    @Published var canFlip = false
    @Published var position: AVCaptureDevice.Position = .back

    private let photoOutput = AVCapturePhotoOutput()
    private let sessionQueue = DispatchQueue(label: "com.snapbridge.shutter.camera")
    private var configured = false
    private var completion: ((Data?) -> Void)?
    private let lock = NSLock()

    override init() {
        super.init()
        refreshAuthorization()
    }

    func refreshAuthorization() {
        let status = AVCaptureDevice.authorizationStatus(for: .video)
        DispatchQueue.main.async {
            self.authorized = status == .authorized
            self.needsPermission = status != .authorized
        }
    }

    func requestPermission() {
        AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
            DispatchQueue.main.async {
                self?.authorized = granted
                self?.needsPermission = !granted
                if granted { self?.start() }
            }
        }
    }

    func start() {
        if Thread.isMainThread { refreshAuthorization() }
        let status = AVCaptureDevice.authorizationStatus(for: .video)
        if status == .notDetermined {
            requestPermission()
            return
        }
        guard status == .authorized else { return }
        sessionQueue.async { [weak self] in
            guard let self else { return }
            self.configureIfNeeded()
            if !self.session.isRunning {
                self.session.startRunning()
            }
        }
    }

    func stop() {
        sessionQueue.async { [weak self] in
            guard let self else { return }
            if self.session.isRunning {
                self.session.stopRunning()
            }
        }
    }

    private func configureIfNeeded() {
        if configured { return }
        session.beginConfiguration()
        session.sessionPreset = .photo
        if let device = cameraDevice(for: .back),
           let input = try? AVCaptureDeviceInput(device: device),
           session.canAddInput(input) {
            session.addInput(input)
        }
        if session.canAddOutput(photoOutput) {
            session.addOutput(photoOutput)
        }
        session.commitConfiguration()
        configured = true
        updateFlipAvailability()
    }

    private func cameraDevice(for position: AVCaptureDevice.Position) -> AVCaptureDevice? {
        if let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: position) {
            return device
        }
        let discovery = AVCaptureDevice.DiscoverySession(
            deviceTypes: [.builtInWideAngleCamera, .builtInDualCamera, .builtInDualWideCamera, .builtInTripleCamera],
            mediaType: .video,
            position: position
        )
        return discovery.devices.first
    }

    private func updateFlipAvailability() {
        let hasFront = cameraDevice(for: .front) != nil
        let hasBack = cameraDevice(for: .back) != nil
        DispatchQueue.main.async {
            self.canFlip = hasFront && hasBack
        }
    }

    /// Moves to the other camera. The session runs on its own queue.
    func flip() {
        guard canFlip else { return }
        let target: AVCaptureDevice.Position = position == .back ? .front : .back
        sessionQueue.async { [weak self] in
            guard let self,
                  let device = self.cameraDevice(for: target),
                  let input = try? AVCaptureDeviceInput(device: device) else { return }
            self.session.beginConfiguration()
            for existing in self.session.inputs {
                self.session.removeInput(existing)
            }
            if self.session.canAddInput(input) {
                self.session.addInput(input)
            }
            self.session.commitConfiguration()
            DispatchQueue.main.async {
                self.position = target
            }
        }
    }

    /// Takes one photo and returns the JPEG bytes on the main thread.
    func capture(completion: @escaping (Data?) -> Void) {
        sessionQueue.async { [weak self] in
            guard let self, self.session.isRunning else {
                DispatchQueue.main.async { completion(nil) }
                return
            }
            self.lock.lock()
            self.completion = completion
            self.lock.unlock()
            let settings = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.jpeg])
            self.photoOutput.capturePhoto(with: settings, delegate: self)
        }
    }

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        let data: Data? = error == nil ? photo.fileDataRepresentation() : nil
        lock.lock()
        let done = completion
        completion = nil
        lock.unlock()
        DispatchQueue.main.async {
            done?(data)
        }
    }
}
