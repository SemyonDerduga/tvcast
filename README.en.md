<div align="center">

<img src="docs/screenshots/tv-banner.png" width="320" alt="tvcast">

# tvcast

**Cast your Mac or Android phone to any Android TV with about 27 ms of latency. No Apple TV, no subscription, no cloud.**

[![Release](https://img.shields.io/github/v/release/SemyonDerduga/tvcast?color=0a66f2)](https://github.com/SemyonDerduga/tvcast/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-green.svg)](LICENSE)
![macOS 14+](https://img.shields.io/badge/macOS-14%2B%20%C2%B7%20Apple%20Silicon-black?logo=apple)
![Android TV 8.1+](https://img.shields.io/badge/TV-Android%208.1%2B-3ddc84?logo=android&logoColor=white)
![Android 10+](https://img.shields.io/badge/phone-Android%2010%2B-3ddc84?logo=android&logoColor=white)

[**Download**](#install) · [vs AirPlay](#tvcast-vs-airplay-chromecast-and-paid-alternatives) · [Results](#results) · [How it works](#how-it-works) · [Русский](README.md)

<img src="docs/screenshots/tv-idle.png" width="760" alt="TV waiting for a cast">

</div>

---

## What it is

Three small, free apps that turn an ordinary Android TV into a wireless display:

| Device | App | What it does |
|---|---|---|
| 📺 TV (Android TV, Yandex TV, any Android 8.1+) | **Трансляция** (Cast) | Receives picture and sound; comes to the front by itself when a sender connects |
| 💻 Mac (Apple Silicon, macOS 14+) | **Экран на ТВ** (Screen on TV) | Menu bar app: mirror, or use the TV as a second display; sound on the TV |
| 📱 Android phone (Android 10+) | **На телевизор** (To TV) | One "Show" button, a Quick Settings tile, game and video sound on the TV |

Everything runs directly over your home network: no accounts, servers, ads or telemetry. The build pulls in no third-party libraries. The UI is in Russian.

## Why, when AirPlay and Chromecast exist

- **No Apple TV needed.** AirPlay from a Mac targets Apple TV and AirPlay-licensed TVs only. This works with the TV you already have.
- **Latency good enough to work.** The pointer, typing and scrolling trail the Mac by about 27 ms plus the TV's own picture processing.
- **The TV as a real second display**, not just a mirror. macOS treats it as a monitor, and the app remembers where you placed it.
- **Sound and volume.** Sound goes to the TV. The Mac's volume keys control the TV's volume, and the TV shows its volume bar.
- **No blocky artifacts.** A lot of work went into removing the light and dark "squares" that wireless casting usually shows on dark scenes and around the pointer.
- **Free and open.** MIT licensed.

## tvcast vs AirPlay, Chromecast and paid alternatives

<div align="center">
<img src="docs/latency-comparison.svg" width="860" alt="Latency: tvcast 26–29 ms to decoded frame, AirPlay 100–200 ms, Duet 108 ms, Air Display 131 ms, Chromecast 260 ms, Miracast 400 ms">
</div>

<sub>The chart labels are in Russian: «до готового кадра» = to decoded frame (our measurement), «полный путь, оценка» = full path, estimate.</sub>

|  | **tvcast** | AirPlay | Chromecast | Duet Display | Luna Display |
|---|---|---|---|---|---|
| **Price** | **free, forever** | Apple TV 4K, $129–299 | Google TV Streamer, $149.99 | $19.99 + $5.99/mo | $89.99 dongle |
| **Claimed** | ~27 ms, and we show how | no figure published | no figure published | "zero lag" | 16–32 ms |
| **Measured** | **26–29 ms** to decoded frame | 100–200 ms | ~260 ms | 95–108 ms | 11–22 ms |
| **Mac screen on an ordinary TV** | ✅ any Android TV | Apple TV or AirPlay TV only | via Chrome only | ❌ tablet/PC only | ❌ iPad/Mac only |
| **TV as a second display** | ✅ | ✅ via Apple TV | ❌ | ❌ not a TV | ❌ not a TV |
| **Android phone → TV** | ✅ | ❌ | ✅ | ❌ | ❌ |
| **Open source** | ✅ MIT | ❌ | ❌ | ❌ | ❌ |

**In short:** 2–4× faster than AirPlay, roughly 10× faster than Chromecast and Miracast, with no box to buy. Only Luna Display matches our latency, and it is an $89.99 dongle that shows on an iPad, not a TV.

**Being honest about the numbers.** Other figures are mostly camera-measured glass to glass, while our 27 ms ends at the decoded frame on the TV. Adding refresh and the TV's own processing in Game mode, we estimate our full path at ≈ 45–55 ms, still 2–4× below AirPlay. Where we lose: no encryption (home network only), and macOS may show protected video as black. All sources, methods and caveats are in the [detailed comparison](docs/COMPARISON.md) (in Russian).

## Screenshots

<table>
<tr>
<td align="center" width="40%"><img src="docs/screenshots/mac-panel.png" width="300" alt="Mac app"><br><sub><b>Mac:</b> mode, sound, low-bandwidth mode</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/phone.png" width="200" alt="Phone app"><br><sub><b>Phone:</b> one button</sub></td>
</tr>
<tr>
<td align="center" colspan="2"><img src="docs/screenshots/tv-idle.png" width="620" alt="TV"><br><sub><b>TV:</b> idle screen. When a cast starts the app comes forward, and when it ends the TV returns to what it was showing</sub></td>
</tr>
</table>

## Results

### Latency

Method: Mac → TV over the home network, full-screen animation at 60 fps. Every frame carries its capture timestamp, and the TV reports when its decoder released it. The two clocks are aligned using the ping with the shortest round trip.

| Stage | Time |
|---|---|
| Screen capture (ScreenCaptureKit) | ≈ 0–2 ms |
| Hardware H.264 encode on the Mac | **13.8 ms** |
| Network and queue (Wi-Fi, RTT 3–4 ms) | 3–5 ms |
| TV hardware decoder | **12.3 ms** |
| **Total, capture on the Mac → decoded frame on the TV** | **≈ 27 ms** (26–29 ms) at 56–57 fps |

| Scenario | Latency |
|---|---|
| Full-screen animation, 60 fps | **26–29 ms** |
| Everyday work: pointer, typing, small changes | **20–24 ms** (encode 5–7 ms) |
| The project's first working version, for comparison | ≈ 53 ms |

**Not included:** the TV's own picture processing (panel, enhancers, motion smoothing), which ranges from a few to tens of milliseconds depending on the model. Use the TV's **Game** picture mode to cut most of it. We have not done a camera-based glass-to-glass measurement, so with that processing we estimate the full path at ≈ 45–55 ms (see the comparison below).

<sub>Test setup: MacBook Pro M1 Max (macOS 26) on Wi-Fi 5, Hi 50USY151X TV (Yandex TV, Android 9, MStar), Mac screen 1648×1072, on AC power (see GPU warm-up below). Latency from the phone has not been measured yet.</sub>

### Picture quality

- **H.264 Constrained High, 1080p, 60 fps, up to 40 Mbit/s.** Bits are spent only where the picture changes; a still screen costs almost nothing.
- **A quality floor (MaxQP 25).** No block is ever coded coarsely, which removes the typical light and dark squares on dark scenes and around a moving pointer.
- **Still screens sharpen.** When the picture stops changing, the last frame (often coded in a hurry, mid-motion) is re-sent a few times, each pass fixing what the previous one missed. Text turns crisp within a fraction of a second.
- **Correct colours.** BT.709 conversion on the GPU, as in broadcast video.
- **Low-bandwidth mode:** 720p instead of 1080p for weak Wi-Fi.

## Install

> All files are in the [latest release](https://github.com/SemyonDerduga/tvcast/releases/latest).

### 1. TV

Download [`tvcast-tv.apk`](https://github.com/SemyonDerduga/tvcast/releases/latest/download/tvcast-tv.apk) and install it from a USB stick with the TV's file manager, or with ADB:

```bash
adb connect <tv-ip>:5555
adb install tvcast-tv.apk
```

Open **Трансляция** once. From then on it starts with the TV and listens in the background.

**Receiver 2.3.2 built from source** supports both 32-bit and 64-bit ARM. Press **OK** while waiting or casting to switch between minimum latency (default) and smooth video. Smooth video allows up to 90 ms of extra presentation time to absorb Wi-Fi jitter. The choice survives a restart. Choose minimum latency for interactive work.

The Xiaomi TV Stick 4K (MiTV-AYFR0, Android TV 11) needed “Display over other apps” to bring a cast to the foreground automatically. If sound starts while Home stays visible, open the receiver manually or enable this permission in Settings. The ADB equivalent is `adb shell appops set net.tvcast.receiver SYSTEM_ALERT_WINDOW allow`. Use `default` instead of `allow` to reset it. Only enable this on a trusted network. This firmware denies apps access to `/dev/uinput`, so the phone mouse is unavailable.

For the phone remote, optionally grant these permissions over ADB. Without them the remote still works, but as a plain mouse: no frame under the pointer, no first-click opening on the home screen, no edge scrolling:

```bash
adb shell pm grant net.tvcast.receiver android.permission.DUMP
adb shell pm grant net.tvcast.receiver android.permission.PACKAGE_USAGE_STATS
adb shell appops set net.tvcast.receiver GET_USAGE_STATS allow
adb shell appops set net.tvcast.receiver SYSTEM_ALERT_WINDOW allow
```

The last one draws the frame that jumps straight to whatever is under the pointer. Without it the TV's own selection runs after the pointer, one item at a time.

### 2. Mac

1. Download [`tvcast-mac.zip`](https://github.com/SemyonDerduga/tvcast/releases/latest/download/tvcast-mac.zip), unzip it and move **Экран на ТВ** to Applications.
2. The app is not notarized, so macOS blocks it on first launch. Open **System Settings → Privacy & Security** and click **Open Anyway**, or run:
   ```bash
   xattr -dr com.apple.quarantine "/Applications/Экран на ТВ.app"
   ```
3. Allow **Screen Recording** when macOS asks.
4. **Sound on the TV** (optional): install the free [BlackHole 2ch](https://github.com/ExistentialAudio/BlackHole) driver (`brew install blackhole-2ch`). Without it the picture works and sound stays on the Mac.

In Mac build 1.3, click the arrow next to the TV name before casting. Select a discovered receiver or enter the IPv4 address shown on its waiting screen. The Mac remembers the selection and will not switch to another TV if the receiver is unavailable. Stop casting to change the selection.

### 3. Phone

Open **Трансляция** on the TV and scan its QR code with the phone, or download [`tvcast-phone.apk`](https://github.com/SemyonDerduga/tvcast/releases/latest/download/tvcast-phone.apk) yourself. Install it, tap **Показать** (Show) and confirm the system screen-sharing prompt. For one-tap casting, add the **На телевизор** tile to Quick Settings.

## Usage

1. Put the Mac and the TV on the same network. The TV is found automatically over Bonjour/mDNS.
2. Click the 📺 icon in the menu bar, or just open the app to get a window.
3. Choose **Повтор экрана** (mirror) or **Отдельный дисплей** (separate display). The first time, macOS asks you to pick "Extend" in its Screen Mirroring menu; it remembers from then on.
4. Click the active mode again to stop.

### The phone as a remote mouse

In the phone app tap **Использовать как пульт** (Use as remote). No Bluetooth pairing, no setup: the phone finds the TV on the same Wi‑Fi and the TV shows its ordinary system pointer, as with a USB mouse.

- **Point and turn.** Aim the phone at the TV and turn it; the pointer follows your hand (gyroscope, works at any grip angle, stays put while your hand is still).
- **Arrows and OK, like a TV remote.** A ring of arrows in the middle: tap to step, hold to repeat. OK behaves as on LG remotes: it clicks at the pointer if the pointer moved last, and is a plain OK after the arrows.
- **Tap outside the ring to click.** The gyroscope freezes for the length of a short tap, and the hand's twitch just before it is taken back.
- **Slide one finger** for trackpad motion (even starting on an arrow), two fingers to scroll, two-finger tap for right click, hold then slide to drag.
- **Edge scrolling, like LG.** Rest the pointer on the left or right edge and the row under it slides slowly that way, faster the longer you stay; top and bottom scroll the page.
- **A frame under the pointer, like LG.** Point at a tile or button and the frame jumps to it at once. The first click opens it, even if you hit the caption or the gap beside it. For a distant tile the TV first has to bring its own selection there, which takes up to a second or so. The arrows continue from the TV's own selection. Apps that draw everything themselves (YouTube, Zona, web pages) get a plain pointer without the frame.
- **Hold and turn the phone to drag:** the list follows the pointer. Just holding is a long press.
- **Buttons:** Back, Home, play/pause, volume. The phone's own volume keys change the TV's volume.
- A speed slider, and pointing can be turned off to use the trackpad only.

It controls the TV itself (its apps, menus and players), with or without a cast running: the picture uses port 7878, the remote its own port 7879. During a Mac cast the pointer moves on the TV, not on the Mac; controlling the Mac from the phone is not there yet.

**Icon hidden behind the notch?** Open the app from Applications and a window with the same controls appears.

`tvcast-cli` is the same engine without the UI, and prints a live per-stage latency breakdown:

```bash
tvcast-cli [--extend] [--hevc] [--no-audio] [--fps 30|60] [--mbps N] [--host IP]
tvcast-cli --test-pattern --host 192.168.1.50 --fps 60
```

With `--host`, the client only connects to that TV. Use `--test-pattern` with its address to send 10 seconds of moving 1080p bars and silent PCM without capturing the Mac desktop or audio. Check for smooth movement and a clean return to the previous screen. Exit code 0 means the receiver answered a ping and returned multiple decoder reports, including one near the end. The reports measure decoding, not display refresh. Add `--hevc` to test HEVC.

## How it works

```mermaid
flowchart LR
    subgraph Mac["Mac"]
        SCK["ScreenCaptureKit<br/>screen + audio"] --> GPU["GPU scale<br/>BT.709"]
        GPU --> VT["VideoToolbox H.264<br/>low-latency, CAVLC,<br/>no B-frames"]
    end
    subgraph Phone["Phone"]
        MP["MediaProjection +<br/>audio capture"] --> MC["MediaCodec H.264"]
    end
    VT -- "TCP :7878" --> RX
    MC -- "TCP :7878" --> RX
    subgraph TV["TV"]
        RX["Receiver"] --> DEC["Hardware decoder<br/>→ Surface"]
        RX --> AT["Low-latency AudioTrack"]
        DEC -.-> N["Nudge: empty frame<br/>pushes the real one out"]
    end
```

One TCP stream: no RTP, no WebRTC, no "just in case" buffers. The TV advertises `_tvcast._tcp`.

### Latency tricks

1. **Nudge.** TV decoders release a picture only when they see the start of the next one. Right behind every real frame, the receiver injects a ~12-byte P-frame with every macroblock skipped (an exact copy). The decoder releases the real frame immediately, saving one whole frame (≈16 ms at 60 fps) at no cost to the sender. It needs CAVLC, which is why the Mac encodes with it.
2. **GPU warm-up on AC power.** Between short bursts of work, macOS drops the media engine into a low-power state. While casting, one GPU core is kept gently busy (~0% CPU). On an M1 Max, a 1080p frame encodes in 5.2 ms instead of 7.8 ms (13.8 instead of 15.6 ms under animation). It stays off on battery.
3. **Low-latency encoder settings.** Low-latency rate control, no frame reordering, `MaxFrameDelayCount = 0`, a key frame every 10 s or when the TV asks.
4. **Drop, don't queue.** If the network is behind, a new frame is dropped instead of queued, so a Wi-Fi hiccup can't snowball into seconds of lag.
5. **Decode straight to the Surface.** No frame copies on the TV.

### Tried and disabled: the sharp layer

Still areas were sent as exact pixels and only motion went as video. Text was pixel-perfect and pointer latency dropped to ~17–23 ms. But TVs process video and overlaid graphics through different pipelines (brightness, contrast, noise reduction), and cell edges showed up as light and dark squares. Quality wins, so it is off by default. To experiment: `defaults write net.tvcast.mac tvcast.tiles -bool true`.

## Building

No Gradle, no Xcode project, no dependencies:

```bash
./mac/build.sh        # Xcode Command Line Tools → mac/build/Экран на ТВ.app + tvcast-cli
./receiver/build.sh   # Android SDK (build-tools 34, platform 34) + NDK + JDK → receiver/tvcast-receiver.apk
./phone/build.sh      # same, plus ffmpeg for the icon → phone/tvcast-phone.apk
```

`mac/build.sh` signs with the first "Apple Development" identity it finds, so macOS keeps the Screen Recording permission across rebuilds. Set `TVCAST_SIGN_IDENTITY` to choose one; `-` gives an ad-hoc signature.

The wire protocol is documented at the top of [`Receiver.java`](receiver/src/net/tvcast/receiver/Receiver.java); the remote's (port 7879, fixed 6-byte messages) at the top of [`RemoteServer.java`](receiver/src/net/tvcast/receiver/RemoteServer.java).

## Limitations

- **Home network only.** No encryption and no pairing: any device on your LAN can connect to the TV. That includes the remote: anyone on the LAN can move the pointer. Never expose ports 7878 and 7879 to the internet.
- **The remote mouse depends on the TV firmware.** The pointer is a virtual device made through `/dev/uinput`. The tested TV leaves it open to apps, so no root or adb is needed, reboots included. The frame, first-click opening and edge scrolling need the permissions from Install: Android does not tell apps where the pointer is or what has focus, so the remote reads the system's own diagnostics. Where it is closed, the phone says the TV cannot show a pointer. Gyro sensitivity was tuned on an emulator; adjust it with the slider on a real phone.
- **Mac: Apple Silicon and macOS 14+ only.** The second-display mode uses the undocumented `CGVirtualDisplay` API, which a macOS update could break.
- **Sound from the Mac needs BlackHole.**
- **Tested on one set of devices:** MacBook Pro M1 Max, Hi 50USY151X TV (Yandex TV, Android 9), and an Android emulator for the phone. Other TV decoders may behave differently; please [open an issue](https://github.com/SemyonDerduga/tvcast/issues) with your TV model.
- **Not AirPlay.** It is a custom protocol; the TV does not appear in macOS's AirPlay menu.
- **DRM.** macOS may show protected video (Netflix, Apple TV+ and similar) as black in any screen capture.

## License

[MIT](LICENSE).
