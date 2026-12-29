// TVCast core: the Mac half of a low-latency screen + sound link to the TV receiver app.
//
// Picture: ScreenCaptureKit -> VideoToolbox H.264 (real-time, no B-frames, frame-in/frame-out)
// -> TCP. Sound: ScreenCaptureKit system audio -> raw PCM -> TCP. While streaming, the Mac's sound
// output is switched to "BlackHole 2ch" (silent) and its volume/mute are forwarded to the TV.
//
// Wire format (big-endian): [type u8][length u32][payload]
//   1 / 11  VIDEO_CONFIG (H.264 / HEVC)  width u16, height u16, parameter sets as Annex-B
//   2       VIDEO_FRAME   flags u8 (1 = key, 2 = repeat of the previous picture), capture wall clock u64 (µs), Annex-B access unit
//   3       AUDIO_CONFIG  sample rate u32, channels u8
//   4       AUDIO_PCM     s16le interleaved
//   5       VOLUME        f32 amplitude 0..1, muted u8
//   6 / 7   PING / PONG   (pong carries the TV wall clock)
//   8       BYE
//   9       STATS (TV->Mac) frames u32, Σ capture→screen µs, Σ decode µs, max capture→screen µs
//   10      KEY_REQUEST (TV->Mac)
//   12      HELLO (Mac->TV) UTF-8 name of this Mac
//           a zero byte at its end marks an automatic reconnection, which may neither push another
//           sender aside nor wake the TV
//   13      TAKEN (TV->Mac) another device took over the screen: stop, do not reconnect
//           (with a byte 1: the TV has been turned off)
//   20      HIDDEN (TV->Mac) the picture is not on screen: send none until the next KEY_REQUEST
//   14      TV_VOLUME (TV->Mac) f32 0...1, muted u8: the TV's own volume, on connect and on change
//   15      SET_TV_VOLUME (Mac->TV) f32 0...1, muted u8: set the TV's own volume
//   16      TILES_CONFIG  w u16, h u16: size of the sharp layer (see Tiler)
//   17      TILES         capture wall clock u64 (µs), count u16, per rect x, y, w, h u16, length u32, zlib(BGRA)
//   18      CLEAR         wall clock u64 of the video frame that shows motion there, count u16, rects x, y, w, h u16
//   19      TILE_STATS (TV->Mac) count u32, Σ capture→drawn µs u64, max µs u64
import AppKit
import AudioToolbox
import CoreAudio
import CoreMedia
import Darwin
import Foundation
import Network
import QuartzCore
import ScreenCaptureKit
import VideoToolbox
import Metal
import IOKit.ps

let tvcastPort: UInt16 = 7878

/// Wall clock (µs since 1970) of a host-time instant, as both the video and the sharp layer stamp
/// it: one fixed offset, so a CLEAR names exactly the video frame it belongs to.
private var wallOffset = Date().timeIntervalSince1970 - CACurrentMediaTime()
/// Host time stands still while the Mac sleeps, so the offset is taken anew for every connection.
func resetWallClock() { wallOffset = Date().timeIntervalSince1970 - CACurrentMediaTime() }
func wallMicros(_ hostSeconds: Double) -> UInt64 { UInt64((hostSeconds + wallOffset) * 1e6) }

struct StreamSettings {
    var fps = 60
    /// Height of the picture as the TV shows it. With the sharp layer this is the resolution of
    /// everything that stands still; the video under it (motion) runs at `videoHeight`.
    var maxHeight = 1080
    var videoHeight = 720
    var tiles = false
    var mbps = 40.0
    var hevc = false
    var audio = true
}

// MARK: - Finding the TV

struct TVInfo: Equatable {
    var name: String
    var host: String
}

enum TVDiscovery {
    /// Collect all receivers in the discovery window. Never choose by response order.
    static func findAll(timeout: TimeInterval) -> [TVInfo] {
        let queue = DispatchQueue(label: "tvcast.discovery")
        var found: [String: TVInfo] = [:]
        var resolving: [NWEndpoint: NWConnection] = [:]
        var finished = false
        let browser = NWBrowser(for: .bonjour(type: "_tvcast._tcp", domain: nil), using: .tcp)
        browser.browseResultsChangedHandler = { results, _ in
            guard !finished else { return }
            for r in results {
                guard case let .service(name, _, _, _) = r.endpoint, resolving[r.endpoint] == nil else { continue }
                // UDP: resolves the address without sending anything. A TCP connection would count as a
                // new sender on the TV: it would wake up and drop whoever is casting right now.
                let params = NWParameters.udp
                (params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options)?.version = .v4
                let conn = NWConnection(to: r.endpoint, using: params)
                resolving[r.endpoint] = conn
                conn.stateUpdateHandler = { [weak conn] st in
                    if !finished, case .ready = st, let conn, case let .hostPort(host, _)? = conn.currentPath?.remoteEndpoint {
                        var h = "\(host)"
                        if let pct = h.firstIndex(of: "%") { h = String(h[..<pct]) }
                        if IPv4Address(h) != nil { found[h] = TVInfo(name: name, host: h) }
                    }
                }
                conn.start(queue: queue)
            }
        }
        browser.start(queue: queue)
        Thread.sleep(forTimeInterval: timeout)
        return queue.sync {
            finished = true
            browser.cancel()
            resolving.values.forEach { $0.cancel() }
            resolving.removeAll()
            return found.values.sorted { ($0.name, $0.host) < ($1.name, $1.host) }
        }
    }
}

// MARK: - Connection

final class Link {
    let fd: Int32
    private let q = DispatchQueue(label: "tvcast.send", qos: .userInteractive)
    private let lock = NSLock()
    private var pendingVideo = 0, pendingOther = 0
    private var closed = false
    private(set) var bytesSent = 0
    var onClosed: (() -> Void)?
    var onKeyRequest: (() -> Void)?
    /// The TV switched to another sender (a phone, another Mac).
    var onTaken: ((_ tvOff: Bool) -> Void)?
    var onHidden: (() -> Void)?
    var onDecoded: ((_ frames: Int, _ decodeMs: Double, _ rttMs: Double) -> Void)?
    /// The TV's own volume (0...1) and mute, sent on connect and whenever its remote changes them.
    var onTVVolume: ((Float, Bool) -> Void)?
    var lastRTTms: Double = -1
    /// TV wall clock minus Mac wall clock (µs), from the ping with the shortest round trip.
    var clockOffsetUs: Double = 0
    private var bestRTTms = Double.infinity
    var latencyMs: Double = -1, latencyMaxMs: Double = -1, decodeMs: Double = -1
    /// Sharp-layer updates: capture -> drawn on the TV (ms), and how many in the last second.
    var tileLatencyMs: Double = -1, tileCount = 0

