// tvcast-cli: the same engine as the menu bar app, for the terminal and for testing.
//   tvcast-cli [--test-pattern | --extend] [--hevc] [--no-audio] [--fps 30|60] [--mbps N] [--host IP]
import Foundation

setvbuf(stdout, nil, _IOLBF, 0)
let args = CommandLine.arguments
var settings = StreamSettings()
var mode = Session.Mode.mirror
var host: String?
var testPattern = false
var i = 1
while i < args.count {
    func next() -> String { i += 1; return i < args.count ? args[i] : "" }
    switch args[i] {
    case "--extend": mode = .extend
    case "--hevc": settings.hevc = true
    case "--tiles": settings.tiles = true
    case "--no-audio": settings.audio = false
    case "--fps": settings.fps = Int(next()) ?? 60
    case "--mbps": settings.mbps = Double(next()) ?? 12
    case "--test-pattern": testPattern = true
    case "--host":
        let value = next()
        guard !value.isEmpty, !value.hasPrefix("-") else { print("--host requires an address"); exit(2) }
        host = value
    default: print("tvcast-cli [--test-pattern | --extend] [--hevc] [--no-audio] [--fps N] [--mbps N] [--host IP]"); exit(0)
    }
    i += 1
}

if testPattern {
    guard let host, mode == .mirror, !settings.tiles, [30, 60].contains(settings.fps) else {
        print("tvcast-cli --test-pattern --host IP [--fps 30|60] [--hevc] [--no-audio]")
        exit(2)
    }
    exit(runPattern(host: host, settings: settings))
}

let session = Session(host: host)
session.settings = settings
session.onState = { s in
    print("\nсостояние: \(s)")
    if case .failed = s { exit(1) }
}
session.onStats = { s in
    print(String(format: "\r%3.0f к/с %5.1f Мбит/с  точные %.1f мс (%d) | видео %.1f мс = захват %.1f + сжатие %.1f + сеть/очередь %.1f + декодер %.1f | rtt %.0f, пропущено %d   ",
                 s.fps, s.mbps, s.tileMs, s.tiles, s.latencyMs, s.captureMs, s.encodeMs, s.latencyMs - s.captureMs - s.encodeMs - s.decodeMs, s.decodeMs, s.rttMs, s.dropped), terminator: "")
    fflush(stdout)
}
var sources: [DispatchSourceSignal] = []
for sig in [SIGINT, SIGTERM, SIGHUP] {
    signal(sig, SIG_IGN)
    let src = DispatchSource.makeSignalSource(signal: sig, queue: .main)
    src.setEventHandler { session.stop(); print("\nОстановлено."); exit(0) }
    src.resume()
    sources.append(src)
}
SoundRouting.recoverIfNeeded()
session.start(mode)
dispatchMain()
