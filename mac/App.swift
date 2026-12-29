// TVCast menu bar app: one click to mirror the Mac or to use the TV as a separate display.
import AppKit
import Network
import ServiceManagement
import SwiftUI

@MainActor
final class Model: ObservableObject {
    /// One model for the menu bar panel and the window, so both show and drive the same session.
    static let shared = Model()
    @Published var state: Session.State = .idle
    @Published var mode: Session.Mode?
    @Published var stats: Session.Stats?
    @Published var tv: TVInfo?
    @Published var receivers: [TVInfo] = []
    @Published var searching = false
    @Published var needsPermission = false
    @Published var audioToTV: Bool {
        didSet {
            UserDefaults.standard.set(audioToTV, forKey: "tvcast.audio")
            session.settings.audio = audioToTV
            session.restart() // apply right away
        }
    }
    /// The whole picture as 720p video instead of 1080p: less Wi-Fi traffic, softer picture.
    /// (Measured: neither the Mac's encoder nor the TV's decoder gets faster with fewer pixels.)
    @Published var fastMode: Bool {
        didSet {
            UserDefaults.standard.set(fastMode, forKey: "tvcast.fast")
            session.settings.maxHeight = fastMode ? 720 : 1080
            session.restart()
        }
    }
    @Published var launchAtLogin: Bool {
        didSet {
            guard launchAtLogin != (SMAppService.mainApp.status == .enabled) else { return }
            do {
                if launchAtLogin { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() }
            } catch {
                launchAtLogin = SMAppService.mainApp.status == .enabled
            }
        }
    }

    let session = Session()
    let blackHoleInstalled = SoundRouting.isAvailable

    init() {
        SoundRouting.recoverIfNeeded()
        audioToTV = UserDefaults.standard.object(forKey: "tvcast.audio") as? Bool ?? true
        launchAtLogin = SMAppService.mainApp.status == .enabled
        fastMode = UserDefaults.standard.bool(forKey: "tvcast.fast")
        session.settings.audio = audioToTV
        session.settings.maxHeight = fastMode ? 720 : 1080
        // The sharp layer (exact pixels drawn over the video) is off: the TV runs its video plane and
        // its graphics plane through different picture processing, so the exact cells showed up as
        // lighter and darker squares. One video for the whole screen looks uniform.
        // To try it again: defaults write net.tvcast.mac tvcast.tiles -bool true
        session.settings.tiles = UserDefaults.standard.object(forKey: "tvcast.tiles") as? Bool ?? false
        tv = session.tv
        session.onState = { [weak self] s in
            Task { @MainActor in
                guard let self else { return }
                self.state = s
                self.mode = self.session.mode
                if s != .streaming { self.stats = nil }
            }
        }
        session.onStats = { [weak self] st in Task { @MainActor in self?.stats = st } }
        session.onTV = { [weak self] t in Task { @MainActor in self?.tv = t } }
        refresh()
        // One-shot resume after an update: defaults write net.tvcast.mac tvcast.resume mirror|extend
        if let r = UserDefaults.standard.string(forKey: "tvcast.resume") {
            UserDefaults.standard.removeObject(forKey: "tvcast.resume")
            if CGPreflightScreenCaptureAccess() { session.start(r == "extend" ? .extend : .mirror) }
        }
    }

    var active: Bool { mode != nil }

    func refresh() {
        guard !searching, mode == nil else { return }
        searching = true
        session.refreshTV { [weak self] found in
            Task { @MainActor in
                guard let self else { return }
                self.searching = false
                self.receivers = found
            }
        }
    }

    func toggle(_ m: Session.Mode) {
        if mode == m {
            session.stop()
            return
        }
        guard CGPreflightScreenCaptureAccess() else {
            needsPermission = true
            CGRequestScreenCaptureAccess()
            return
        }
        needsPermission = false
        session.start(m)
    }