    /// Connects with a timeout; nil if the TV does not answer.
    init?(host: String, port: UInt16 = tvcastPort, timeout: Double = 2) {
        var hints = addrinfo(ai_flags: 0, ai_family: AF_INET, ai_socktype: SOCK_STREAM,
                             ai_protocol: IPPROTO_TCP, ai_addrlen: 0, ai_canonname: nil, ai_addr: nil, ai_next: nil)
        var res: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, String(port), &hints, &res) == 0, let ai = res else { return nil }
        defer { freeaddrinfo(res) }
        let s = socket(ai.pointee.ai_family, ai.pointee.ai_socktype, ai.pointee.ai_protocol)
        guard s >= 0 else { return nil }
        var one: Int32 = 1
        setsockopt(s, IPPROTO_TCP, TCP_NODELAY, &one, 4)
        setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &one, 4)
        // A backlog must show up here (and pictures get skipped), not hide in the kernel. But not too
        // small: a Mac leaves the Wi-Fi channel for ~95 ms at a time (AWDL: AirDrop, AirPlay), and
        // 96 KB cut the measured throughput to that TV from ~90 to ~55 Mbit/s.
        var buf: Int32 = 256 << 10
        setsockopt(s, SOL_SOCKET, SO_SNDBUF, &buf, 4)
        var tos: Int32 = 0xB8 // DSCP EF: ask Wi-Fi to treat this as real-time traffic
        setsockopt(s, IPPROTO_IP, IP_TOS, &tos, 4)
        // A TV that lost power or Wi-Fi never says goodbye: give up after a few seconds, not minutes.
        // (Longer than the ~5 s the TV may take to bring its screen up.)
        var stall = timeval(tv_sec: 8, tv_usec: 0)
        setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &stall, socklen_t(MemoryLayout<timeval>.size))
        var dropAfter: Int32 = 8
        setsockopt(s, IPPROTO_TCP, TCP_RXT_CONNDROPTIME, &dropAfter, 4)
        let flags = fcntl(s, F_GETFL)
        _ = fcntl(s, F_SETFL, flags | O_NONBLOCK)
        var ok = connect(s, ai.pointee.ai_addr, ai.pointee.ai_addrlen) == 0
        if !ok && errno == EINPROGRESS {
            var p = pollfd(fd: s, events: Int16(POLLOUT), revents: 0)
            if poll(&p, 1, Int32(timeout * 1000)) == 1 {
                var err: Int32 = 0; var len = socklen_t(4)
                getsockopt(s, SOL_SOCKET, SO_ERROR, &err, &len)
                ok = err == 0
            }
        }
        guard ok else { Darwin.close(s); return nil }
        _ = fcntl(s, F_SETFL, flags)
        fd = s
    }

    // Only here: a queued block may still be writing after close(), and a closed number is reused
    // by the next connection, which would then receive this one's bytes.
    deinit { Darwin.close(fd) }

    /// Call once, after the callbacks are set.
    func startReading() {
        Thread { [weak self] in self?.readLoop() }.start()
    }

    private func writeAll(_ d: Data) -> Bool {
        d.withUnsafeBytes { raw -> Bool in
            var off = 0
            while off < raw.count {
                let n = Darwin.write(fd, raw.baseAddress! + off, raw.count - off)
                if n <= 0 { return false }
                off += n
            }
            return true
        }
    }

    static func frame(_ type: UInt8, _ payload: Data) -> Data {
        var d = Data(capacity: payload.count + 5)
        d.append(type)
        var len = UInt32(payload.count).bigEndian
        withUnsafeBytes(of: &len) { d.append(contentsOf: $0) }
        d.append(payload)
        return d
    }

    private func fail() {
        lock.lock()
        let first = !closed
        closed = true
        lock.unlock()
        if first { onClosed?() }
    }

    private func locked<T>(_ f: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return f() }

    func send(_ type: UInt8, _ payload: Data) {
        guard locked({ if closed { return false }; pendingOther += 1; return true }) else { return }
        enqueue(Link.frame(type, payload)) { $0.pendingOther -= 1 }
    }

    /// Sound that would arrive late is dropped, so it never falls behind the picture.
    func sendAudio(_ pcm: Data) {
        if locked({ pendingOther > 16 }) { return }
        send(4, pcm)
    }

    /// True while the network is behind. Asked BEFORE a frame is encoded: a picture that is never
    /// encoded costs a little smoothness, while one dropped after encoding breaks the chain of
    /// references and needs a key frame, which is ten times bigger and clogs the network further.
    var videoBacklogged: Bool { locked { pendingVideo >= 2 } }

    /// Sends an encoded video frame; it is never dropped (see videoBacklogged).
    func sendVideo(_ payload: Data) {
        guard locked({ if closed { return false }; pendingVideo += 1; return true }) else { return }
        enqueue(Link.frame(2, payload)) { $0.pendingVideo -= 1 }
    }

    private func enqueue(_ d: Data, done: @escaping (Link) -> Void) {
        q.async { [weak self] in
            guard let self, !self.locked({ self.closed }) else { return }
            self.bytesSent += d.count
            let ok = self.writeAll(d)
            self.locked { done(self) }
            if !ok { self.fail() }
        }
    }

    func ping() {
        var t = UInt64(DispatchTime.now().uptimeNanoseconds).bigEndian
        send(6, Data(bytes: &t, count: 8))
    }

    private func readLoop() {
        var hdr = [UInt8](repeating: 0, count: 5)
        while true {
            guard readFull(&hdr, 5) else { break }
            let len = Int(UInt32(hdr[1]) << 24 | UInt32(hdr[2]) << 16 | UInt32(hdr[3]) << 8 | UInt32(hdr[4]))
            guard len < 1 << 20 else { break }
            var body = [UInt8](repeating: 0, count: len)
            guard readFull(&body, len) else { break }
            func u64(_ at: Int) -> UInt64 { body[at..<at + 8].reduce(UInt64(0)) { $0 << 8 | UInt64($1) } }
            // Sums of TV-clock differences: negative when the TV's clock runs behind the Mac's.
            func i64(_ at: Int) -> Double { Double(Int64(bitPattern: u64(at))) }
            switch hdr[0] {
            case 7 where len == 16:
                let rtt = Double(DispatchTime.now().uptimeNanoseconds &- u64(0)) / 1e6
                lastRTTms = rtt
                if rtt <= bestRTTms * 1.5 {
                    bestRTTms = min(bestRTTms, rtt)
                    let macMidUs = Date().timeIntervalSince1970 * 1e6 - rtt * 500
                    clockOffsetUs = Double(u64(8)) - macMidUs
                }
            case 9 where len == 28:
                let n = Double(body[0..<4].reduce(UInt32(0)) { $0 << 8 | UInt32($1) })
                if n > 0 {
                    latencyMs = (i64(4) / n - clockOffsetUs) / 1000
                    decodeMs = Double(u64(12)) / n / 1000
                    latencyMaxMs = (i64(20) - clockOffsetUs) / 1000
                    onDecoded?(Int(n), decodeMs, lastRTTms)
                }
            case 19 where len == 20:
                let n = Double(body[0..<4].reduce(UInt32(0)) { $0 << 8 | UInt32($1) })
                tileCount = Int(n)
                if n > 0 { tileLatencyMs = (i64(4) / n - clockOffsetUs) / 1000 }
            case 10:
                onKeyRequest?()
            case 13:
                onTaken?(len == 1 && body[0] == 1)
            case 20:
                onHidden?()
            case 14 where len == 5:
                let bits = body[0..<4].reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
                onTVVolume?(Float(bitPattern: bits), body[4] != 0)
            default:
                break
            }
        }
        fail()
    }

    private func readFull(_ b: inout [UInt8], _ n: Int) -> Bool {
        var off = 0
        while off < n {
            let r = b.withUnsafeMutableBytes { Darwin.read(fd, $0.baseAddress! + off, n - off) }
            if r <= 0 { return false }
            off += r
        }
        return true
    }

    /// Says goodbye (so the TV returns to what it was showing) and closes. Never blocks for long,
    /// even if the TV has stopped reading. Queued frames are skipped once `closed` is set.
    func close() {
        let wasClosed = locked { () -> Bool in let was = closed; closed = true; return was }
        if !wasClosed {
            let sent = DispatchSemaphore(value: 0)
            q.async { [self] in
                let bye = Link.frame(8, Data())
                _ = bye.withUnsafeBytes { Darwin.send(fd, $0.baseAddress!, bye.count, MSG_DONTWAIT) }
                sent.signal()
            }
            _ = sent.wait(timeout: .now() + 0.15)
        }
        shutdown(fd, SHUT_RDWR)
    }
}

// MARK: - Mac sound output: BlackHole while streaming, volume forwarded to the TV

final class SoundRouting {
    private static let savedKey = "tvcast.originalOutputUID", savedAlertsKey = "tvcast.originalAlertsUID"
    private(set) var blackHole: AudioDeviceID = 0
    private var listeners: [(AudioObjectPropertyAddress, AudioObjectPropertyListenerBlock)] = []
    var onVolume: ((Float, Bool) -> Void)?

