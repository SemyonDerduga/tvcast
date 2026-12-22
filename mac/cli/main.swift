// tvcast-cli: the same engine as the menu bar app, for the terminal and for testing.
//   tvcast-cli [--extend] [--hevc] [--no-audio] [--fps 30|60] [--mbps N] [--host IP]
import Foundation

setvbuf(stdout, nil, _IOLBF, 0)
let args = CommandLine.arguments
var settings = StreamSettings()
var mode = Session.Mode.mirror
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
    case "--host": UserDefaults.standard.set(next(), forKey: "tvcast.lastHost")
    default: print("tvcast-cli [--extend] [--hevc] [--no-audio] [--fps N] [--mbps N] [--host IP]"); exit(0)
    }
    i += 1
}

let session = Session()     // after the arguments: it reads the saved host
session.settings = settings
SoundRouting.recoverIfNeeded()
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