    var statusText: String {
        switch state {
        case .connecting: return "Подключаюсь…"
        case .reconnecting: return "Связь потеряна, переподключаюсь…"
        case .waitingForDisplay: return "Включите дисплей в macOS"
        case .failed(let msg): return msg
        case .streaming: return mode == .extend ? "Отдельный дисплей" : "Повтор экрана"
        case .idle:
            if searching && tv == nil { return "Ищу в сети…" }
            if tv == nil { return receivers.isEmpty ? "Откройте «Трансляцию» на ТВ" : "Выберите телевизор" }
            return receivers.contains { $0.host == tv?.host } ? "В сети" : "Выбран вручную"
        }
    }

    func quit() {
        session.stop()
        NSApp.terminate(nil)
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    var stopSession: (() -> Void)?
    private var signalSources: [DispatchSourceSignal] = []

    private var window: NSWindow?

    func applicationDidFinishLaunching(_ notification: Notification) {
        stopSession = { Model.shared.session.stop() }
        // Opened by the person (Finder, Spotlight, Launchpad): show the window, because the menu bar
        // icon can be hidden behind the notch when the menu bar is full. Not when started at login.
        let event = NSAppleEventManager.shared().currentAppleEvent
        let atLogin = event?.eventID == kAEOpenApplication &&
            event?.paramDescriptor(forKeyword: keyAEPropData)?.enumCodeValue == keyAELaunchedAsLogInItem
        if !atLogin { showWindow() }
        for sig in [SIGINT, SIGTERM, SIGHUP] {
            signal(sig, SIG_IGN)
            let src = DispatchSource.makeSignalSource(signal: sig, queue: .main)
            src.setEventHandler { [weak self] in self?.stopSession?(); exit(0) }
            src.resume()
            signalSources.append(src)
        }
    }

    func applicationWillTerminate(_ notification: Notification) { stopSession?() }

    /// Opening the app again while it runs (Spotlight, Finder, Launchpad) brings the window back.
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        showWindow()
        return false
    }

    @MainActor func showWindow() {
        if window == nil {
            let host = NSHostingController(rootView: Panel().environmentObject(Model.shared)
                .onAppear { Model.shared.refresh() })
            let w = NSWindow(contentViewController: host)
            w.title = "Экран на ТВ"
            w.styleMask = [.titled, .closable, .fullSizeContentView]
            w.titlebarAppearsTransparent = true
            w.isReleasedWhenClosed = false
            w.center()
            window = w
        }
        NSApp.activate(ignoringOtherApps: true)
        window?.makeKeyAndOrderFront(nil)
    }
}

@main
struct TVCastApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) var delegate
    @StateObject private var model = Model.shared

    var body: some Scene {
        MenuBarExtra {
            Panel()
                .environmentObject(model)
                .onAppear { model.refresh() }
        } label: {
            Image(systemName: model.active ? "tv.fill" : "tv")
        }
        .menuBarExtraStyle(.window)
    }
}

// MARK: - Motion
// One spring family for the whole panel, so everything moves as one physical object.
extension Animation {
    static let panel = Animation.spring(response: 0.38, dampingFraction: 0.82)
    static let press = Animation.spring(response: 0.22, dampingFraction: 0.62)
    static let tick = Animation.spring(response: 0.3, dampingFraction: 0.9)
}

extension AnyTransition {
    /// Cards drop in from just above and settle; they leave by shrinking toward where they came from.
    static let card = AnyTransition.asymmetric(
        insertion: .opacity.combined(with: .scale(scale: 0.94, anchor: .top)).combined(with: .offset(y: -6)),
        removal: .opacity.combined(with: .scale(scale: 0.97, anchor: .top)))
}