    private static func addr(_ sel: AudioObjectPropertySelector,
                             _ scope: AudioObjectPropertyScope = kAudioObjectPropertyScopeGlobal) -> AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(mSelector: sel, mScope: scope, mElement: kAudioObjectPropertyElementMain)
    }

    private static let mainOutput = kAudioHardwarePropertyDefaultOutputDevice
    private static let alertsOutput = kAudioHardwarePropertyDefaultSystemOutputDevice

    private static func output(_ sel: AudioObjectPropertySelector) -> AudioDeviceID {
        var a = addr(sel)
        var id = AudioDeviceID(0); var size = UInt32(4)
        AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &a, 0, nil, &size, &id)
        return id
    }

    private static func setOutput(_ sel: AudioObjectPropertySelector, _ id: AudioDeviceID) {
        var dev = id
        var a = addr(sel)
        AudioObjectSetPropertyData(AudioObjectID(kAudioObjectSystemObject), &a, 0, nil, 4, &dev)
    }

    private static func string(_ id: AudioObjectID, _ sel: AudioObjectPropertySelector) -> String? {
        var a = addr(sel)
        var v: Unmanaged<CFString>?
        var s = UInt32(MemoryLayout<Unmanaged<CFString>?>.size)
        guard AudioObjectGetPropertyData(id, &a, 0, nil, &s, &v) == noErr, let v else { return nil }
        return v.takeRetainedValue() as String
    }

    private static func devices() -> [AudioDeviceID] {
        var a = addr(kAudioHardwarePropertyDevices)
        var size = UInt32(0)
        AudioObjectGetPropertyDataSize(AudioObjectID(kAudioObjectSystemObject), &a, 0, nil, &size)
        var ids = [AudioDeviceID](repeating: 0, count: Int(size) / 4)
        AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &a, 0, nil, &size, &ids)
        return ids
    }

    private static func device(uid: String) -> AudioDeviceID? {
        devices().first { string($0, kAudioDevicePropertyDeviceUID) == uid }
    }

    private static func findDevice(namePrefix: String) -> AudioDeviceID? {
        devices().first { string($0, kAudioObjectPropertyName)?.hasPrefix(namePrefix) == true }
    }

    /// The Mac's own speakers: where sound goes if the earlier output has been unplugged meanwhile.
    private static func builtInOutput() -> AudioDeviceID? {
        devices().first { id in
            var a = addr(kAudioDevicePropertyTransportType)
            var t = UInt32(0), size = UInt32(4)
            guard AudioObjectGetPropertyData(id, &a, 0, nil, &size, &t) == noErr, t == kAudioDeviceTransportTypeBuiltIn else { return false }
            var sa = addr(kAudioDevicePropertyStreams, kAudioDevicePropertyScopeOutput)
            var n = UInt32(0)
            return AudioObjectGetPropertyDataSize(id, &sa, 0, nil, &n) == noErr && n > 0
        }
    }

    static var isAvailable: Bool { findDevice(namePrefix: "BlackHole") != nil }

    /// Puts the outputs saved by start() back: after a cast, or at launch if the app died during one.
    /// An output the person picked meanwhile is left alone.
    static func recoverIfNeeded() {
        let d = UserDefaults.standard
        for (sel, key) in [(mainOutput, savedKey), (alertsOutput, savedAlertsKey)] {
            guard let uid = d.string(forKey: key) else { continue }
            if let bh = findDevice(namePrefix: "BlackHole"), output(sel) == bh, let dev = device(uid: uid) ?? builtInOutput() {
                setOutput(sel, dev)
            }
            d.removeObject(forKey: key)
        }
    }

    func volume() -> (Float, Bool) {
        var v: Float32 = 1, m: UInt32 = 0
        var size = UInt32(4)
        var va = SoundRouting.addr(kAudioHardwareServiceDeviceProperty_VirtualMainVolume, kAudioDevicePropertyScopeOutput)
        AudioObjectGetPropertyData(blackHole, &va, 0, nil, &size, &v)
        size = 4
        var ma = SoundRouting.addr(kAudioDevicePropertyMute, kAudioDevicePropertyScopeOutput)
        AudioObjectGetPropertyData(blackHole, &ma, 0, nil, &size, &m)
        return (v, m != 0)
    }

    /// Sets the Mac's volume (as shown by its volume keys and menu) to what the TV reports.
    func setVolume(_ v: Float, muted: Bool) {
        var vol = Float32(max(0, min(1, v)))
        var va = SoundRouting.addr(kAudioHardwareServiceDeviceProperty_VirtualMainVolume, kAudioDevicePropertyScopeOutput)
        AudioObjectSetPropertyData(blackHole, &va, 0, nil, 4, &vol)
        var m: UInt32 = muted ? 1 : 0
        var ma = SoundRouting.addr(kAudioDevicePropertyMute, kAudioDevicePropertyScopeOutput)
        AudioObjectSetPropertyData(blackHole, &ma, 0, nil, 4, &m)
    }

    /// False when BlackHole is not installed (then the Mac keeps its own sound too).
    func start() -> Bool {
        guard let bh = SoundRouting.findDevice(namePrefix: "BlackHole") else { return false }
        blackHole = bh
        for (sel, key) in [(SoundRouting.mainOutput, SoundRouting.savedKey), (SoundRouting.alertsOutput, SoundRouting.savedAlertsKey)] {
            let was = SoundRouting.output(sel)
            guard was != bh else { continue }
            if let uid = SoundRouting.string(was, kAudioDevicePropertyDeviceUID) { UserDefaults.standard.set(uid, forKey: key) }
            SoundRouting.setOutput(sel, bh)
        }
        let notify: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            guard let self else { return }
            let (v, m) = self.volume()
            self.onVolume?(v, m)
        }
        for sel in [kAudioHardwareServiceDeviceProperty_VirtualMainVolume, kAudioDevicePropertyVolumeScalar, kAudioDevicePropertyMute] {
            var a = SoundRouting.addr(sel, kAudioDevicePropertyScopeOutput)
            if AudioObjectAddPropertyListenerBlock(bh, &a, DispatchQueue.main, notify) == noErr {
                listeners.append((a, notify))
            }
        }
        return true
    }

    func restore() {
        for (a, block) in listeners {
            var addr = a
            AudioObjectRemovePropertyListenerBlock(blackHole, &addr, DispatchQueue.main, block)
        }
        listeners.removeAll()
        SoundRouting.recoverIfNeeded()
    }
}

// MARK: - Virtual display ("use the TV as a separate display")

final class VirtualScreen {
    private let display: CGVirtualDisplay
    var displayID: CGDirectDisplayID { display.displayID }

    init?(name: String, serial: UInt32 = 1) {
        let d = CGVirtualDisplayDescriptor()
        d.queue = DispatchQueue.main
        d.name = name
        d.maxPixelsWide = 3840
        d.maxPixelsHigh = 2160
        d.sizeInMillimeters = CGSize(width: 1107, height: 623) // a 50" 16:9 panel
        d.productID = 0x7463
        d.vendorID = 0x7463
        d.serialNum = serial
        // Colour primaries and white point (sRGB-like), as Chromium sets them; newer macOS wants them.
        d.whitePoint = CGPoint(x: 0.3125, y: 0.3291)
        d.redPrimary = CGPoint(x: 0.6797, y: 0.3203)
        d.greenPrimary = CGPoint(x: 0.2559, y: 0.6983)
        d.bluePrimary = CGPoint(x: 0.1494, y: 0.0557)
        guard let vd = CGVirtualDisplay(descriptor: d) else { return nil }
        let s = CGVirtualDisplaySettings()
        s.hiDPI = 1
        // Points; with hiDPI each is rendered at 2x and scaled down, so text stays crisp on the TV.
        s.modes = [
            CGVirtualDisplayMode(width: 1920, height: 1080, refreshRate: 60),
            CGVirtualDisplayMode(width: 1600, height: 900, refreshRate: 60),
            CGVirtualDisplayMode(width: 1280, height: 720, refreshRate: 60),
        ]
        guard vd.apply(s) else { return nil }
        display = vd
    }

    var isOnline: Bool {
        var ids = [CGDirectDisplayID](repeating: 0, count: 16)
        var n: UInt32 = 0
        CGGetOnlineDisplayList(16, &ids, &n)
        return ids.prefix(Int(n)).contains(displayID)
    }

    /// Where the user last put the TV relative to the Mac's screen (points), and whether it was the
    /// main display. macOS forgets this for a virtual display that comes and goes, so we keep it.
    private static let layoutKey = "tvcast.extendLayout"
    private var watching = false
    private var arrangedAt = Date.distantPast

    /// The Mac's own screen: the one the TV is placed against.
    private func partner() -> CGDirectDisplayID? {
        var ids = [CGDirectDisplayID](repeating: 0, count: 16)
        var n: UInt32 = 0
        CGGetActiveDisplayList(16, &ids, &n)
        let others = ids.prefix(Int(n)).filter { $0 != displayID }
        return others.first(where: { CGDisplayIsBuiltin($0) != 0 }) ?? others.first
    }

    /// Puts the TV where it was last time (to the right of the Mac's screen the first time), then
    /// follows the user's changes in System Settings › Displays.
    func arrange() {
        guard let primary = partner() else { return }
        let saved = UserDefaults.standard.dictionary(forKey: Self.layoutKey)
        let dx = saved?["dx"] as? Int ?? Int(CGDisplayBounds(primary).width)
        let dy = saved?["dy"] as? Int ?? 0
        let tvMain = saved?["tvMain"] as? Bool ?? false
        var cfg: CGDisplayConfigRef?
        if CGBeginDisplayConfiguration(&cfg) == .success {
            // The main display is the one at (0, 0).
            if tvMain {
                CGConfigureDisplayOrigin(cfg, displayID, 0, 0)
                CGConfigureDisplayOrigin(cfg, primary, Int32(-dx), Int32(-dy))
            } else {
                CGConfigureDisplayOrigin(cfg, primary, 0, 0)
                CGConfigureDisplayOrigin(cfg, displayID, Int32(dx), Int32(dy))
            }
            CGCompleteDisplayConfiguration(cfg, .forSession)
        }
        arrangedAt = Date()
        if !watching {
            watching = true
            CGDisplayRegisterReconfigurationCallback(VirtualScreen.changed, Unmanaged.passUnretained(self).toOpaque())
        }
    }

    private static let changed: CGDisplayReconfigurationCallBack = { _, flags, info in
        guard let info, !flags.contains(.beginConfigurationFlag),
              !flags.isDisjoint(with: [.movedFlag, .setMainFlag, .desktopShapeChangedFlag]) else { return }
        let vs = Unmanaged<VirtualScreen>.fromOpaque(info).takeUnretainedValue()
        DispatchQueue.main.async { vs.remember() }
    }

    /// Saves the current placement, as long as both screens are on.
    func remember() {
        // Our own placement, and macOS settling right after the display appears, are not the user's.
        if ProcessInfo.processInfo.environment["TVCAST_DEBUG"] != nil {
            NSLog("remember: since %.1f online %d active %d mirror %d partner %d", Date().timeIntervalSince(arrangedAt),
                  isOnline ? 1 : 0, CGDisplayIsActive(displayID), CGDisplayIsInMirrorSet(displayID), Int(partner() ?? 0))
        }
        guard Date().timeIntervalSince(arrangedAt) > 2,
              isOnline, CGDisplayIsActive(displayID) != 0, CGDisplayIsInMirrorSet(displayID) == 0,
              let primary = partner() else { return }
        let tv = CGDisplayBounds(displayID), mac = CGDisplayBounds(primary)
        guard !tv.intersects(mac) else { return }
        let layout: [String: Any] = ["dx": Int(tv.minX - mac.minX), "dy": Int(tv.minY - mac.minY),
                                     "tvMain": CGDisplayIsMain(displayID) != 0]
        if NSDictionary(dictionary: layout) != UserDefaults.standard.dictionary(forKey: Self.layoutKey) as NSDictionary? {
            UserDefaults.standard.set(layout, forKey: Self.layoutKey)
            UserDefaults.standard.synchronize()   // the CLI exits right after stopping
        }
    }

