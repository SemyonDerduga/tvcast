#!/usr/bin/env bash
# Builds the menu bar app "Экран на ТВ.app" and the tvcast-cli tool.
set -euo pipefail
cd "$(dirname "$0")"
OUT=build
APP="$OUT/Экран на ТВ.app"
SDKFLAGS=(-O -swift-version 5 -target arm64-apple-macos14.0 -import-objc-header VirtualDisplay.h -lz)
# Sign with the same identity every time, so macOS keeps the screen recording permission.
IDENTITY="${TVCAST_SIGN_IDENTITY:-$(security find-identity -v -p codesigning | awk -F'"' '/Apple Development|Developer ID Application/{print $2; exit}')}"
IDENTITY="${IDENTITY:--}"

mkdir -p "$OUT"
swiftc "${SDKFLAGS[@]}" Core.swift cli/main.swift -o "$OUT/tvcast-cli"

rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
swiftc "${SDKFLAGS[@]}" -parse-as-library Core.swift App.swift -o "$APP/Contents/MacOS/TVCast"

cat > "$APP/Contents/Info.plist" <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleIdentifier</key><string>net.tvcast.mac</string>
  <key>CFBundleName</key><string>Экран на ТВ</string>
  <key>CFBundleDisplayName</key><string>Экран на ТВ</string>
  <key>CFBundleExecutable</key><string>TVCast</string>
  <key>CFBundleIconFile</key><string>AppIcon</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>1.2</string>
  <key>CFBundleVersion</key><string>2</string>
  <key>LSMinimumSystemVersion</key><string>14.0</string>
  <key>LSUIElement</key><true/>
  <key>NSLocalNetworkUsageDescription</key><string>Чтобы найти телевизор в домашней сети и передавать на него изображение.</string>
  <key>NSBonjourServices</key><array><string>_tvcast._tcp</string></array>
  <key>NSHighResolutionCapable</key><true/>
</dict>
</plist>
EOF

# App icon: white TV glyph on an Apple-blue squircle.
ICONSET="$OUT/AppIcon.iconset"
rm -rf "$ICONSET"; mkdir -p "$ICONSET"
cat > "$OUT/icon.swift" <<'EOF'
import AppKit
let dir = CommandLine.arguments[1]
for (size, scale) in [(16,1),(16,2),(32,1),(32,2),(128,1),(128,2),(256,1),(256,2),(512,1),(512,2)] {
    let px = CGFloat(size * scale)
    let img = NSImage(size: NSSize(width: px, height: px), flipped: false) { r in
        let inset = r.insetBy(dx: px * 0.09, dy: px * 0.09)
        let path = NSBezierPath(roundedRect: inset, xRadius: inset.width * 0.225, yRadius: inset.width * 0.225)
        NSGradient(starting: NSColor(red: 0.33, green: 0.62, blue: 1.0, alpha: 1), ending: NSColor(red: 0.04, green: 0.40, blue: 0.95, alpha: 1))!
            .draw(in: path, angle: -90)
        let cfg = NSImage.SymbolConfiguration(pointSize: px * 0.42, weight: .semibold).applying(.init(paletteColors: [.white]))
        if let sym = NSImage(systemSymbolName: "tv.fill", accessibilityDescription: nil)?.withSymbolConfiguration(cfg) {
            let s = sym.size
            sym.draw(in: NSRect(x: (px - s.width) / 2, y: (px - s.height) / 2, width: s.width, height: s.height))
        }
        return true
    }
    let rep = NSBitmapImageRep(data: img.tiffRepresentation!)!
    let name = scale == 1 ? "icon_\(size)x\(size).png" : "icon_\(size)x\(size)@2x.png"
    try! rep.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: "\(dir)/\(name)"))
}
EOF
swift "$OUT/icon.swift" "$ICONSET"
iconutil -c icns "$ICONSET" -o "$APP/Contents/Resources/AppIcon.icns"

codesign --force --sign "$IDENTITY" "$OUT/tvcast-cli"
codesign --force --sign "$IDENTITY" "$APP"
echo "Built $(pwd)/$APP (signed: $IDENTITY)"
