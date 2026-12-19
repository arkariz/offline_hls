import Foundation
import Network

/// Serves encrypted assets to a local HLS player over `http://127.0.0.1`. It
/// hands out the playlist, the stored encrypted segments, and the content key
/// (unwrapped in memory for each request).
///
/// Every URL carries a random 128-bit token that lives as long as the server
/// does: `/<token>/<assetKey>/index.m3u8`, `.../seg-<n>.ts`, `.../key`, where
/// `<assetKey>` is the SHA-256 of the asset id in hex (see `urlFor`). Anything
/// else is a 404. An expired asset answers 410; its files are deleted and a
/// marker stays, so it keeps answering 410 until the app removes the asset.
///
/// It listens on the loopback interface only, answers GET only, and does not
/// decode percent-escapes, so `..` and `%2e%2e` never match a route.
final class LoopbackServer: @unchecked Sendable {
  private enum Reply {
    case plain(Int, String, extra: [String])
    case body(type: String, Data, extra: [String])
    case file(URL)
  }

  private let store: AssetStore
  private let listener: NWListener
  private let queue = DispatchQueue(label: "offline_hls.loopback")
  private let token: String
  private let tokenBytes: [UInt8]
  private let lock = NSLock()
  private var stopped = false

  private(set) var port: UInt16 = 0

  var isRunning: Bool { lock.withLock { !stopped } }

  init(store: AssetStore) throws {
    self.store = store
    token = HlsCrypto.randomBytes(16).map { String(format: "%02x", $0) }.joined()
    tokenBytes = Array(token.utf8)

    let params = NWParameters.tcp
    params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: .any)
    listener = try NWListener(using: params)