    deinit {
        if watching { CGDisplayRemoveReconfigurationCallback(VirtualScreen.changed, Unmanaged.passUnretained(self).toOpaque()) }
    }
}

// MARK: - Keeping the media hardware awake

/// While casting, keeps one GPU core gently busy (32 threads, ~0% CPU). macOS otherwise runs the
/// SoC fabric, and with it the video encoder, in a low-power state between our short bursts of
/// work: measured on an M1 Max, a 1080p frame compressed in 7.8 ms idle vs 5.2 ms kept awake.
/// The picture is untouched; only the clocks change.
final class GPUWarm {
    private let queue: MTLCommandQueue
    private let pipeline: MTLComputePipelineState
    private let buffer: MTLBuffer
    private var running = false
    private var run = 0            // buffers still in flight from an earlier run must not go on
    private var iterations: Int32 = 100_000

    init?() {
        guard let d = MTLCreateSystemDefaultDevice(), let q = d.makeCommandQueue(),
              let lib = try? d.makeLibrary(source: """
                kernel void warm(device float* b [[buffer(0)]], constant int& n [[buffer(1)]],
                                 uint i [[thread_position_in_grid]]) {
                    float x = b[i];
                    for (int j = 0; j < n; j++) x = x * 1.0001f + 0.5f;
                    b[i] = x;
                }
                """, options: nil),
              let f = lib.makeFunction(name: "warm"),
              let p = try? d.makeComputePipelineState(function: f),
              let b = d.makeBuffer(length: 32 * 4, options: .storageModePrivate) else { return nil }
        queue = q; pipeline = p; buffer = b
    }

    /// Main thread; called again every second, so plugging or unplugging the charger takes effect.
    /// Only on mains power: it trades a little energy for ~2.5 ms, not worth it on battery.
    func update() {
        let onAC = (IOPSGetProvidingPowerSourceType(nil)?.takeUnretainedValue() as String?) == kIOPMACPowerKey
        guard onAC != running else { return }
        if !onAC { stop(); return }
        running = true
        run += 1
        submit(run); submit(run)    // two in flight: no gap between them
    }

    func stop() { running = false; run += 1 }

    private func submit(_ r: Int) {
        guard running, r == run, let cb = queue.makeCommandBuffer(), let e = cb.makeComputeCommandEncoder() else { return }
        e.setComputePipelineState(pipeline)
        e.setBuffer(buffer, offset: 0, index: 0)
        var n = iterations
        e.setBytes(&n, length: 4, index: 1)
        e.dispatchThreads(MTLSize(width: 32, height: 1, depth: 1), threadsPerThreadgroup: MTLSize(width: 32, height: 1, depth: 1))
        e.endEncoding()
        cb.addCompletedHandler { [weak self] cb in
            guard let self else { return }
            // Aim for ~20 ms per buffer: long enough to cost nothing on the CPU, short enough to
            // stop promptly and never trip the GPU watchdog.
            let ms = (cb.gpuEndTime - cb.gpuStartTime) * 1000
            guard cb.status == .completed, ms > 0 else { return }   // update() does not retry: optional
            do { self.iterations = Int32(max(1_000, min(5_000_000, Double(self.iterations) * 20 / ms))) }
            self.submit(r)
        }
        cb.commit()
    }
}

// MARK: - Video encoder

final class Encoder {
    private var session: VTCompressionSession?
    private let link: Link
    private let hevc: Bool
    private var lastCSD = Data()
    // The capture is full resolution (for the sharp layer); video is scaled down on the GPU.
    private var transfer: VTPixelTransferSession?
    private var pool: CVPixelBufferPool?
    /// Capture queue only.
    var forceKey = true
    /// The encoder itself threw a requested key frame away (called on its own thread).
    var onKeyLost: (() -> Void)?
    var paused = false      // capture queue: the TV is not showing the picture
    private var lastPts = CMTime.invalid
    private(set) var framesSent = 0
    private(set) var framesDropped = 0
    /// Per-stage timing (ms, summed; the stats timer reads and resets): screen change -> frame in
    /// our hands (ScreenCaptureKit), and frame in hands -> compressed (VideoToolbox).
    var captureMsSum = 0.0, encodeMsSum = 0.0, timedFrames = 0
    let width: Int, height: Int

    init?(link: Link, width: Int, height: Int, settings: StreamSettings) {
        self.link = link; self.width = width; self.height = height; self.hevc = settings.hevc
        let spec: [CFString: Any] = [kVTVideoEncoderSpecification_EnableLowLatencyRateControl: true]
        var s: VTCompressionSession?
        let st = VTCompressionSessionCreate(allocator: nil, width: Int32(width), height: Int32(height),
                                            codecType: hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264,
                                            encoderSpecification: spec as CFDictionary,
                                            imageBufferAttributes: nil, compressedDataAllocator: nil,
                                            outputCallback: nil, refcon: nil, compressionSessionOut: &s)
        guard st == noErr, let s else { return nil }
        session = s
        let props: [CFString: Any] = [
            kVTCompressionPropertyKey_RealTime: true,
            kVTCompressionPropertyKey_AllowFrameReordering: false,
            kVTCompressionPropertyKey_ProfileLevel: hevc ? kVTProfileLevel_HEVC_Main_AutoLevel : kVTProfileLevel_H264_ConstrainedHigh_AutoLevel,
            kVTCompressionPropertyKey_AverageBitRate: Int(settings.mbps * 1_000_000),
            kVTCompressionPropertyKey_ExpectedFrameRate: settings.fps,
            // No periodic key frames: TCP never loses data and the TV asks for one when it needs it
            // (start, resync). They are big (~0.5 MB) and make the TV decoder stall for a moment, and
            // the first change after a still minute would otherwise be sent as one.
            kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration: 3600,
            kVTCompressionPropertyKey_MaxFrameDelayCount: 0,
            kVTCompressionPropertyKey_PrioritizeEncodingSpeedOverQuality: true,
            // A quality floor: no block is ever coded coarsely, so a moving pointer or a dark scene
            // doesn't leave lighter and darker squares. Costs bits only where they are needed.
            kVTCompressionPropertyKey_MaxAllowedFrameQP: 25,
        ]
        for (k, v) in props { VTSessionSetProperty(s, key: k, value: v as CFTypeRef) }
        // CAVLC lets the TV slip a 12-byte "nothing changed" frame behind each real one (see the
        // receiver's Nudge), which gets every frame out of its decoder one frame sooner.
        if !hevc {
            VTSessionSetProperty(s, key: kVTCompressionPropertyKey_H264EntropyMode, value: kVTH264EntropyMode_CAVLC)
        }
        VTCompressionSessionPrepareToEncodeFrames(s)
        var t: VTPixelTransferSession?
        if VTPixelTransferSessionCreate(allocator: nil, pixelTransferSessionOut: &t) == noErr, let t {
            VTSessionSetProperty(t, key: kVTPixelTransferPropertyKey_ScalingMode, value: kVTScalingMode_Normal)
            VTSessionSetProperty(t, key: kVTPixelTransferPropertyKey_DestinationYCbCrMatrix, value: kCVImageBufferYCbCrMatrix_ITU_R_709_2)
            VTSessionSetProperty(t, key: kVTPixelTransferPropertyKey_DestinationColorPrimaries, value: kCVImageBufferColorPrimaries_ITU_R_709_2)
            VTSessionSetProperty(t, key: kVTPixelTransferPropertyKey_DestinationTransferFunction, value: kCVImageBufferTransferFunction_ITU_R_709_2)
            transfer = t
        }
        let attrs: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
            kCVPixelBufferWidthKey: width, kCVPixelBufferHeightKey: height,
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
        ]
        CVPixelBufferPoolCreate(nil, nil, attrs as CFDictionary, &pool)
    }

    /// The frame at the encoder's size and format (a GPU scale + colour conversion if needed).
    private func fit(_ pb: CVPixelBuffer) -> CVPixelBuffer {
        if CVPixelBufferGetWidth(pb) == width && CVPixelBufferGetHeight(pb) == height
            && CVPixelBufferGetPixelFormatType(pb) != kCVPixelFormatType_32BGRA { return pb }
        guard let transfer, let pool else { return pb }
        var out: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &out) == kCVReturnSuccess, let out,
              VTPixelTransferSessionTransferImage(transfer, from: pb, to: out) == noErr else { return pb }
        return out
    }

    deinit {
        if let session { VTCompressionSessionInvalidate(session) }
    }

    /// False if the network is behind and the picture was skipped (nothing was encoded).
    func encode(_ pb: CVPixelBuffer, pts: CMTime) -> Bool {
        encodeOne(pb, pts: pts, timed: true)
    }

    /// The same picture again, as an ordinary frame the TV shows: the encoder codes only what the
    /// last one got wrong, so a still screen gets sharper with each pass. Not counted in the stats.
    func refine(_ pb: CVPixelBuffer, pts: CMTime) -> Bool {
        encodeOne(pb, pts: pts, timed: false)
    }

    private func encodeOne(_ pb: CVPixelBuffer, pts captured: CMTime, timed: Bool) -> Bool {
        guard let session, !paused else { return false }
        if link.videoBacklogged {
            if timed { framesDropped += 1 }
            return false
        }
        // A refinement is stamped "now", which can be later than the next frame's capture time.
        var pts = captured
        if lastPts.isValid, pts <= lastPts { pts = lastPts + CMTime(value: 1000, timescale: 1_000_000) }
        lastPts = pts
        let forced = forceKey
        let frameProps = forced ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        forceKey = false
        let arrived = CACurrentMediaTime()
        let captureMs = (arrived - pts.seconds) * 1000
        let pb = fit(pb)
        let sent = VTCompressionSessionEncodeFrame(session, imageBuffer: pb, presentationTimeStamp: pts, duration: .invalid,
                                        frameProperties: frameProps, infoFlagsOut: nil) { [weak self] status, _, sb in
            guard let self else { return }
            guard status == noErr, let sb else {
                if status != noErr { self.failed(status) }
                if forced { self.onKeyLost?() }
                return
            }
            self.failures = 0
            if timed {
                self.captureMsSum += captureMs
                self.encodeMsSum += (CACurrentMediaTime() - arrived) * 1000
                self.timedFrames += 1
            }
            self.output(sb)
        }
        if sent != noErr {
            if forced { forceKey = true }
            failed(sent)
            return false
        }
        return true
    }

    /// The hardware encoder can go away (its service crashed, the Mac woke up). It never comes back
    /// by itself: after a few errors in a row have the whole stream rebuilt.
    private var failures = 0
    var onBroken: ((Error) -> Void)?

    private func failed(_ status: OSStatus) {
        failures += 1
        if failures == 3 { onBroken?(NSError(domain: NSOSStatusErrorDomain, code: Int(status))) }
    }

    private func output(_ sb: CMSampleBuffer) {
        var key = true
        if let atts = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: false) as? [[CFString: Any]],
           let a = atts.first, let notSync = a[kCMSampleAttachmentKey_NotSync] as? Bool {
            key = !notSync
        }
        let start: [UInt8] = [0, 0, 0, 1]
        if key, let fmt = CMSampleBufferGetFormatDescription(sb) {
            var csd = Data()
            var count = 0
            let getSet = hevc ? CMVideoFormatDescriptionGetHEVCParameterSetAtIndex : CMVideoFormatDescriptionGetH264ParameterSetAtIndex
            _ = getSet(fmt, 0, nil, nil, &count, nil)
            for i in 0..<count {
                var p: UnsafePointer<UInt8>?; var n = 0
                _ = getSet(fmt, i, &p, &n, nil, nil)
                if let p { csd.append(contentsOf: start); csd.append(p, count: n) }
            }
            if csd != lastCSD {
                lastCSD = csd
                var hdr = Data()
                var w = UInt16(width).bigEndian, h = UInt16(height).bigEndian
                withUnsafeBytes(of: &w) { hdr.append(contentsOf: $0) }
                withUnsafeBytes(of: &h) { hdr.append(contentsOf: $0) }
                link.send(hevc ? 11 : 1, hdr + csd)
            }
        }
        guard let bb = CMSampleBufferGetDataBuffer(sb) else { return }
        var total = 0
        var ptr: UnsafeMutablePointer<CChar>?
        guard CMBlockBufferGetDataPointer(bb, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &total,
                                          dataPointerOut: &ptr) == noErr, let ptr else { return }
        var payload = Data(capacity: total + 16)
        payload.append(key ? 1 : 0)
        // Wall-clock capture time, so the TV can tell how old the frame is when it is shown.
        var pts = wallMicros(CMSampleBufferGetPresentationTimeStamp(sb).seconds).bigEndian
        withUnsafeBytes(of: &pts) { payload.append(contentsOf: $0) }
        var off = 0 // AVCC (4-byte lengths) -> Annex-B (start codes)
        ptr.withMemoryRebound(to: UInt8.self, capacity: total) { p in
            while off + 4 <= total {
                let n = Int(UInt32(p[off]) << 24 | UInt32(p[off + 1]) << 16 | UInt32(p[off + 2]) << 8 | UInt32(p[off + 3]))
                off += 4
                if n <= 0 || off + n > total { break }
                payload.append(contentsOf: start)
                payload.append(p + off, count: n)
                off += n
            }
        }
        link.sendVideo(payload)
        framesSent += 1
    }
}

