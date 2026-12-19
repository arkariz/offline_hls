import Foundation
import Network
import XCTest

@testable import offline_hls

/// Wraps keys with a fixed XOR-free toy scheme: reversible, no Keychain.
final class FakeKeyWrapper: KeyWrapper {
  struct Broken: Error {}
  var broken = false
  func wrap(_ key: Data) throws -> Data { Data("wrapped:".utf8) + key }
  func unwrap(_ wrapped: Data) throws -> Data {
    let prefix = Data("wrapped:".utf8)
    guard !broken, wrapped.starts(with: prefix) else { throw Broken() }
    return wrapped.dropFirst(prefix.count)
  }
}

func makeTempDir() -> URL {
  let u = FileManager.default.temporaryDirectory.appendingPathComponent("offline_hls_tests_" + UUID().uuidString, isDirectory: true)
  try! FileManager.default.createDirectory(at: u, withIntermediateDirectories: true)
  return u
}

/// AES-128-CBC encrypt/decrypt in one go, for building and checking test data.
func cbc(_ data: Data, key: Data, iv: Data, encrypt: Bool) throws -> Data {
  let c = try CBCCryptor(encrypt: encrypt, key: key, iv: iv)
  return try c.update(data) + c.finish()
}

func pseudoRandomBytes(_ count: Int, seed: UInt8) -> Data {
  var x = UInt32(seed) &+ 12345
  return Data((0..<count).map { _ in
    x = x &* 1_664_525 &+ 1_013_904_223
    return UInt8(truncatingIfNeeded: x >> 16)
  })
}

/// Polls `condition` until it holds or `timeout` passes.
func waitUntil(timeout: TimeInterval = 20, _ message: String = "condition", file: StaticString = #filePath, line: UInt = #line, _ condition: () -> Bool) async {
  let deadline = Date().addingTimeInterval(timeout)
  while Date() < deadline {
    if condition() { return }
    try? await Task.sleep(nanoseconds: 20_000_000)
  }
  XCTFail("timed out waiting for \(message)", file: file, line: line)
}

/// A tiny HTTP/1.1 server on 127.0.0.1 (Network.framework), for the end-to-end tests.
final class TestHttpServer: @unchecked Sendable {
  struct Response {
    var status = 200
    var body = Data()
    var headers: [String: String] = [:]
    /// Seconds to wait before answering.
    var delay: TimeInterval = 0
  }

  private let listener: NWListener
  private let queue = DispatchQueue(label: "test.http")
  private let lock = NSLock()
  private var counts: [String: Int] = [:]
  var handler: (String) -> Response = { _ in Response(status: 404) }
  private(set) var port: UInt16 = 0

  init() throws {
    let params = NWParameters.tcp
    params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: .any)
    listener = try NWListener(using: params)
    let ready = DispatchSemaphore(value: 0)
    var p: UInt16 = 0
    listener.stateUpdateHandler = { [listener] s in
      if case .ready = s {
        p = listener.port?.rawValue ?? 0
        ready.signal()
      }
    }
    listener.newConnectionHandler = { [weak self] c in self?.serve(c) }
    listener.start(queue: queue)
    _ = ready.wait(timeout: .now() + 5)
    port = p
  }

  func stop() { listener.cancel() }

  func url(_ path: String) -> String { "http://127.0.0.1:\(port)\(path)" }

  func requests(for path: String) -> Int { lock.withLock { counts[path] ?? 0 } }

  private func serve(_ c: NWConnection) {
    c.start(queue: queue)
    read(c, Data())
  }

  private func read(_ c: NWConnection, _ buffer: Data) {
    c.receive(minimumIncompleteLength: 1, maximumLength: 16384) { [weak self] data, _, complete, error in
      guard let self = self else { return }
      var buf = buffer
      if let d = data { buf.append(d) }
      if error != nil { return c.cancel() }
      guard buf.range(of: Data("\r\n\r\n".utf8)) != nil else {
        return complete ? c.cancel() : self.read(c, buf)
      }
      let line = String(decoding: buf, as: UTF8.self).components(separatedBy: "\r\n")[0].components(separatedBy: " ")
      let path = (line.count > 1 ? line[1] : "/").components(separatedBy: "?")[0]
      self.lock.withLock { self.counts[path, default: 0] += 1 }
      let r = self.handler(path)
      var head = "HTTP/1.1 \(r.status) X\r\nContent-Length: \(r.body.count)\r\nConnection: close\r\n"
      for (k, v) in r.headers { head += "\(k): \(v)\r\n" }
      head += "\r\n"
      let send = {
        c.send(content: Data(head.utf8) + r.body, contentContext: .defaultMessage, isComplete: true, completion: .contentProcessed { _ in c.cancel() })
      }
      if r.delay > 0 { self.queue.asyncAfter(deadline: .now() + r.delay, execute: send) } else { send() }
    }
  }
}

/// GETs `url` with a plain session (no caching, no proxy).
func httpGet(_ url: String, method: String = "GET") async throws -> (Data, HTTPURLResponse) {
  let cfg = URLSessionConfiguration.ephemeral
  cfg.connectionProxyDictionary = [:]
  var req = URLRequest(url: URL(string: url)!)
  req.httpMethod = method
  let (data, resp) = try await URLSession(configuration: cfg).data(for: req)
  return (data, resp as! HTTPURLResponse)
}
