import XCTest

@testable import offline_hls

final class LoopbackServerTests: XCTestCase {
  private var root: URL!
  private var now: Int64 = 1_000
  private var store: AssetStore!
  private var server: LoopbackServer!
  private let wrapper = FakeKeyWrapper()
  private let contentKey = pseudoRandomBytes(16, seed: 7)
  private var segments: [Data] = []

  override func setUp() async throws {
    root = makeTempDir()
    store = AssetStore(root: root, wrapper: wrapper, clock: { [unowned self] in self.now })
    segments = [pseudoRandomBytes(4_000, seed: 1), pseudoRandomBytes(1_234, seed: 2)]
    try makeAsset("movie", expiresAt: nil)
    server = try LoopbackServer(store: store)
  }

  override func tearDown() async throws {
    server.stop()
    try? FileManager.default.removeItem(at: root)
  }

  private func makeAsset(_ id: String, expiresAt: Int64?) throws {
    let dir = store.dir(id)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    var sizes: [Asset.Segment] = []
    for (i, plain) in segments.enumerated() {
      let enc = try cbc(plain, key: contentKey, iv: HlsCrypto.iv(forSequence: 40 + Int64(i)), encrypt: true)
      try enc.write(to: AssetStore.segmentFile(dir, i))
      sizes.append(Asset.Segment(duration: 2.0 + Double(i), size: Int64(enc.count)))
    }
    let a = Asset(id: id, wrappedKey: try wrapper.wrap(contentKey), createdAt: 1, expiresAt: expiresAt, mediaSequence: 40, segments: sizes)
    try JSONEncoder().encode(a).write(to: dir.appendingPathComponent("asset.json"))
  }

  private func base(_ id: String = "movie") -> String {
    String(server.urlFor(id).dropLast("index.m3u8".count))
  }

  func testListensOnLoopbackWithARandomToken() {
    let url = URL(string: server.urlFor("movie"))!
    XCTAssertEqual(url.host, "127.0.0.1")
    XCTAssertGreaterThan(url.port ?? 0, 0)
    let parts = url.pathComponents  // "/", token, key, index.m3u8
    XCTAssertEqual(parts[1].count, 32)
    XCTAssertEqual(parts[2], JobStore.keyOf("movie"))
    XCTAssertEqual(parts[3], "index.m3u8")
  }

  func testPlaylistKeyAndSegments() async throws {
    let (pl, r) = try await httpGet(server.urlFor("movie"))
    XCTAssertEqual(r.statusCode, 200)
    XCTAssertEqual(r.value(forHTTPHeaderField: "Content-Type"), "application/vnd.apple.mpegurl")
    let text = String(decoding: pl, as: UTF8.self)
    XCTAssertTrue(text.contains("#EXT-X-MEDIA-SEQUENCE:40\n"))
    XCTAssertTrue(text.contains("#EXT-X-TARGETDURATION:3\n"))
    XCTAssertTrue(text.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n"))
    XCTAssertTrue(text.contains("#EXTINF:2.00000,\nseg-0.ts\n"))
    XCTAssertTrue(text.contains("#EXTINF:3.00000,\nseg-1.ts\n"))
    XCTAssertTrue(text.hasSuffix("#EXT-X-ENDLIST\n"))

    let (key, kr) = try await httpGet(base() + "key")
    XCTAssertEqual(kr.statusCode, 200)
    XCTAssertEqual(key, contentKey)
    XCTAssertEqual(kr.value(forHTTPHeaderField: "Cache-Control"), "no-store")

    for (i, plain) in segments.enumerated() {
      let (seg, sr) = try await httpGet(base() + "seg-\(i).ts")
      XCTAssertEqual(sr.statusCode, 200)
      XCTAssertEqual(try cbc(seg, key: key, iv: HlsCrypto.iv(forSequence: 40 + Int64(i)), encrypt: false), plain)
    }
    let (_, missing) = try await httpGet(base() + "seg-2.ts")
    XCTAssertEqual(missing.statusCode, 404)
  }

  func testWrongTokenUnknownAssetAndOtherPathsAre404() async throws {
    let good = server.urlFor("movie")
    let token = URL(string: good)!.pathComponents[1]
    let wrong = good.replacingOccurrences(of: token, with: String(repeating: "0", count: 32))
    for url in [
      wrong,
      server.urlFor("nobody"),
      base() + "other.txt",
      base() + "../index.m3u8",
      "http://127.0.0.1:\(server.port)/",
      "http://127.0.0.1:\(server.port)/\(token)/zz/index.m3u8",
    ] {
      let (_, r) = try await httpGet(url)
      XCTAssertEqual(r.statusCode, 404, url)
    }
  }

  func testOnlyGetIsAllowed() async throws {
    for m in ["POST", "PUT", "DELETE"] {
      let (_, r) = try await httpGet(server.urlFor("movie"), method: m)
      XCTAssertEqual(r.statusCode, 405, m)
      XCTAssertEqual(r.value(forHTTPHeaderField: "Allow"), "GET")
    }
  }

  func testExpiredAssetAnswers410TwiceAndLeavesOnlyTheMarker() async throws {
    try makeAsset("old", expiresAt: 2_000)
    let url = server.urlFor("old")
    let (_, ok) = try await httpGet(url)
    XCTAssertEqual(ok.statusCode, 200)
    now = 2_000
    let (_, first) = try await httpGet(url)
    XCTAssertEqual(first.statusCode, 410)
    XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: store.dir("old").path), ["expired"])
    let (_, second) = try await httpGet(url)
    XCTAssertEqual(second.statusCode, 410)
    let (_, seg) = try await httpGet(String(url.dropLast("index.m3u8".count)) + "seg-0.ts")
    XCTAssertEqual(seg.statusCode, 410)
    let (_, key) = try await httpGet(String(url.dropLast("index.m3u8".count)) + "key")
    XCTAssertEqual(key.statusCode, 410)
  }

  func testTombstoneAnswers410UntilTheAssetIsRemoved() async throws {
    store.expire("movie")
    let (_, r) = try await httpGet(server.urlFor("movie"))
    XCTAssertEqual(r.statusCode, 410)
    store.remove("movie")
    let (_, gone) = try await httpGet(server.urlFor("movie"))
    XCTAssertEqual(gone.statusCode, 404)
  }

  func testRemovedAssetAnswers404() async throws {
    store.remove("movie")
    let (_, r) = try await httpGet(server.urlFor("movie"))
    XCTAssertEqual(r.statusCode, 404)
  }

  func testStoppedServerForgetsTheToken() async throws {
    let url = server.urlFor("movie")
    server.stop()
    XCTAssertFalse(server.isRunning)
    do {
      _ = try await httpGet(url)
      XCTFail("expected a connection error")
    } catch {}
    // A new server has another token.
    let next = try LoopbackServer(store: store)
    defer { next.stop() }
    XCTAssertNotEqual(next.urlFor("movie"), url)
  }
}