// MARK: - Capture

enum CaptureError: LocalizedError {
    case noDisplay, encoder
    var errorDescription: String? {
        switch self {
        case .noDisplay: return "Не найден экран для трансляции"
        case .encoder: return "Не удалось запустить видеокодер"
        }
    }
}

final class Capture: NSObject, SCStreamOutput, SCStreamDelegate {
    let link: Link
    let displayID: CGDirectDisplayID
    let settings: StreamSettings
    private(set) var encoder: Encoder?
    private(set) var tiler: Tiler?
    private var stream: SCStream?
    private var audioConfigured = false
    var onStopped: ((Error) -> Void)?

    init(link: Link, displayID: CGDirectDisplayID, settings: StreamSettings) {
        self.link = link; self.displayID = displayID; self.settings = settings
    }

    func start() async throws {
        var display: SCDisplay?
        for _ in 0..<20 { // a fresh virtual display takes a moment to show up
            let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
            display = content.displays.first { $0.displayID == displayID }
            if display != nil { break }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        guard let display else { throw CaptureError.noDisplay }
        let mode = CGDisplayCopyDisplayMode(displayID)
        let pw = mode?.pixelWidth ?? display.width, ph = mode?.pixelHeight ?? display.height
        // Video sizes are multiples of 16: TV decoders mishandle a cropped edge (1080 is coded as
        // 1088) and flicker. The sharp layer has no such limit, so it is exactly the TV's pixels.
        var h = min(settings.maxHeight, ph), w = Int((Double(pw) * Double(h) / Double(ph)).rounded())
        var vh = settings.tiles ? min(settings.videoHeight, h) : h
        vh -= vh % 16
        var vw = Int((Double(w) * Double(vh) / Double(h)).rounded())
        vw -= vw % 16
        if !settings.tiles { w = vw; h = vh }
        w -= w % 2
        guard let enc = Encoder(link: link, width: vw, height: vh, settings: settings) else { throw CaptureError.encoder }
        encoder = enc
        let needKey: () -> Void = { [weak self, weak enc] in self?.captureQueue.async { enc?.forceKey = true; enc?.paused = false } }
        enc.onKeyLost = { [weak self, weak enc] in self?.captureQueue.async { enc?.forceKey = true } }
        enc.onBroken = { [weak self] e in self?.onStopped?(e) }
        link.onKeyRequest = needKey
        link.onHidden = { [weak self, weak enc] in self?.captureQueue.async { enc?.paused = true } }
        if settings.tiles { tiler = Tiler(link: link, width: w, height: h, queue: captureQueue) }

        let cfg = SCStreamConfiguration()
        cfg.width = w
        cfg.height = h
        cfg.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(settings.fps))
        cfg.queueDepth = 4
        cfg.pixelFormat = settings.tiles ? kCVPixelFormatType_32BGRA : kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        cfg.colorSpaceName = CGColorSpace.sRGB
        cfg.showsCursor = true
        cfg.scalesToFit = true
        if settings.audio {
            cfg.capturesAudio = true
            cfg.sampleRate = 48000
            cfg.channelCount = 2
            cfg.excludesCurrentProcessAudio = true
        }
        let s = SCStream(filter: SCContentFilter(display: display, excludingWindows: []), configuration: cfg, delegate: self)
        try s.addStreamOutput(self, type: .screen, sampleHandlerQueue: captureQueue)
        if settings.audio {
            try s.addStreamOutput(self, type: .audio, sampleHandlerQueue: DispatchQueue(label: "tvcast.audio", qos: .userInteractive))
        }
        try await s.startCapture()
        let late = captureQueue.sync { () -> Bool in
            if !stopped { stream = s; startRefining() }
            return stopped
        }
        if late { try? await s.stopCapture(); throw CancellationError() } // stopped while starting
    }

    /// The last frame, when it came, and how many refinement passes it has had.
    private var still: (pb: CVPixelBuffer, at: Double, passes: Int, shown: Bool)?
    private var stopped = false
    private var refineTimer: DispatchSourceTimer?
    /// Seconds of stillness before each refinement pass.
    private let refineAfter = [0.12, 0.3, 0.7]

    /// When the screen stops changing, the capture stops delivering frames, and the last frame (often
    /// coded in a hurry, mid-motion) would stay on the TV as it is. Re-encode it a few times instead.
    private func startRefining() {
        let t = DispatchSource.makeTimerSource(queue: captureQueue)
        t.schedule(deadline: .now() + 0.04, repeating: 0.04, leeway: .milliseconds(5))
        t.setEventHandler { [weak self] in
            guard let self, let s = self.still, let enc = self.encoder else { return }
            let age = CACurrentMediaTime() - s.at
            // Also here: the TV asked for a key frame, or the last picture was skipped while the
            // network was behind, and nothing has moved since to carry it.
            let owed = age > 0.05 && (enc.forceKey || !s.shown)
            let pass = s.passes < self.refineAfter.count && age >= self.refineAfter[s.passes]
            guard owed || pass, enc.refine(s.pb, pts: CMTime(seconds: CACurrentMediaTime(), preferredTimescale: 1_000_000)) else { return }
            self.still?.shown = true
            if pass { self.still?.passes += 1 }
        }
        t.resume()
        refineTimer = t
    }

