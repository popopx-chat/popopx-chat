//
//  PopopxSyncChannel.swift
//  POPOPX (iOS)
//
//  The UDP channel the phone keeps open after Authorize — the iOS counterpart of the Kotlin
//  `PopopxSyncChannel`. Plain POSIX datagrams: the Mac answers the handshake and its roster to the
//  socket the phone linked from, so the same socket that sends `PPX-LINK` must keep receiving.
//
//  One serial queue owns the file descriptor: `open`/`close`/`send` hop onto it synchronously, and
//  `startReceiving` installs a `DispatchSourceRead` whose handler drains the socket with
//  `MSG_DONTWAIT` until `EAGAIN`. The receive callback runs on that queue, never on the main actor.
//

import Foundation
import Darwin

final class PopopxSyncChannel {
    private let queue = DispatchQueue(label: "popopx.sync.channel")
    private var fd: Int32 = -1
    private var source: DispatchSourceRead?

    /// Port this channel is bound to; 0 when closed. Read via the queue.
    var localPort: Int {
        queue.sync {
            guard fd >= 0 else { return 0 }
            var addr = sockaddr_in()
            var len = socklen_t(MemoryLayout<sockaddr_in>.size)
            let result = withUnsafeMutablePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    getsockname(fd, $0, &len)
                }
            }
            return result == 0 ? Int(UInt16(bigEndian: addr.sin_port)) : 0
        }
    }

    var isOpen: Bool { queue.sync { fd >= 0 } }

    /// Binds a fresh socket to an ephemeral port. False when the kernel refuses (no LAN permission
    /// is a send-time failure on iOS, not a bind-time one, so this only reports real socket errors).
    func open() -> Bool {
        queue.sync {
            closeLocked()
            let newFd = socket(AF_INET, SOCK_DGRAM, 0)
            guard newFd >= 0 else { return false }
            var addr = sockaddr_in()
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = 0
            addr.sin_addr.s_addr = INADDR_ANY
            let bound = withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    bind(newFd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            guard bound == 0 else {
                Darwin.close(newFd)
                return false
            }
            fd = newFd
            return true
        }
    }

    func close() {
        queue.sync { closeLocked() }
    }

    private func closeLocked() {
        source?.cancel()
        source = nil
        if fd >= 0 {
            Darwin.close(fd)
            fd = -1
        }
    }

    /// Sends one datagram to a strict dotted-quad IPv4 literal. True means the bytes left the
    /// device — UDP guarantees nothing beyond that.
    func send(host: String, port: Int, text: String) -> Bool {
        guard let payload = text.data(using: .utf8), payload.count <= PopopxSyncWire.maxDatagram else { return false }
        return queue.sync {
            guard fd >= 0 else { return false }
            var addr = sockaddr_in()
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = in_port_t(UInt16(port).bigEndian)
            guard inet_pton(AF_INET, host, &addr.sin_addr) == 1 else { return false }
            let sent = payload.withUnsafeBytes { buffer in
                withUnsafePointer(to: &addr) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        sendto(fd, buffer.baseAddress, buffer.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
            return sent == payload.count
        }
    }

    /// Installs the receive loop. The handler runs on the channel queue for every datagram.
    func startReceiving(onText: @escaping (String) -> Void) {
        queue.async { [weak self] in
            guard let self, self.fd >= 0, self.source == nil else { return }
            let fd = self.fd
            let source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: self.queue)
            source.setEventHandler { [weak self] in
                self?.drainLocked(onText: onText)
            }
            source.setCancelHandler {}
            source.resume()
            self.source = source
        }
    }

    private func drainLocked(onText: (String) -> Void) {
        guard fd >= 0 else { return }
        let bufferSize = PopopxSyncWire.maxDatagram
        let buffer = UnsafeMutableRawPointer.allocate(byteCount: bufferSize, alignment: 1)
        defer { buffer.deallocate() }
        while true {
            let count = recvfrom(fd, buffer, bufferSize, MSG_DONTWAIT, nil, nil)
            if count <= 0 { return } // EAGAIN or a dead socket; either way this tick is done.
            if let text = String(decoding: UnsafeRawBufferPointer(start: buffer, count: count), as: UTF8.self).nilIfEmpty {
                onText(text)
            }
        }
    }
}

private extension String {
    var nilIfEmpty: String? { isEmpty ? nil : self }
}