/// Rings that leave the TV icon while it is sending, like a broadcast mark.
struct Broadcast: View {
    var active: Bool
    var body: some View {
        TimelineView(.animation(minimumInterval: 1 / 60, paused: !active)) { tl in
            let t = tl.date.timeIntervalSinceReferenceDate
            ZStack {
                ForEach(0..<2) { i in
                    let f = (t / 1.8 + Double(i) / 2).truncatingRemainder(dividingBy: 1)
                    Circle()
                        .stroke(Color.accentColor.opacity(active ? 0.55 * (1 - f) : 0), lineWidth: 1.5)
                        .scaleEffect(1 + f * 0.75)
                }
            }
        }
        .allowsHitTesting(false)
    }
}

/// A thin arc that runs around the icon while a mode is starting.
struct Spinner: View {
    @State private var spin = false
    var body: some View {
        Circle()
            .trim(from: 0.08, to: 0.72)
            .stroke(Color.white, style: StrokeStyle(lineWidth: 2, lineCap: .round))
            .rotationEffect(.degrees(spin ? 360 : 0))
            .animation(.linear(duration: 0.9).repeatForever(autoreverses: false), value: spin)
            .onAppear { spin = true }
    }
}

// MARK: - Panel (Control Center style)

struct Panel: View {
    @EnvironmentObject var m: Model
    @State private var choosingTV = false
    @State private var address = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            header
            if choosingTV && !m.active { receiverList }
            HStack(spacing: 8) {
                ModeTile(title: "Повтор\nэкрана", symbol: "rectangle.on.rectangle",
                         active: m.mode == .mirror, busy: m.mode == .mirror && m.state != .streaming) { m.toggle(.mirror) }
                ModeTile(title: "Отдельный\nдисплей", symbol: "rectangle.split.2x1",
                         active: m.mode == .extend, busy: m.mode == .extend && m.state != .streaming) { m.toggle(.extend) }
            }
            if let s = m.stats, s.latencyMs >= 0 {
                StatsRow(stats: s).transition(.card)
            }
            if m.needsPermission { permissionNote.transition(.card) }
            if m.state == .waitingForDisplay { extendNote.transition(.card) }
            Divider().padding(.horizontal, -2)
            VStack(spacing: 8) {
                SettingRow(symbol: "speaker.wave.2.fill", title: "Звук на телевизоре",
                           subtitle: m.blackHoleInstalled ? "Громкость Mac управляет телевизором" : "Нужен драйвер BlackHole",
                           isOn: $m.audioToTV)
                    .disabled(!m.blackHoleInstalled)
                SettingRow(symbol: "hare.fill", title: "Экономный режим",
                           subtitle: "Видео 720p вместо 1080p — меньше нагрузка на Wi‑Fi, картинка мягче", isOn: $m.fastMode)
                SettingRow(symbol: "power", title: "Открывать при входе", subtitle: nil, isOn: $m.launchAtLogin)
            }
            Divider().padding(.horizontal, -2)
            HStack {
                Button("Настройки дисплеев…") {
                    NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.Displays-Settings.extension")!)
                }
                Spacer()
                Button("Завершить") { m.quit() }
            }
            .buttonStyle(.borderless)
            .font(.system(size: 12))
            .foregroundStyle(.secondary)
        }
        .padding(14)
        .frame(width: 304)
        .animation(.panel, value: m.stats != nil)
        .animation(.panel, value: m.needsPermission)
        .animation(.panel, value: m.state)
        .animation(.panel, value: m.tv?.name)
        .onChange(of: m.active) { _, active in if active { choosingTV = false } }
    }

    private func choose(_ tv: TVInfo) {
        m.session.selectTV(tv)
        address = ""
        choosingTV = false
    }

    private var receiverList: some View {
        VStack(alignment: .leading, spacing: 9) {
            ForEach(m.receivers, id: \.host) { item in
                Button { choose(item) } label: {
                    HStack {
                        Image(systemName: item.host == m.tv?.host ? "checkmark.circle.fill" : "tv")
                        Text(item.name).lineLimit(1)
                        Spacer()
                        Text(item.host).foregroundStyle(.secondary)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
            }
            let ip = address.trimmingCharacters(in: .whitespacesAndNewlines)
            HStack {
                TextField("IPv4-адрес телевизора", text: $address)
                    .onSubmit { if IPv4Address(ip) != nil { chooseAddress(ip) } }
                Button("Выбрать") { chooseAddress(ip) }.disabled(IPv4Address(ip) == nil)
            }
            Button("Обновить список") { m.refresh() }
                .buttonStyle(.link).disabled(m.searching)
        }
        .font(.system(size: 12))
    }

    private func chooseAddress(_ ip: String) {
        choose(m.receivers.first { $0.host == ip } ?? TVInfo(name: ip, host: ip))
    }

    /// The rings play for a moment when a cast starts. Running for its whole length they would keep
    /// the mirrored screen changing at 60 fps: constant encoding, and a picture that never settles.
    @State private var ringing = false

    private var header: some View {
        HStack(spacing: 10) {
            ZStack {
                Broadcast(active: ringing)
                Circle().fill(m.active ? Color.accentColor : Color.primary.opacity(0.1))
                    .shadow(color: Color.accentColor.opacity(m.active ? 0.45 : 0), radius: 8, y: 2)
                Image(systemName: m.active ? "tv.fill" : "tv")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(m.active ? Color.white : Color.primary)
                    .contentTransition(.symbolEffect(.replace))
                    .symbolEffect(.bounce, value: m.state == .streaming)
            }
            .frame(width: 34, height: 34)
            .animation(.panel, value: m.active)
            .task(id: m.state == .streaming) {
                ringing = m.state == .streaming
                guard ringing else { return }
                try? await Task.sleep(nanoseconds: 3_600_000_000)
                ringing = false
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(m.tv?.name ?? "Телевизор").font(.system(size: 13, weight: .semibold)).lineLimit(1)
                HStack(spacing: 5) {
                    Circle().fill(dotColor).frame(width: 6, height: 6)
                        .scaleEffect(m.state == .streaming ? 1.15 : 1)
                        .animation(.press, value: m.state)
                    let line = m.tv.map { "\(m.statusText) · \($0.host)" } ?? m.statusText
                    Text(line)
                        .font(.system(size: 11)).foregroundStyle(.secondary).lineLimit(1)
                        .id(line)
                        .transition(.asymmetric(insertion: .opacity.combined(with: .offset(y: 5)),
                                                removal: .opacity.combined(with: .offset(y: -5))))
                }
            }
            Spacer(minLength: 0)
            if m.searching { ProgressView().controlSize(.small) }
            if !m.active {
                Button {
                    choosingTV.toggle()
                    if choosingTV { m.refresh() }
                } label: {
                    Image(systemName: choosingTV ? "chevron.up.circle.fill" : "chevron.down.circle")
                        .font(.system(size: 18))
                }
                .buttonStyle(.plain)
                .help("Выбрать телевизор")
                .accessibilityLabel("Выбрать телевизор")
            }
        }
    }

    private var dotColor: Color {
        switch m.state {
        case .streaming: return .green
        case .connecting, .reconnecting, .waitingForDisplay: return .orange
        case .failed: return .red
        case .idle: return m.tv == nil ? .secondary : .green.opacity(0.7)
        }
    }

    private var extendNote: some View {
        VStack(alignment: .leading, spacing: 6) {
            Label("Один раз включите дисплей", systemImage: "rectangle.on.rectangle")
                .font(.system(size: 12, weight: .semibold))
            Text("Нажмите значок «Повтор экрана» в строке меню (или Пункт управления → Повтор экрана) и выберите «Расширить». macOS запомнит выбор.")
                .font(.system(size: 11)).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 10, style: .continuous).fill(Color.accentColor.opacity(0.12)))
    }

    private var permissionNote: some View {
        VStack(alignment: .leading, spacing: 6) {
            Label("Нужен доступ к записи экрана", systemImage: "lock.fill")
                .font(.system(size: 12, weight: .semibold))
            Text("Включите «Экран на ТВ» в списке, затем нажмите режим ещё раз.")
                .font(.system(size: 11)).foregroundStyle(.secondary)
            Button("Открыть настройки") {
                NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture")!)
            }
            .controlSize(.small)
        }
        .padding(10)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 10, style: .continuous).fill(Color.orange.opacity(0.12)))
    }
}

