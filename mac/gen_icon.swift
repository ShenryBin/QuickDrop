import AppKit
import Foundation

/// 渲染 QuickDrop macOS 标准规范圆角方图标（低饱和深石墨渐变 + 极简双向微动箭头）
func renderIcon(size: Int) -> Data {
    let s = CGFloat(size)
    let rep = NSBitmapImageRep(
        bitmapDataPlanes: nil,
        pixelsWide: size,
        pixelsHigh: size,
        bitsPerSample: 8,
        samplesPerPixel: 4,
        hasAlpha: true,
        isPlanar: false,
        colorSpaceName: .deviceRGB,
        bytesPerRow: 0,
        bitsPerPixel: 0
    )!
    rep.size = NSSize(width: s, height: s)

    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
    guard let ctx = NSGraphicsContext.current?.cgContext else { fatalError() }

    ctx.setAllowsAntialiasing(true)
    ctx.setShouldAntialias(true)

    // Apple macOS 图标网格规范：外留 ~9.8% 边距，圆角半径约为图标主体边长的 22.37%
    let inset = s * 0.098
    let bodyRect = CGRect(x: inset, y: inset, width: s - inset * 2, height: s - inset * 2)
    let corner = bodyRect.width * 0.224
    let bodyPath = CGPath(roundedRect: bodyRect, cornerWidth: corner, cornerHeight: corner, transform: nil)

    // 柔和投影
    ctx.saveGState()
    ctx.setShadow(offset: CGSize(width: 0, height: -s * 0.018), blur: s * 0.04, color: NSColor(white: 0, alpha: 0.28).cgColor)
    ctx.addPath(bodyPath)
    ctx.setFillColor(NSColor(red: 0.11, green: 0.115, blue: 0.13, alpha: 1.0).cgColor)
    ctx.fillPath()
    ctx.restoreGState()

    // 深石墨竖向渐变背景
    ctx.saveGState()
    ctx.addPath(bodyPath)
    ctx.clip()
    let colors = [
        NSColor(red: 0.185, green: 0.192, blue: 0.215, alpha: 1.0).cgColor,
        NSColor(red: 0.095, green: 0.100, blue: 0.115, alpha: 1.0).cgColor
    ] as CFArray
    let grad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: colors, locations: [0.0, 1.0])!
    ctx.drawLinearGradient(grad, start: CGPoint(x: s / 2, y: bodyRect.maxY), end: CGPoint(x: s / 2, y: bodyRect.minY), options: [])

    // 顶部微弱玻璃高光
    let glowColors = [
        NSColor(white: 1.0, alpha: 0.10).cgColor,
        NSColor(white: 1.0, alpha: 0.0).cgColor
    ] as CFArray
    let glowGrad = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(), colors: glowColors, locations: [0.0, 1.0])!
    ctx.drawRadialGradient(
        glowGrad,
        startCenter: CGPoint(x: s * 0.5, y: bodyRect.maxY * 0.92),
        startRadius: 0,
        endCenter: CGPoint(x: s * 0.5, y: bodyRect.maxY * 0.8),
        endRadius: bodyRect.width * 0.72,
        options: []
    )
    ctx.restoreGState()

    // 极细内描边提升精致度
    ctx.saveGState()
    let borderRect = bodyRect.insetBy(dx: max(0.5, s * 0.004), dy: max(0.5, s * 0.004))
    let borderPath = CGPath(roundedRect: borderRect, cornerWidth: corner * 0.98, cornerHeight: corner * 0.98, transform: nil)
    ctx.addPath(borderPath)
    ctx.setStrokeColor(NSColor(white: 1.0, alpha: 0.12).cgColor)
    ctx.setLineWidth(max(1.0, s * 0.008))
    ctx.strokePath()
    ctx.restoreGState()

    // 绘制极简双向圆润箭头（左向上纯白，右向下柔和松石绿）
    let strokeW = s * 0.068
    ctx.setLineCap(.round)
    ctx.setLineJoin(.round)
    ctx.setLineWidth(strokeW)

    // 左侧向上箭头（发出）
    let lx = s * 0.375
    let lBot = s * 0.33
    let lTop = s * 0.67
    let wing = s * 0.115
    ctx.setStrokeColor(NSColor(white: 0.97, alpha: 1.0).cgColor)
    ctx.beginPath()
    ctx.move(to: CGPoint(x: lx, y: lBot))
    ctx.addLine(to: CGPoint(x: lx, y: lTop))
    ctx.move(to: CGPoint(x: lx - wing, y: lTop - wing))
    ctx.addLine(to: CGPoint(x: lx, y: lTop))
    ctx.addLine(to: CGPoint(x: lx + wing, y: lTop - wing))
    ctx.strokePath()

    // 右侧向下箭头（收到，克制的低饱和松石绿）
    let rx = s * 0.625
    let rTop = s * 0.67
    let rBot = s * 0.33
    ctx.setStrokeColor(NSColor(red: 0.24, green: 0.80, blue: 0.62, alpha: 1.0).cgColor)
    ctx.beginPath()
    ctx.move(to: CGPoint(x: rx, y: rTop))
    ctx.addLine(to: CGPoint(x: rx, y: rBot))
    ctx.move(to: CGPoint(x: rx - wing, y: rBot + wing))
    ctx.addLine(to: CGPoint(x: rx, y: rBot))
    ctx.addLine(to: CGPoint(x: rx + wing, y: rBot + wing))
    ctx.strokePath()

    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

let outDir = CommandLine.arguments[1]
let fm = FileManager.default
try fm.createDirectory(atPath: outDir, withIntermediateDirectories: true)

let specs: [(String, Int)] = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024),
]

for (name, px) in specs {
    let data = renderIcon(size: px)
    try data.write(to: URL(fileURLWithPath: outDir).appendingPathComponent(name))
}
print("Iconset generated at \(outDir)")