    private let warm = ProcessInfo.processInfo.environment["TVCAST_NOWARM"] == nil ? GPUWarm() : nil

    /// Main thread, once a second.
    func tick() { if captureQueue.sync(execute: { encoder?.paused ?? false }) { warm?.stop() } else { warm?.update() } }

    func stop() {
        tiler?.stop()
        warm?.stop()
        let s = captureQueue.sync { () -> SCStream? in
            stopped = true
            refineTimer?.cancel(); refineTimer = nil
            still = nil
            let s = stream
            stream = nil
            return s
        }
        s?.stopCapture { _ in }
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sb: CMSampleBuffer, of type: SCStreamOutputType) {
        switch type {
        case .screen:
            guard !stopped, let atts = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]],
                  let raw = atts.first?[.status] as? Int, SCFrameStatus(rawValue: raw) == .complete,
                  let pb = CMSampleBufferGetImageBuffer(sb) else { return }
            let pts = CMSampleBufferGetPresentationTimeStamp(sb)
            tiler?.frame(pb, hostSeconds: pts.seconds)   // exact pixels first: they are the fast path
            let shown = encoder?.encode(pb, pts: pts) ?? false
            still = (pb, CACurrentMediaTime(), 0, shown)
        case .audio:
            sendAudio(sb)
        default:
            break
        }
    }

    private let captureQueue = DispatchQueue(label: "tvcast.capture", qos: .userInteractive)

    func stream(_ stream: SCStream, didStopWithError error: Error) {
        onStopped?(error)
    }

    private var silent = 0      // frames in a row

    private func sendAudio(_ sb: CMSampleBuffer) {
        guard let fmt = CMSampleBufferGetFormatDescription(sb),
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(fmt)?.pointee,
              asbd.mFormatFlags & kAudioFormatFlagIsFloat != 0 else { return }
        let channels = Int(asbd.mChannelsPerFrame)
        let frames = CMSampleBufferGetNumSamples(sb)
        if !audioConfigured {
            var cfg = Data()
            var rate = UInt32(asbd.mSampleRate).bigEndian
            withUnsafeBytes(of: &rate) { cfg.append(contentsOf: $0) }
            cfg.append(UInt8(channels))
            link.send(3, cfg)
            audioConfigured = true
        }
        var blockOut: CMBlockBuffer?
        var sizeNeeded = 0
        CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(sb, bufferListSizeNeededOut: &sizeNeeded, bufferListOut: nil,
                                                                bufferListSize: 0, blockBufferAllocator: nil, blockBufferMemoryAllocator: nil,
                                                                flags: 0, blockBufferOut: nil)
        let ablPtr = UnsafeMutableRawPointer.allocate(byteCount: sizeNeeded, alignment: 16)
        defer { ablPtr.deallocate() }
        let abl = ablPtr.bindMemory(to: AudioBufferList.self, capacity: 1)
        guard CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(sb, bufferListSizeNeededOut: nil, bufferListOut: abl,
                                                                      bufferListSize: sizeNeeded, blockBufferAllocator: nil,
                                                                      blockBufferMemoryAllocator: nil, flags: 0,
                                                                      blockBufferOut: &blockOut) == noErr else { return }
        let buffers = UnsafeMutableAudioBufferListPointer(abl)
        let nonInterleaved = asbd.mFormatFlags & kAudioFormatFlagIsNonInterleaved != 0
        var out = Data(count: frames * channels * 2)
        out.withUnsafeMutableBytes { raw in
            let o = raw.bindMemory(to: Int16.self)
            for f in 0..<frames {
                for c in 0..<channels {
                    let sample = nonInterleaved
                        ? buffers[min(c, buffers.count - 1)].mData!.assumingMemoryBound(to: Float.self)[f]
                        : buffers[0].mData!.assumingMemoryBound(to: Float.self)[f * channels + c]
                    o[f * channels + c] = Int16(max(-1, min(1, sample)) * 32767).littleEndian
                }
            }
        }
        // Nothing is playing: after a second of pure silence let the radio and the TV rest.
        silent = out.contains { $0 != 0 } ? 0 : silent + frames
        if silent <= Int(asbd.mSampleRate) { link.sendAudio(out) }
    }
}

// MARK: - Session: everything the UI needs, with automatic reconnection

final class Session {
    enum Mode: Equatable { case mirror, extend }

    enum State: Equatable {
        case idle
        case connecting
        case streaming
        case reconnecting
        /// macOS created the TV display but keeps it off until the user picks «Расширить» once.
        case waitingForDisplay
        case failed(String)
    }

    struct Stats {
        var fps: Double
        var mbps: Double
        var latencyMs: Double
        var decodeMs: Double
        var rttMs: Double
        var dropped: Int
        var captureMs: Double = -1
        var encodeMs: Double = -1
        var tileMs: Double = -1
        var tiles = 0
    }

    var settings = StreamSettings()
    var onState: ((State) -> Void)?
    var onStats: ((Stats) -> Void)?
    var onTV: ((TVInfo) -> Void)?
    private(set) var state: State = .idle {
        didSet {
            guard state != oldValue else { return }
            if state == .reconnecting { lostAt = Date() }
            onState?(state)
        }
    }
    private var lostAt = Date()
    private var resuming = false        // the next connection is our own doing, not the person's
    private(set) var mode: Mode?
    private(set) var tv: TVInfo?

    private var link: Link?
    private var capture: Capture?
    private var sound: SoundRouting?
    private var screen: VirtualScreen?
    private var running = false
    private var generation = 0
    private var statsTimer: DispatchSourceTimer?
    private var lastFrames = 0, lastBytes = 0

    private static let lastHostKey = "tvcast.lastHost", lastNameKey = "tvcast.lastName"

    private let explicitHost: String?

