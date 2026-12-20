// Draws the receiver's launcher icon and TV banner (the same TV-with-waves mark as the idle
// screen, on the Mac app's blue). Run by build.sh: swift art.swift <res/drawable-xhdpi dir>
import AppKit

let dir = CommandLine.arguments[1]

/// The mark in its 132 x 92 design units (y down), as ScreenActivity.Glyph draws it.
func drawMark(in ctx: CGContext, x: CGFloat, y: CGFloat, unit u: CGFloat) {
    ctx.saveGState()
    ctx.translateBy(x: x, y: y)
    ctx.setLineCap(.round); ctx.setLineJoin(.round)
    let white = CGColor(red: 1, green: 1, blue: 1, alpha: 1)
    // The TV: a faint fill, a white outline, the stand.
    let screen = CGRect(x: 8 * u, y: 4 * u, width: 116 * u, height: 68 * u)
    let body = CGPath(roundedRect: screen, cornerWidth: 10 * u, cornerHeight: 10 * u, transform: nil)
    ctx.addPath(body); ctx.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 0.14)); ctx.fillPath()
    ctx.setStrokeColor(white); ctx.setLineWidth(5.5 * u)
    ctx.addPath(body); ctx.strokePath()
    ctx.move(to: CGPoint(x: 46 * u, y: 88 * u)); ctx.addLine(to: CGPoint(x: 86 * u, y: 88 * u))
    ctx.move(to: CGPoint(x: 66 * u, y: 72 * u)); ctx.addLine(to: CGPoint(x: 66 * u, y: 88 * u))
    ctx.strokePath()
    // Two waves above the dot.
    let c = CGPoint(x: 66 * u, y: 58 * u)
    ctx.setLineWidth(5 * u)
    for (r, a) in [(CGFloat(20), CGFloat(1)), (CGFloat(36), CGFloat(0.55))] {
        ctx.setStrokeColor(CGColor(red: 1, green: 1, blue: 1, alpha: a))
        for i in 0...40 {
            let ang = (205 + 130 * CGFloat(i) / 40) * .pi / 180
            let p = CGPoint(x: c.x + r * u * cos(ang), y: c.y + r * u * sin(ang))
            if i == 0 { ctx.move(to: p) } else { ctx.addLine(to: p) }
        }
        ctx.strokePath()
    }
    // The dot with its glow.
    ctx.setFillColor(CGColor(red: 0.56, green: 0.66, blue: 1, alpha: 1))
    ctx.fillEllipse(in: CGRect(x: c.x - 8 * u, y: c.y - 8 * u, width: 16 * u, height: 16 * u))
    ctx.setFillColor(white)
    ctx.fillEllipse(in: CGRect(x: c.x - 4 * u, y: c.y - 4 * u, width: 8 * u, height: 8 * u))
    ctx.restoreGState()
}

func render(_ w: Int, _ h: Int, _ name: String, rounded: Bool, draw: (CGContext, CGFloat, CGFloat) -> Void) {
    let cs = CGColorSpace(name: CGColorSpace.sRGB)!
    let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0, space: cs,
                        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
    // y down, like the Android drawing code.
    ctx.translateBy(x: 0, y: CGFloat(h)); ctx.scaleBy(x: 1, y: -1)
    let W = CGFloat(w), H = CGFloat(h)
    let bg = CGRect(x: 0, y: 0, width: W, height: H)
    if rounded {
        let inset = bg.insetBy(dx: W * 0.04, dy: H * 0.04)
        ctx.addPath(CGPath(roundedRect: inset, cornerWidth: inset.width * 0.22, cornerHeight: inset.width * 0.22, transform: nil))
        ctx.clip()
    }
    let grad = CGGradient(colorsSpace: cs, colors: [CGColor(red: 0.33, green: 0.62, blue: 1.0, alpha: 1),
                                                    CGColor(red: 0.04, green: 0.40, blue: 0.95, alpha: 1)] as CFArray,
                          locations: [0, 1])!
    ctx.drawLinearGradient(grad, start: CGPoint(x: 0, y: 0), end: CGPoint(x: 0, y: H), options: [])
    draw(ctx, W, H)
    let img = ctx.makeImage()!
    let rep = NSBitmapImageRep(cgImage: img)
    try! rep.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: "\(dir)/\(name)"))
}

// Launcher icon: 96 dp at xhdpi.
// Full tile: launchers round the corners themselves.
render(192, 192, "icon.png", rounded: false) { ctx, W, H in
    let u = W * 0.62 / 132
    drawMark(in: ctx, x: (W - 132 * u) / 2, y: (H - 92 * u) / 2, unit: u)
}

// TV home-screen banner: 320 x 180 dp at xhdpi, the mark and the name.
render(640, 360, "banner.png", rounded: false) { ctx, W, H in
    let u = H * 0.46 / 92
    drawMark(in: ctx, x: (W - 132 * u) / 2, y: H * 0.13, unit: u)
    let font = NSFont.systemFont(ofSize: H * 0.13, weight: .semibold)
    let text = NSAttributedString(string: "Трансляция", attributes: [.font: font, .foregroundColor: NSColor.white])
    let line = CTLineCreateWithAttributedString(text)
    let tw = CTLineGetTypographicBounds(line, nil, nil, nil)
    ctx.saveGState()
    ctx.textMatrix = CGAffineTransform(scaleX: 1, y: -1)   // text upright in the flipped context
    ctx.textPosition = CGPoint(x: (W - CGFloat(tw)) / 2, y: H * 0.86)
    CTLineDraw(line, ctx)
    ctx.restoreGState()
}
