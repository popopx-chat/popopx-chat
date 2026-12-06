// Composes a macOS app icon from the square brand artwork: a superellipse (Apple's continuous
// "squircle") masked copy of the art, scaled to 83% of the canvas, over a transparent field with a
// soft drop shadow and a subtle rim light. macOS does not mask .icns artwork itself — a full-bleed
// square renders as a square tile in the Dock.
//
// usage: swift compose-macos-squircle.swift <artwork.png> <output.png> [canvasPx] [fillRatio]
import AppKit
import CoreGraphics
import Foundation

let args = CommandLine.arguments
guard args.count >= 3 else {
  FileHandle.standardError.write("usage: compose-macos-squircle.swift <artwork.png> <output.png> [canvasPx] [fillRatio]\n".data(using: .utf8)!)
  exit(2)
}
let inputURL = URL(fileURLWithPath: args[1])
let outputURL = URL(fileURLWithPath: args[2])
let canvas = args.count > 3 ? (Int(args[3]) ?? 1024) : 1024
let fillRatio = args.count > 4 ? (Double(args[4]) ?? 0.83) : 0.83

guard let srcImage = NSImage(contentsOf: inputURL),
      let cgSrc = srcImage.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
  FileHandle.standardError.write("cannot read artwork: \(inputURL.path)\n".data(using: .utf8)!)
  exit(1)
}

let side = CGFloat(canvas)
let body = side * CGFloat(fillRatio)
let originX = (side - body) / 2
let originY = (side - body) / 2

// Apple's continuous corners are near a superellipse |x|^n + |y|^n = 1 with n ≈ 5.
let n: CGFloat = 5
func squirclePath(rect: CGRect, samples: Int = 1024) -> CGPath {
  let path = CGMutablePath()
  let cx = rect.midX, cy = rect.midY
  let a = rect.width / 2, b = rect.height / 2
  for i in 0...samples {
    let t = CGFloat(i) / CGFloat(samples) * 2 * .pi
    let ct = cos(t), st = sin(t)
    let x = cx + a * copysign(pow(abs(ct), 2 / n), ct)
    let y = cy + b * copysign(pow(abs(st), 2 / n), st)
    if i == 0 { path.move(to: CGPoint(x: x, y: y)) } else { path.addLine(to: CGPoint(x: x, y: y)) }
  }
  path.closeSubpath()
  return path
}

let colorSpace = CGColorSpaceCreateDeviceRGB()
guard let ctx = CGContext(
  data: nil, width: canvas, height: canvas, bitsPerComponent: 8, bytesPerRow: 0,
  space: colorSpace, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
) else {
  FileHandle.standardError.write("cannot create bitmap context\n".data(using: .utf8)!)
  exit(1)
}

// Default CoreGraphics orientation: origin bottom-left, +y up, and draw(_:in:) then lands the
// artwork upright in the bitmap the Dock decodes. A flipped CTM here (the natural UIKit habit)
// draws the CGImage upside down — the bubble tail pointed up and the P read as a b.
let bodyRect = CGRect(x: originX, y: originY, width: body, height: body)
let path = squirclePath(rect: bodyRect)

// Drop shadow: macOS icons carry a soft ambient shadow under the body.
ctx.saveGState()
ctx.setShadow(offset: CGSize(width: 0, height: -14), blur: 28,
              color: NSColor.black.withAlphaComponent(0.35).cgColor)
ctx.addPath(path)
ctx.setFillColor(NSColor.black.cgColor)
ctx.fillPath()
ctx.restoreGState()

// The artwork itself, clipped to the squircle.
ctx.saveGState()
ctx.addPath(path)
ctx.clip()
ctx.draw(cgSrc, in: bodyRect)
ctx.restoreGState()

// Rim light: a faint highlight along the top edge of the squircle, as on polished glass.
ctx.saveGState()
ctx.addPath(path)
ctx.clip()
let rim = CGGradient(colorsSpace: colorSpace, colors: [
  NSColor.white.withAlphaComponent(0.38).cgColor,
  NSColor.white.withAlphaComponent(0.0).cgColor,
] as CFArray, locations: [0, 0.18])!
ctx.drawLinearGradient(rim, start: CGPoint(x: 0, y: originY + body),
                       end: CGPoint(x: 0, y: originY + body * 0.5), options: [])
ctx.restoreGState()

guard let cgOut = ctx.makeImage() else {
  FileHandle.standardError.write("cannot render output image\n".data(using: .utf8)!)
  exit(1)
}
let rep = NSBitmapImageRep(cgImage: cgOut)
guard let data = rep.representation(using: .png, properties: [:]) else {
  FileHandle.standardError.write("cannot encode PNG\n".data(using: .utf8)!)
  exit(1)
}
try data.write(to: outputURL)
print("wrote \(outputURL.path) (\(canvas)x\(canvas), body \(Int(body))px ≈ \(Int(fillRatio * 100))%)")
