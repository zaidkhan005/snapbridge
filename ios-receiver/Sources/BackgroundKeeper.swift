import AVFoundation
import Foundation

/// Keeps the app running while it is not on screen by playing silence.
/// The audio session uses the "playback" category with the audio background
/// mode, so iOS does not pause SnapBridge Receiver when another app is open.
/// Every sample is zero and the player volume is zero, so nothing is audible.
final class SilentAudioKeeper {
    private var engine: AVAudioEngine?
    private var player: AVAudioPlayerNode?
    private var interruptionObserver: NSObjectProtocol?
    private var running = false

    var isRunning: Bool { running }

    func start() {
        guard !running else { return }
        running = true

        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
            try session.setActive(true)
        } catch {
            NSLog("SnapBridge: could not set up the audio session: %@", String(describing: error))
        }

        guard let format = AVAudioFormat(standardFormatWithSampleRate: 44_100, channels: 2) else {
            running = false
            return
        }
        let frames = AVAudioFrameCount(44_100)
        guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames) else {
            running = false
            return
        }
        buffer.frameLength = frames
        if let channels = buffer.floatChannelData {
            for channel in 0..<Int(format.channelCount) {
                memset(channels[channel], 0, Int(frames) * MemoryLayout<Float>.size)
            }
        }

        let engine = AVAudioEngine()
        let player = AVAudioPlayerNode()
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
        player.volume = 0
        player.scheduleBuffer(buffer, at: nil, options: [.loops], completionHandler: nil)
        engine.prepare()
        do {
            try engine.start()
            player.play()
        } catch {
            NSLog("SnapBridge: could not start the silent audio: %@", String(describing: error))
            engine.stop()
            running = false
            try? session.setActive(false, options: [.notifyOthersOnDeactivation])
            return
        }

        self.engine = engine
        self.player = player

        // After a call or another interruption, start the engine again.
        interruptionObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: nil,
            queue: .main
        ) { [weak self] note in
            guard let self, self.running else { return }
            let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt
            guard raw == AVAudioSession.InterruptionType.ended.rawValue else { return }
            let optionsRaw = note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            let options = AVAudioSession.InterruptionOptions(rawValue: optionsRaw)
            guard options.contains(.shouldResume) else { return }
            try? AVAudioSession.sharedInstance().setActive(true)
            if let engine = self.engine, !engine.isRunning {
                try? engine.start()
            }
            self.player?.play()
        }
    }

    func stop() {
        guard running else { return }
        running = false
        if let observer = interruptionObserver {
            NotificationCenter.default.removeObserver(observer)
        }
        interruptionObserver = nil
        player?.stop()
        engine?.stop()
        player = nil
        engine = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
    }
}
