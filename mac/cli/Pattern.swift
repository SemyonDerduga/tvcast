import Foundation
import CoreVideo
import CoreMedia
import QuartzCore

/// Exercise the real encoder, transport and TV decoder without capturing the desktop or changing audio devices.
func runPattern(host: String, settings: StreamSettings) -> Int32 {
    let width = 1920, height = 1080, fps = settings.fps
    let attrs: [CFString: Any] = [
        kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
        kCVPixelBufferWidthKey: width, kCVPixelBufferHeightKey: height,
        kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary
    ]
    var pool: CVPixelBufferPool?
    CVPixelBufferPoolCreate(nil, nil, attrs as CFDictionary, &pool)
    guard let pool, let link = Link(host: host) else { print("Cannot connect to \(host)"); return 1 }
    defer { link.close() }
    guard let encoder = Encoder(link: link, width: width, height: height, settings: settings) else {
        print("Encoder unavailable")
        return 1
    }
    let reports = DispatchSemaphore(value: 0)
    let recent = DispatchSemaphore(value: 0)
    let start = CACurrentMediaTime()
    let keyRequest = DispatchSemaphore(value: 0)
    link.onKeyRequest = { keyRequest.signal() }
    link.onDecoded = { frames, ms, rtt in
        print(String(format: "%d frames decoded, %.1f ms decoder, %.1f ms RTT", frames, ms, rtt))
        if rtt >= 0 {
            reports.signal()
            if CACurrentMediaTime() - start > 8 { recent.signal() }
        }
    }
    link.startReading()
    link.send(12, Data("tvcast test".utf8))
    let silence = Data(count: 48000 / fps * 4)
    if settings.audio { link.send(3, Data([0, 0, 0xbb, 0x80, 2])) } // 48 kHz stereo
    let colors: [UInt32] = [0xffeaeaea, 0xffeacf45, 0xff20bdce, 0xff44bd70,
                            0xffb450ab, 0xffe04349, 0xff304ac4, 0xff121622]
    let activity = ProcessInfo.processInfo.beginActivity(options: [.userInitiated, .latencyCritical], reason: "tvcast frame timing")
    defer { ProcessInfo.processInfo.endActivity(activity) }
    for i in 0..<(fps * 10) {
        let delay = start + Double(i) / Double(fps) - CACurrentMediaTime()
        if delay > 0 { Thread.sleep(forTimeInterval: delay) }
        if i % fps == 0 { link.ping() }
        if settings.audio { link.sendAudio(silence) }
        var pixelBuffer: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pixelBuffer) == kCVReturnSuccess,
              let pb = pixelBuffer else { return 1 }
        CVPixelBufferLockBaseAddress(pb, [])
        let base = CVPixelBufferGetBaseAddress(pb)!
        let stride = CVPixelBufferGetBytesPerRow(pb)
        let bar = width / colors.count
        for (index, color) in colors.enumerated() {
            base.advanced(by: index * bar * 4).assumingMemoryBound(to: UInt32.self)
                .initialize(repeating: color, count: bar)
        }
        let x = i * (width - 32) / (2 * fps) % (width - 32)
        memset(base.advanced(by: x * 4), 255, 32 * 4)
        for y in 1..<height { memcpy(base.advanced(by: y * stride), base, width * 4) }
        CVPixelBufferUnlockBaseAddress(pb, [])
        if keyRequest.wait(timeout: .now()) == .success { encoder.forceKey = true }
        _ = encoder.encode(pb, pts: CMTime(seconds: CACurrentMediaTime(), preferredTimescale: 1_000_000))
    }
    // Require multiple reports. A single decoded key frame followed by a freeze is not a pass.
    let sustained = (0..<3).allSatisfy { _ in reports.wait(timeout: .now()) == .success }
    guard sustained, recent.wait(timeout: .now()) == .success else {
        print("Missing decoder reports. Open the receiver on the TV and try again.")
        return 1
    }
    return 0
}