    init(host: String? = nil) {
        explicitHost = host
        // As with AirPlay, sleep ends the cast. Otherwise a Mac waking for a moment at night would
        // connect again.
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.willSleepNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self, self.running else { return }
            self.stop()
        }
        if let host {
            tv = TVInfo(name: host, host: host)
        } else if let h = UserDefaults.standard.string(forKey: Session.lastHostKey) {
            tv = TVInfo(name: UserDefaults.standard.string(forKey: Session.lastNameKey) ?? "Телевизор", host: h)
        }
    }

    /// Looks for the TV in the background (for the UI); does not connect.
    func refreshTV(completion: @escaping ([TVInfo]) -> Void) {
        DispatchQueue.global().async {
            let found = TVDiscovery.findAll(timeout: 2)
            DispatchQueue.main.async {
                if self.tv == nil, found.count == 1 { self.selectTV(found[0]) }
                completion(found)
            }
        }
    }

    func selectTV(_ target: TVInfo) {
        guard !running, explicitHost == nil else { return }
        remember(target)
    }

    private func remember(_ t: TVInfo) {
        tv = t
        guard explicitHost == nil else { return }
        UserDefaults.standard.set(t.host, forKey: Session.lastHostKey)
        UserDefaults.standard.set(t.name, forKey: Session.lastNameKey)
        onTV?(t)
    }

    /// Main thread.
    func start(_ m: Mode) {
        if running { stop() }
        running = true
        mode = m
        generation += 1
        resuming = false
        state = .connecting
        if m == .extend {
            guard let vs = VirtualScreen(name: tv?.name ?? "Телевизор") else {
                fail("Не удалось создать дисплей")
                return
            }
            screen = vs
            waitForDisplay(vs, generation, started: Date())
        } else {
            connect(generation)
        }
    }

    /// Main thread. Applies changed settings to a running cast. The TV display stays, so windows on
    /// it do not move. Without a link yet there is nothing to redo: begin() reads the settings.
    func restart() {
        guard running else { return }
        if !settings.audio { sound?.restore(); sound = nil }
        guard link != nil else { return }
        generation += 1
        teardownStream()
        resuming = false
        state = .connecting
        connect(generation)
    }

    private func waitForDisplay(_ vs: VirtualScreen, _ gen: Int, started: Date) {
        guard running, gen == generation else { return }
        if vs.isOnline {
            vs.arrange()
            if state == .waitingForDisplay { state = .connecting }
            connect(gen)
            return
        }
        let waited = Date().timeIntervalSince(started)
        if waited > 1.5 { state = .waitingForDisplay }
        if waited > 180 { fail("Дисплей не включён"); return }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { [weak self, weak vs] in
            guard let self, let vs else { return }
            self.waitForDisplay(vs, gen, started: started)
        }
    }

    private func connect(_ gen: Int) {
        // Not for ever: the TV was unplugged, say. Coming back hours later would surprise everyone.
        if state == .reconnecting, Date().timeIntervalSince(lostAt) > 180 { fail("Телевизор не отвечает"); return }
        // Do not call the TV before there is something to show it: it would open its screen for nothing.
        if state == .reconnecting, let vs = screen, !vs.isOnline {
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                if self.running && gen == self.generation { self.connect(gen) }
            }
            return
        }
        let cached = tv
        DispatchQueue.global(qos: .userInitiated).async {
            // A failed connection must never send a desktop to a different TV.
            let found = cached == nil ? TVDiscovery.findAll(timeout: 3) : []
            let info = cached ?? (found.count == 1 ? found.first : nil)
            let l = info.flatMap { Link(host: $0.host, timeout: 2) }
            DispatchQueue.main.async {
                guard self.running, gen == self.generation else { l?.close(); return }
                if found.count > 1 {
                    self.fail("Выберите телевизор или укажите --host")
                    return
                }
                guard let l, let info else {
                    if self.state == .connecting {
                        self.fail(info == nil ? "Телевизор не найден" : "Нет связи с выбранным ТВ")
                        return
                    }
                    self.state = .reconnecting
                    DispatchQueue.main.asyncAfter(deadline: .now() + 2) {
                        if self.running && gen == self.generation { self.connect(gen) }
                    }
                    return
                }
                self.remember(info)
                self.begin(l, gen)
            }
        }
    }

    private func begin(_ l: Link, _ gen: Int) {
        link = l
        resetWallClock()
        // Only now that the TV has answered: while it does not, the Mac keeps its own sound.
        if settings.audio && sound == nil {
            let s = SoundRouting()
            if s.start() { sound = s }
        }
        l.onClosed = { [weak self, weak l] in
            DispatchQueue.main.async {
                guard let self, let l, self.running, gen == self.generation, self.link === l else { return }
                self.lost(gen)
            }
        }
        l.onTaken = { [weak self] tvOff in
            DispatchQueue.main.async {
                guard let self, self.running, gen == self.generation else { return }
                self.fail(tvOff ? "Телевизор выключен" : "Телевизор показывает другое устройство")
            }
        }
        l.send(12, Data(Host.current().localizedName?.utf8 ?? "Mac".utf8) + (resuming ? Data([0]) : Data()))
        l.ping()
        if let s = sound {
            // The Mac's volume keys drive the TV's real volume (with its own on-screen bar), and
            // the TV's remote moves the Mac's volume: one volume, as with AirPlay. On connect the
            // Mac adopts the TV's level, so nothing jumps.
            // The TV's steps are linear in loudness units while the Mac's slider is perceptual,
            // so the Mac's value is squared on the way out (fine steps at the low end, where a
            // TV usually sits) and square-rooted on the way back.
            var echo: (v: Float, m: Bool, at: Date)?
            s.onVolume = { [weak l] v, m in
                // One change is reported several times over (main volume, each channel, mute).
                if let e = echo, abs(e.v - v) < 0.006, e.m == m, Date().timeIntervalSince(e.at) < 0.5 { return }
                var d = Data()
                var bits = (v * v).bitPattern.bigEndian
                withUnsafeBytes(of: &bits) { d.append(contentsOf: $0) }
                d.append(m ? 1 : 0)
                l?.send(15, d)
            }
            l.onTVVolume = { [weak s] v, m in
                DispatchQueue.main.async {
                    let mv = v.squareRoot()
                    echo = (mv, m, Date())
                    s?.setVolume(mv, muted: m)
                }
            }
        }
        let displayID = mode == .extend ? (screen?.displayID ?? CGMainDisplayID()) : CGMainDisplayID()
        let c = Capture(link: l, displayID: displayID, settings: settings)
        c.onStopped = { [weak self, weak c] err in
            DispatchQueue.main.async {
                guard let self, let c, self.capture === c, self.running else { return }
                // Stopped by the person or by a withdrawn permission: final. Anything else (a display
                // went away, the Mac slept) is worth another try.
                if (err as? SCStreamError)?.code == .userStopped || !CGPreflightScreenCaptureAccess() {
                    self.fail(err.localizedDescription)
                } else {
                    self.lost(gen)
                }
            }
        }
        capture = c
        l.startReading()
        startStats()
        Task {
            do {
                try await c.start()
                DispatchQueue.main.async {
                    guard self.capture === c, self.running else { c.stop(); return }
                    self.state = .streaming
                }
            } catch {
                DispatchQueue.main.async {
                    guard self.capture === c, self.running else { return }
                    let denied = !CGPreflightScreenCaptureAccess()
                    // While reconnecting the display may still be waking up: keep trying.
                    if self.state == .reconnecting, !denied { self.lost(gen); return }
                    self.fail(denied ? "Нет доступа к записи экрана" : error.localizedDescription)
                }
            }
        }
    }

    private func lost(_ gen: Int) {
        teardownStream()
        resuming = true
        state = .reconnecting
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
            if self.running && gen == self.generation { self.connect(gen) }
        }
        // A blip is not worth switching the sound back and forth; a TV that stays away is.
        DispatchQueue.main.asyncAfter(deadline: .now() + 6) {
            if self.running && self.link == nil { self.sound?.restore(); self.sound = nil }
        }
    }

    private func teardownStream() {
        statsTimer?.cancel(); statsTimer = nil
        capture?.stop(); capture = nil
        link?.close(); link = nil
        lastFrames = 0; lastBytes = 0
    }

    private func fail(_ message: String) {
        stop()
        state = .failed(message)
    }

    /// Main thread. Restores the Mac's sound and removes the TV display.
    func stop() {
        running = false
        generation += 1
        sound?.restore(); sound = nil
        teardownStream()
        screen?.remember()
        screen = nil
        mode = nil
        state = .idle
    }

    private var statTick = 0

    private func startStats() {
        let t = DispatchSource.makeTimerSource(queue: .main)
        t.schedule(deadline: .now() + 1, repeating: 1)
        t.setEventHandler { [weak self] in
            guard let self, let l = self.link else { return }
            l.ping()        // from the start: the TV gives up on a silent sender
            guard self.state == .streaming, let enc = self.capture?.encoder else { return }
            self.capture?.tick()
            var st = Stats(fps: Double(enc.framesSent - self.lastFrames), mbps: Double(l.bytesSent - self.lastBytes) * 8 / 1e6,
                           latencyMs: l.latencyMs, decodeMs: l.decodeMs, rttMs: l.lastRTTms, dropped: enc.framesDropped)
            st.tileMs = l.tileLatencyMs; st.tiles = l.tileCount
            l.tileCount = 0
            if enc.timedFrames > 0 {
                st.captureMs = enc.captureMsSum / Double(enc.timedFrames)
                st.encodeMs = enc.encodeMsSum / Double(enc.timedFrames)
                enc.captureMsSum = 0; enc.encodeMsSum = 0; enc.timedFrames = 0
            }
            self.lastFrames = enc.framesSent; self.lastBytes = l.bytesSent
            self.statTick += 1
            if self.statTick % 5 == 0 { self.screen?.remember() }  // also catches moves the callback missed
            if self.statTick % 5 == 0, st.fps > 0 {   // for diagnosis: log stream --predicate 'process == "TVCast"'
                NSLog("tvcast stats: %.0f fps %.1f Mbit/s, capture %.1f encode %.1f decode %.1f total %.1f ms (%dx%d)",
                      st.fps, st.mbps, st.captureMs, st.encodeMs, st.decodeMs, st.latencyMs, enc.width, enc.height)
            }
            self.onStats?(st)
        }
        t.resume()
        statsTimer = t
    }
}

// MARK: - Sharp layer

/// Splits the screen into 32-pixel cells and decides, frame by frame, how each change travels:
///
/// - Small, occasional changes (typing, the pointer, a menu, a button) go as exact pixels right away,
///   compressed losslessly. They skip the video encoder and the TV's video decoder, so they reach
///   the screen sooner than video can, and text is pixel-perfect.
/// - Cells that keep changing (a video, a game, scrolling) are left to the video stream, which may
///   run at a lower resolution: CLEAR uncovers them on the TV together with the video frame that
///   shows the motion.
/// - As soon as a cell has been still for a moment, its exact pixels are sent ("refined"), so the
///   picture sharpens to perfect within a fraction of a second after motion stops.
final class Tiler {
    static let cell = 32
    private let link: Link
    let width: Int, height: Int
    private let cw: Int, ch: Int
    private let prev: UnsafeMutableRawPointer      // the last frame, BGRA, stride width * 4
    private var hasPrev = false
    private var heat: [Float], heatAt: [Double], lastChange: [Double], covered: [Bool]

    private var timer: DispatchSourceTimer?
    private let queue: DispatchQueue
    private var zbuf: [UInt8] = []
    private var raw: [UInt8] = []
    private var rowChanged: [Bool] = []
    private var warned = false

    /// A cell this busy (changes per ~150 ms) is "moving" and left to video.
    private let hotHeat: Float = 2.5
    /// More changed cells than this in one frame (~6% of the screen) is motion as a whole.
    private let maxFastCells = 110
    /// A patch of busy cells up to this size is still sent exact (a moving pointer touches ~4–8).
    private let smallMotion = 12
    /// Exact updates of changes as they happen, bytes per second, before small motion goes to video.
    private let maxExactRate = 1_500_000.0
    private var exactRate = 0.0, exactRateAt = 0.0
    /// Still for this long before the exact pixels are sent.
    private let settle = 0.09
    /// Compressed bytes of refinement per 16 ms tick (~25 Mbit/s at most, only right after motion).
    private let refineBudget = 52_000