    let ready = DispatchSemaphore(value: 0)
    var failure: NWError?
    var boundPort: UInt16 = 0
    listener.stateUpdateHandler = { [listener] state in
      switch state {
      case .ready:
        boundPort = listener.port?.rawValue ?? 0
        ready.signal()
      case .failed(let e):
        failure = e
        ready.signal()
      default:
        break
      }
    }
    listener.newConnectionHandler = { [weak self] c in self?.accept(c) }
    listener.start(queue: queue)
    if ready.wait(timeout: .now() + 5) == .timedOut || boundPort == 0 {
      listener.cancel()
      throw failure ?? NWError.posix(.ETIMEDOUT)
    }
    port = boundPort
  }

  /// The playlist URL of asset `id` for this server session.
  func urlFor(_ id: String) -> String {
    "http://127.0.0.1:\(port)/\(token)/\(JobStore.keyOf(id))/index.m3u8"
  }

  func stop() {
    lock.withLock { stopped = true }
    listener.cancel()
  }

  // MARK: connections

  private func accept(_ c: NWConnection) {
    // Only loopback peers.
    if case .hostPort(let host, _) = c.endpoint {
      switch host {
      case .ipv4(let a) where a == IPv4Address.loopback: break
      case .ipv6(let a) where a == IPv6Address.loopback: break
      default:
        c.cancel()
        return
      }
    }
    c.start(queue: queue)
    // A client that never finishes its request is dropped after 10 s.
    let gotRequest = LockedFlag()
    queue.asyncAfter(deadline: .now() + 10) { if !gotRequest.value { c.cancel() } }
    receive(c, buffer: Data(), gotRequest: gotRequest)
  }

  private func receive(_ c: NWConnection, buffer: Data, gotRequest: LockedFlag) {
    c.receive(minimumIncompleteLength: 1, maximumLength: 16 * 1024) { [weak self] data, _, isComplete, error in
      guard let self = self else { return c.cancel() }
      var buf = buffer
      if let d = data { buf.append(d) }
      if error != nil { return c.cancel() }
      if let end = buf.range(of: Data("\r\n\r\n".utf8)) {
        gotRequest.set()
        let head = String(decoding: buf[..<end.lowerBound], as: UTF8.self)
        let line = head.components(separatedBy: "\r\n").first ?? ""
        self.send(c, self.respond(to: line))
      } else if buf.count > 64 * 1024 || isComplete {
        gotRequest.set()
        self.send(c, .plain(400, "Bad Request", extra: []))
      } else {
        self.receive(c, buffer: buf, gotRequest: gotRequest)
      }
    }
  }

  // MARK: routing

  private static let route = try! NSRegularExpression(
    pattern: "^/([0-9a-f]{32})/([0-9a-f]{64})/(index\\.m3u8|key|seg-[0-9]{1,9}\\.ts)$")

  private func respond(to requestLine: String) -> Reply {
    let parts = requestLine.components(separatedBy: " ")
    if requestLine.count > 1024 || parts.count != 3 || !parts[2].hasPrefix("HTTP/1.") {
      return .plain(400, "Bad Request", extra: [])
    }
    if parts[0] != "GET" { return .plain(405, "Method Not Allowed", extra: ["Allow: GET"]) }
    let path = parts[1].components(separatedBy: "?")[0]
    let ns = path as NSString
    guard let m = LoopbackServer.route.firstMatch(in: path, range: NSRange(location: 0, length: ns.length)) else {
      return .plain(404, "Not Found", extra: [])
    }
    let givenToken = ns.substring(with: m.range(at: 1))
    let key = ns.substring(with: m.range(at: 2))
    let name = ns.substring(with: m.range(at: 3))
    guard constantTimeEquals(Array(givenToken.utf8), tokenBytes) else { return .plain(404, "Not Found", extra: []) }
    guard let dir = store.dir(byKey: key) else { return .plain(404, "Not Found", extra: []) }
    // Checked again after each lookup: another request may expire the asset meanwhile.
    func missing() -> Reply { store.isTombstone(dir) ? .plain(410, "Gone", extra: []) : .plain(404, "Not Found", extra: []) }
    if store.isTombstone(dir) { return .plain(410, "Gone", extra: []) }
    guard let asset = store.read(dir) else { return missing() }
    if store.isExpired(asset) {
      store.expireDir(dir)
      return .plain(410, "Gone", extra: [])
    }
    if name == "index.m3u8" {
      return .body(type: "application/vnd.apple.mpegurl", Data(playlist(asset).utf8), extra: ["Cache-Control: no-store"])
    }
    if name == "key" {
      guard let k = try? store.contentKey(asset) else { return .plain(500, "Internal Server Error", extra: []) }
      return .body(type: "application/octet-stream", k, extra: ["Cache-Control: no-store"])
    }
    let digits = name.dropFirst(4).dropLast(3)
    guard let n = Int(digits), n >= 0, n < asset.segments.count else { return missing() }
    let f = AssetStore.segmentFile(dir, n)
    if !Files.exists(f) { return missing() }
    return .file(f)
  }

  private func playlist(_ a: Asset) -> String {
    var s = "#EXTM3U\n#EXT-X-VERSION:3\n"
    s += "#EXT-X-TARGETDURATION:\(Int(ceil(a.durations.max() ?? 1)))\n"
    s += "#EXT-X-MEDIA-SEQUENCE:\(a.mediaSequence)\n"
    s += "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n"
    for (i, d) in a.durations.enumerated() {
      s += "#EXTINF:\(String(format: "%.5f", d)),\nseg-\(i).ts\n"
    }
    s += "#EXT-X-ENDLIST\n"
    return s
  }

  private func constantTimeEquals(_ a: [UInt8], _ b: [UInt8]) -> Bool {
    if a.count != b.count { return false }
    var diff: UInt8 = 0
    for i in 0..<a.count { diff |= a[i] ^ b[i] }
    return diff == 0
  }

  // MARK: responses

  private func head(_ code: Int, _ text: String, type: String?, length: Int, extra: [String]) -> Data {
    var s = "HTTP/1.1 \(code) \(text)\r\n"
    if let t = type { s += "Content-Type: \(t)\r\n" }
    for e in extra { s += e + "\r\n" }
    s += "Content-Length: \(length)\r\nConnection: close\r\n\r\n"
    return Data(s.utf8)
  }

  private func send(_ c: NWConnection, _ reply: Reply) {
    switch reply {
    case .plain(let code, let text, let extra):
      finish(c, head(code, text, type: nil, length: 0, extra: extra), body: nil)
    case .body(let type, let data, let extra):
      finish(c, head(200, "OK", type: type, length: data.count, extra: extra), body: data)
    case .file(let url):
      guard let data = try? Data(contentsOf: url, options: .mappedIfSafe) else {
        return finish(c, head(404, "Not Found", type: nil, length: 0, extra: []), body: nil)
      }
      finish(c, head(200, "OK", type: "video/mp2t", length: data.count, extra: []), body: data)
    }
  }

  private func finish(_ c: NWConnection, _ head: Data, body: Data?) {
    if let body = body, !body.isEmpty {
      c.send(content: head, contentContext: .defaultMessage, isComplete: false, completion: .contentProcessed { _ in })
      c.send(content: body, contentContext: .defaultMessage, isComplete: true, completion: .contentProcessed { _ in c.cancel() })
    } else {
      c.send(content: head, contentContext: .defaultMessage, isComplete: true, completion: .contentProcessed { _ in c.cancel() })
    }
  }
}

private final class LockedFlag: @unchecked Sendable {
  private let lock = NSLock()
  private var flag = false
  var value: Bool { lock.withLock { flag } }
  func set() { lock.withLock { flag = true } }
}