struct ModeTile: View {
    let title: String
    let symbol: String
    let active: Bool
    let busy: Bool
    let action: () -> Void
    @State private var hover = false

    var body: some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 10) {
                ZStack {
                    Circle().fill(active ? Color.white.opacity(0.22) : Color.primary.opacity(0.08))
                    Image(systemName: symbol).font(.system(size: 15, weight: .semibold))
                        .symbolEffect(.bounce.up, value: active)
                        .opacity(busy ? 0.55 : 1)
                    if busy { Spinner().padding(1).transition(.opacity.combined(with: .scale(scale: 0.6))) }
                }
                .frame(width: 32, height: 32)
                Text(title)
                    .font(.system(size: 12, weight: .semibold))
                    .multilineTextAlignment(.leading)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(11)
            .foregroundStyle(active ? Color.white : Color.primary)
            .background(
                ZStack {
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .fill(Color.primary.opacity(hover ? 0.10 : 0.06))
                    // The accent fill grows out of the icon, the way Control Center tiles light up.
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .fill(Color.accentColor)
                        .scaleEffect(active ? 1 : 0.2, anchor: .topLeading)
                        .opacity(active ? 1 : 0)
                        .shadow(color: Color.accentColor.opacity(active ? 0.35 : 0), radius: 10, y: 4)
                }
            )
            .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
        .buttonStyle(PressScale())
        .onHover { hover = $0 }
        .animation(.panel, value: active)
        .animation(.panel, value: busy)
        .animation(.easeOut(duration: 0.15), value: hover)
    }
}

