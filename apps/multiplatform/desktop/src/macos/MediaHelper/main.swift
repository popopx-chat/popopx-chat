import AVFoundation
import Foundation
import ImageIO
import Vision

// MediaHelper is the macOS camera / QR boundary for the desktop client. Two one-shot commands:
//
//   MediaHelper capture <output.jpg>   capture one photo from the default camera, write JPEG
//   MediaHelper scan <image>           decode QR payloads from an image file via Vision
//
// Every command prints exactly one JSON line on stdout:
//   {"status":"ok", ...} | {"status":"error","message":"..."}
// Exit code is 0 on success so the caller can rely on either channel.

func emit(_ object: [String: Any]) {
  guard
    let data = try? JSONSerialization.data(withJSONObject: object, options: []),
    let newline = "\n".data(using: .utf8)
  else { return }
  FileHandle.standardOutput.write(data)
  FileHandle.standardOutput.write(newline)
}

func fail(_ message: String, code: Int32) -> Int32 {
  emit(["status": "error", "message": message])
  return code
}

func scan(_ path: String) -> Int32 {
  guard FileManager.default.fileExists(atPath: path) else {
    return fail("image-not-found", code: 2)
  }
  let request = VNDetectBarcodesRequest()
  request.symbologies = [.qr]
  let handler = VNImageRequestHandler(url: URL(fileURLWithPath: path), options: [:])
  do {
    try handler.perform([request])
  } catch {
    return fail("vision-failed: \(error)", code: 3)
  }
  let payloads = (request.results ?? []).compactMap { $0.payloadStringValue }.filter { !$0.isEmpty }
  emit(["status": "ok", "payloads": payloads])
  return 0
}

final class PhotoDelegate: NSObject, AVCapturePhotoCaptureDelegate {
  let done = DispatchSemaphore(value: 0)
  let outputPath: String
  var exitCode: Int32 = 1

  init(outputPath: String) {
    self.outputPath = outputPath
  }

  func photoOutput(
    _ output: AVCapturePhotoOutput,
    didFinishProcessingPhoto photo: AVCapturePhoto,
    error: Error?
  ) {
    defer { done.signal() }
    if let error = error {
      emit(["status": "error", "message": "capture-failed: \(error)"])
      return
    }
    guard let data = photo.fileDataRepresentation() else {
      emit(["status": "error", "message": "no-photo-data"])
      return
    }
    do {
      try data.write(to: URL(fileURLWithPath: outputPath))
      emit(["status": "ok", "path": outputPath])
      exitCode = 0
    } catch {
      emit(["status": "error", "message": "write-failed: \(error)"])
    }
  }
}

func capture(_ path: String) -> Int32 {
  var granted = AVCaptureDevice.authorizationStatus(for: .video) == .authorized
  if !granted && AVCaptureDevice.authorizationStatus(for: .video) == .notDetermined {
    let asked = DispatchSemaphore(value: 0)
    AVCaptureDevice.requestAccess(for: .video) { ok in
      granted = ok
      asked.signal()
    }
    _ = asked.wait(timeout: .now() + 60)
  }
  guard granted else {
    return fail("camera-permission-denied", code: 4)
  }
  guard let device = AVCaptureDevice.default(for: .video) else {
    return fail("camera-not-available", code: 5)
  }
  let session = AVCaptureSession()
  session.sessionPreset = .photo
  guard
    let input = try? AVCaptureDeviceInput(device: device),
    session.canAddInput(input)
  else {
    return fail("camera-input-failed", code: 6)
  }
  session.addInput(input)
  let output = AVCapturePhotoOutput()
  guard session.canAddOutput(output) else {
    return fail("camera-output-failed", code: 7)
  }
  session.addOutput(output)
  let delegate = PhotoDelegate(outputPath: path)
  session.startRunning()
  // Give the sensor a moment to deliver its first exposure; capturePhoto on a cold session can
  // return a black frame on some Macs.
  Thread.sleep(forTimeInterval: 0.8)
  output.capturePhoto(with: AVCapturePhotoSettings(), delegate: delegate)
  let outcome = delegate.done.wait(timeout: .now() + 15)
  session.stopRunning()
  if outcome == .timedOut {
    return fail("capture-timeout", code: 8)
  }
  return delegate.exitCode
}

let arguments = CommandLine.arguments
guard arguments.count >= 3 else {
  _ = fail("usage: MediaHelper capture <out.jpg> | scan <image>", code: 64)
  exit(64)
}
switch arguments[1] {
case "capture":
  exit(capture(arguments[2]))
case "scan":
  exit(scan(arguments[2]))
default:
  exit(fail("unknown-command: \(arguments[1])", code: 64))
}