    init(link: Link, width: Int, height: Int, queue: DispatchQueue) {
        self.link = link; self.width = width; self.height = height; self.queue = queue
        cw = (width + Tiler.cell - 1) / Tiler.cell
        ch = (height + Tiler.cell - 1) / Tiler.cell
        prev = .allocate(byteCount: width * height * 4, alignment: 64)
        let n = cw * ch
        heat = .init(repeating: 0, count: n); heatAt = .init(repeating: 0, count: n)
        lastChange = .init(repeating: 0, count: n); covered = .init(repeating: false, count: n)
        var cfg = Data()
        var w = UInt16(width).bigEndian, h = UInt16(height).bigEndian
        withUnsafeBytes(of: &w) { cfg.append(contentsOf: $0) }
        withUnsafeBytes(of: &h) { cfg.append(contentsOf: $0) }
        link.send(16, cfg)
        // Refinement continues while the screen is still (the capture then delivers no frames).
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 0.016, repeating: 0.016, leeway: .milliseconds(2))
        t.setEventHandler { [weak self] in self?.refine(now: CACurrentMediaTime()) }
        t.resume()
        timer = t
    }

    deinit { prev.deallocate() }

    func stop() { timer?.cancel(); timer = nil }

    /// Capture queue. Compares the frame with the previous one, sends what is due, keeps a copy.
    func frame(_ pb: CVPixelBuffer, hostSeconds: Double) {
        guard CVPixelBufferGetPixelFormatType(pb) == kCVPixelFormatType_32BGRA,
              CVPixelBufferGetWidth(pb) == width, CVPixelBufferGetHeight(pb) == height else {
            if !warned {
                warned = true
                NSLog("tvcast: sharp layer skips frames: %dx%d format %u, expected %dx%d BGRA",
                      CVPixelBufferGetWidth(pb), CVPixelBufferGetHeight(pb), CVPixelBufferGetPixelFormatType(pb), width, height)
            }
            return
        }
        CVPixelBufferLockBaseAddress(pb, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(pb, .readOnly) }
        guard let src = CVPixelBufferGetBaseAddress(pb) else { return }
        let bpr = CVPixelBufferGetBytesPerRow(pb)
        let now = CACurrentMediaTime()
        let rowBytes = width * 4
        if !hasPrev {
            for y in 0..<height { memcpy(prev + y * rowBytes, src + y * bpr, rowBytes) }
            hasPrev = true
            for i in lastChange.indices { lastChange[i] = now }
            return
        }
        var fast: [Int] = [], slow: [Int] = []
        let c = Tiler.cell
        // Whole rows first (one long vectorised compare each): on a mostly still screen nearly all
        // rows are equal and the cells under them are never looked at.
        if rowChanged.count != height { rowChanged = .init(repeating: false, count: height) }
        for y in 0..<height { rowChanged[y] = memcmp(src + y * bpr, prev + y * rowBytes, rowBytes) != 0 }
        for cy in 0..<ch {
            let y0 = cy * c, rows = min(c, height - y0)
            var lo = -1, hi = -1
            for y in y0..<(y0 + rows) where rowChanged[y] { if lo < 0 { lo = y }; hi = y }
            if lo < 0 { continue }
            for cx in 0..<cw {
                let x0 = cx * c, bytes = min(c, width - x0) * 4
                var changed = false
                for y in lo...hi where rowChanged[y] && memcmp(src + y * bpr + x0 * 4, prev + y * rowBytes + x0 * 4, bytes) != 0 {
                    changed = true; break
                }
                guard changed else { continue }
                for y in y0..<(y0 + rows) { memcpy(prev + y * rowBytes + x0 * 4, src + y * bpr + x0 * 4, bytes) }
                let i = cy * cw + cx
                heat[i] = heat[i] * Float(exp(-(now - heatAt[i]) / 0.15)) + 1
                heatAt[i] = now
                lastChange[i] = now
                if heat[i] > hotHeat { slow.append(i) } else { fast.append(i) }
            }
        }
        // Something small that keeps moving (the pointer, a spinner) stays exact: a few cells a frame
        // are cheap, and this path is the quickest to the screen. Only larger motion goes to video.
        // Unless that costs too much: a small patch of noise or a tiny video would be megabytes a second.
        let rate = exactRate * Double(exp(-(now - exactRateAt) / 0.25))
        if !slow.isEmpty && rate < maxExactRate {
            let small = smallPatches(slow)
            if !small.isEmpty { fast += small; fast.sort(); slow.removeAll { small.contains($0) } }
        }
        if fast.count > maxFastCells { slow += fast; fast = [] }
        let wall = wallMicros(hostSeconds)
        if !fast.isEmpty {
            let bytes = sendTiles(fast, wall: wall)
            exactRate = rate + Double(bytes) / 0.25        // bytes per second, averaged over ~¼ s
            exactRateAt = now
        }
        let uncover = slow.filter { covered[$0] }
        if !uncover.isEmpty {
            for i in uncover { covered[i] = false }
            sendClear(uncover, wall: wall)
        }
    }

    /// The busy cells that form small patches (touching cells, 8 ways) of at most `smallMotion`.
    private func smallPatches(_ busy: [Int]) -> Set<Int> {
        let set = Set(busy)
        var seen = Set<Int>(), out = Set<Int>()
        for start in busy where !seen.contains(start) {
            var patch = [start], k = 0
            seen.insert(start)
            while k < patch.count {
                for j in neighbours(patch[k]) where set.contains(j) && !seen.contains(j) { seen.insert(j); patch.append(j) }
                k += 1
            }
            if patch.count <= smallMotion { out.formUnion(patch) }
        }
        return out
    }

    private func neighbours(_ i: Int) -> [Int] {
        let cx = i % cw, cy = i / cw
        var out: [Int] = []
        out.reserveCapacity(8)
        for dy in -1...1 { for dx in -1...1 where dx != 0 || dy != 0 {
            let x = cx + dx, y = cy + dy
            if x >= 0 && x < cw && y >= 0 && y < ch { out.append(y * cw + x) }
        } }
        return out
    }

    private func refine(now: Double) {
        guard hasPrev else { return }
        var due: [Int] = []
        var estimate = 0
        for i in covered.indices where !covered[i] && now - lastChange[i] >= settle {
            if heat[i] * Float(exp(-(now - heatAt[i]) / 0.15)) > 0.6 { continue }
            due.append(i)
            estimate += 1100                       // typical compressed cell; checked again below
            if estimate >= refineBudget { break }
        }
        if !due.isEmpty { sendTiles(due, wall: wallMicros(now), budget: refineBudget) }
    }

    /// Cells (sorted) grouped into horizontal runs, as pixel rects.
    private func runs(_ cells: [Int]) -> [(x: Int, y: Int, w: Int, h: Int, cells: Range<Int>)] {
        var out: [(Int, Int, Int, Int, Range<Int>)] = []
        var k = 0
        let c = Tiler.cell
        while k < cells.count {
            var e = k + 1
            while e < cells.count && cells[e] == cells[e - 1] + 1 && cells[e] % cw != 0 && e - k < 16 { e += 1 }
            let cy = cells[k] / cw, cx = cells[k] % cw
            let x = cx * c, y = cy * c
            out.append((x, y, min((e - k) * c, width - x), min(c, height - y), k..<e))
            k = e
        }
        return out
    }

    @discardableResult
    private func sendTiles(_ cells: [Int], wall: UInt64, budget: Int = .max) -> Int {
        var body = Data()
        var count = 0
        for r in runs(cells) {
            let need = r.w * r.h * 4
            if raw.count < need { raw = .init(repeating: 0, count: need) }
            raw.withUnsafeMutableBytes { dst in
                for y in 0..<r.h { memcpy(dst.baseAddress! + y * r.w * 4, prev + (r.y + y) * width * 4 + r.x * 4, r.w * 4) }
            }
            let bound = Int(compressBound(uLong(need)))
            if zbuf.count < bound { zbuf = .init(repeating: 0, count: bound) }
            var zlen = uLongf(bound)
            let st = zbuf.withUnsafeMutableBufferPointer { z in
                raw.withUnsafeBufferPointer { s in compress2(z.baseAddress!, &zlen, s.baseAddress!, uLong(need), 1) }
            }
            guard st == Z_OK else { continue }
            for v in [r.x, r.y, r.w, r.h] { var b = UInt16(v).bigEndian; withUnsafeBytes(of: &b) { body.append(contentsOf: $0) } }
            var l = UInt32(zlen).bigEndian
            withUnsafeBytes(of: &l) { body.append(contentsOf: $0) }
            body.append(contentsOf: zbuf[0..<Int(zlen)])
            for k in r.cells { covered[cells[k]] = true }
            count += 1
            if body.count >= budget { break }
        }
        guard count > 0 else { return 0 }
        var head = Data()
        var p = wall.bigEndian
        withUnsafeBytes(of: &p) { head.append(contentsOf: $0) }
        var n = UInt16(count).bigEndian
        withUnsafeBytes(of: &n) { head.append(contentsOf: $0) }
        link.send(17, head + body)
        return body.count
    }

    private func sendClear(_ cells: [Int], wall: UInt64) {
        let rs = runs(cells)
        var d = Data()
        var p = wall.bigEndian
        withUnsafeBytes(of: &p) { d.append(contentsOf: $0) }
        var n = UInt16(rs.count).bigEndian
        withUnsafeBytes(of: &n) { d.append(contentsOf: $0) }
        for r in rs { for v in [r.x, r.y, r.w, r.h] { var b = UInt16(v).bigEndian; withUnsafeBytes(of: &b) { d.append(contentsOf: $0) } } }
        link.send(18, d)
    }
}