struct PressScale: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.95 : 1)
            .brightness(configuration.isPressed ? -0.03 : 0)
            .animation(.press, value: configuration.isPressed)
    }
}

struct StatsRow: View {
    let stats: Session.Stats

    var body: some View {
        HStack(spacing: 12) {
            metric("bolt.fill", Double(Int(stats.latencyMs.rounded())), "\(Int(stats.latencyMs.rounded()))", "мс")
            metric("film", Double(Int(stats.fps.rounded())), "\(Int(stats.fps.rounded()))", "к/с")
            metric("wifi", (stats.mbps * 10).rounded() / 10, String(format: "%.1f", stats.mbps), "Мбит/с")
        }
        .lineLimit(1)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.horizontal, 2)
    }

    private func metric(_ symbol: String, _ number: Double, _ value: String, _ caption: String) -> some View {
        HStack(spacing: 5) {
            Image(systemName: symbol).font(.system(size: 10, weight: .semibold)).foregroundStyle(.secondary)
            // Digits roll to their new value instead of flickering.
            Text(value).font(.system(size: 12, weight: .semibold)).monospacedDigit()
                .contentTransition(.numericText(value: number))
                .animation(.tick, value: number)
            Text(caption).font(.system(size: 11)).foregroundStyle(.secondary)
        }
    }
}

struct SettingRow: View {
    let symbol: String
    let title: String
    let subtitle: String?
    @Binding var isOn: Bool

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: symbol)
                .font(.system(size: 12, weight: .semibold))
                .frame(width: 26, height: 26)
                .background(Circle().fill(Color.primary.opacity(0.08)))
            VStack(alignment: .leading, spacing: 1) {
                Text(title).font(.system(size: 12, weight: .medium))
                if let subtitle { Text(subtitle).font(.system(size: 10.5)).foregroundStyle(.secondary) }
            }
            Spacer()
            Toggle("", isOn: $isOn).toggleStyle(.switch).controlSize(.mini).labelsHidden()
        }
    }
}
