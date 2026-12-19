import XCTest

@testable import offline_hls

/// A small AES-128 HLS stream: `count` segments of random-looking bytes, encrypted with a per-stream key.
final class TestStream {
  let plain: [Data]
  let key: Data
  let mediaSequence: Int64
  let encrypted: [Data]

  init(count: Int, seed: UInt8, mediaSequence: Int64 = 10) {
    self.mediaSequence = mediaSequence
    let key = pseudoRandomBytes(16, seed: seed &+ 100)
    self.key = key
    let plain = (0..<count).map { pseudoRandomBytes(3_000 + $0 * 777, seed: seed &+ UInt8($0)) }
    self.plain = plain
    encrypted = plain.enumerated().map {
      try! cbc($0.element, key: key, iv: HlsCrypto.iv(forSequence: mediaSequence + Int64($0.offset)), encrypt: true)
    }
  }

  var master: String {
    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100000\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nhigh.m3u8\n"
  }

  var media: String {
    var s = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:\(mediaSequence)\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n"
    for i in plain.indices { s += "#EXTINF:2.0,\nseg\(i).ts\n" }
    return s + "#EXT-X-ENDLIST\n"
  }

  /// Answers `path` (relative to the stream), or nil when it is not part of this stream.
  func respond(_ path: String) -> TestHttpServer.Response? {
    switch path {
    case "master.m3u8": return .init(body: Data(master.utf8))
    case "high.m3u8": return .init(body: Data(media.utf8))
    case "key.bin": return .init(body: key)
    default:
      if path.hasPrefix("seg"), path.hasSuffix(".ts"), let i = Int(path.dropFirst(3).dropLast(3)), i < encrypted.count {
        return .init(body: encrypted[i], headers: ["Content-Type": "video/mp2t"])
      }
      return nil
    }
  }
}

final class DownloadEngineTests: XCTestCase {
  private var root: URL!
  private var http: TestHttpServer!
  private var streams: [String: TestStream] = [:]
  private var failing = Set<String>()
  private var overrides: [String: TestHttpServer.Response] = [:]
  private let lock = NSLock()
  private let wrapper = FakeKeyWrapper()
  private var store: JobStore!
  private var assets: AssetStore!
  private var engine: DownloadEngine!
  private var statuses: [HlsJobStatus] = []

  override func setUp() async throws {
    root = makeTempDir()
    http = try TestHttpServer()
    http.handler = { [unowned self] path in
      self.lock.withLock {
        if self.failing.contains(path) { return .init(status: 403, delay: 0.3) }
        if let o = self.overrides[path] { return o }
        for (prefix, stream) in self.streams where path.hasPrefix(prefix + "/") {
          if let r = stream.respond(String(path.dropFirst(prefix.count + 1))) { return r }
        }
        return .init(status: 404)
      }
    }
    boot()
  }

  override func tearDown() async throws {
    shutdown()
    http.stop()
    try? FileManager.default.removeItem(at: root)
  }

  /// A fresh store and engine over the same directories: what a relaunched process has.
  private func boot() {
    store = JobStore(
      root: root.appendingPathComponent("jobs"), existingBytes: { _ in 0 },
      outputDir: { [unowned self] key in self.root.appendingPathComponent("assets").appendingPathComponent(key, isDirectory: true) },
      sink: { [unowned self] s in self.lock.withLock { self.statuses.append(s) } })
    assets = AssetStore(root: root.appendingPathComponent("assets"), wrapper: wrapper)
    var cfg = EngineConfig(
      rules: HttpRules(allowLocalHttp: true),
      makeSession: { d in URLSession(configuration: .default, delegate: d, delegateQueue: nil) })
    cfg.backoff = [0.02, 0.02, 0.02]
    cfg.retryBase = 0.05
    cfg.reserveBytes = 0
    engine = DownloadEngine(store: store, assets: assets, config: cfg)
  }

  private func shutdown() { engine.session.invalidateAndCancel() }

  private func setFailing(_ paths: Set<String>) { lock.withLock { failing = paths } }

  private func start(_ id: String, url: String, expiresInMs: Int64? = nil) throws {
    let spec = JobSpec(id: id, url: url, headers: [:], outputPath: assets.dir(id).path, kind: .encryptedHls, expiresInMs: expiresInMs)
    try store.begin(spec, phase: .queued)
    engine.kick(id: id)
  }

  private func phase(_ id: String) -> HlsJobPhase? { store.statusOf(id)?.phase }

  private func phases(_ id: String) -> [HlsJobPhase] { lock.withLock { statuses.filter { $0.id == id }.map(\.phase) } }

  /// Serves the finished asset through the loopback server and returns each decrypted segment.
  private func playBack(_ id: String) async throws -> [Data] {
    let server = try LoopbackServer(store: assets)
    defer { server.stop() }
    let url = server.urlFor(id)
    let base = String(url.dropLast("index.m3u8".count))
    let (key, _) = try await httpGet(base + "key")
    let (pl, _) = try await httpGet(url)
    let seq = String(decoding: pl, as: UTF8.self).components(separatedBy: "\n")
      .first { $0.hasPrefix("#EXT-X-MEDIA-SEQUENCE:") }!.components(separatedBy: ":")[1]
    var out: [Data] = []
    var i = 0
    while true {
      let (seg, r) = try await httpGet(base + "seg-\(i).ts")
      if r.statusCode != 200 { break }
      out.append(try cbc(seg, key: key, iv: HlsCrypto.iv(forSequence: Int64(seq)! + Int64(i)), encrypt: false))
      i += 1
    }
    return out
  }

  func testEndToEndDownloadMasterAes128ToReadyAsset() async throws {
    let s = TestStream(count: 6, seed: 1)
    streams["/a"] = s
    try start("ep1", url: http.url("/a/master.m3u8"), expiresInMs: 60_000)
    await waitUntil("done") { phase("ep1") == .done }

    let st = store.statusOf("ep1")!
    XCTAssertEqual(st.outputPath, assets.dir("ep1").path)
    XCTAssertEqual(st.receivedBytes, s.plain.reduce(0) { $0 + Int64($1.count) })
    XCTAssertFalse(st.totalIsEstimate)
    XCTAssertEqual(assets.state("ep1"), .ready)
    let asset = assets.get("ep1")!
    XCTAssertEqual(asset.mediaSequence, 10)
    XCTAssertEqual(asset.expiresAt, asset.createdAt + 60_000)
    XCTAssertEqual(asset.durations, Array(repeating: 2.0, count: 6))
    XCTAssertEqual(Set(phases("ep1")), [.queued, .downloading, .muxing, .done])
    XCTAssertEqual(phases("ep1").last, .done)

    // The highest bandwidth variant only; the key and every segment once.
    XCTAssertEqual(http.requests(for: "/a/low.m3u8"), 0)
    XCTAssertEqual(http.requests(for: "/a/key.bin"), 1)
    for i in 0..<6 { XCTAssertEqual(http.requests(for: "/a/seg\(i).ts"), 1) }

    // Only the status record is left of the job; the asset holds no plaintext.
    XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: store.dir("ep1").path), ["status.json"])
    for i in 0..<6 {
      let stored = try Data(contentsOf: AssetStore.segmentFile(assets.dir("ep1"), i))
      XCTAssertNil(stored.range(of: s.plain[i].prefix(32)))
    }

    // Played through the loopback server, the segments decrypt to the source bytes.
    let played = try await playBack("ep1")
    XCTAssertEqual(played, s.plain)
  }

  func testResumeAfterInterruptionDoesNotRefetchFinishedSegments() async throws {
    let s = TestStream(count: 6, seed: 2)
    streams["/a"] = s
    setFailing(["/a/seg3.ts"])
    try start("ep2", url: http.url("/a/high.m3u8"))
    await waitUntil("failed") { phase("ep2") == .failed }
    XCTAssertEqual(store.statusOf("ep2")?.errorCode, "url_expired")
    shutdown()

    // What the first process had finished: committed segments and downloads waiting to be committed.
    let waiting = Set(Files.contents(store.dir("ep2")).compactMap { SegmentTaskInfo.parseStaged($0.lastPathComponent)?.index })
    let committed = Set(try EncryptedHlsOutput(assetDir: assets.dir("ep2"), wrapper: wrapper).committed.keys)
    let finished = committed.union(waiting)
    XCTAssertFalse(finished.contains(3))

    // A new process (new store, new engine over the same files) continues the same job.
    setFailing([])
    boot()
    XCTAssertEqual(phase("ep2"), .failed)
    store.resume("ep2", phase: .queued)
    engine.kick(id: "ep2")
    await waitUntil("done") { phase("ep2") == .done }

    for i in finished { XCTAssertEqual(http.requests(for: "/a/seg\(i).ts"), 1, "segment \(i) was fetched again") }
    XCTAssertGreaterThanOrEqual(http.requests(for: "/a/seg3.ts"), 2)
    XCTAssertEqual(http.requests(for: "/a/high.m3u8"), 1, "the stored plan is reused")
    let played = try await playBack("ep2")
    XCTAssertEqual(played, s.plain)
  }

  /// iOS changes the data container's path on app updates; nothing may be written to the old one.
  func testJobContinuesAfterTheDataContainerMoves() async throws {
    let s = TestStream(count: 6, seed: 5)
    streams["/m"] = s
    setFailing(["/m/seg4.ts"])
    try start("moved", url: http.url("/m/high.m3u8"))
    await waitUntil("failed") { phase("moved") == .failed }
    shutdown()

    let oldRoot = root!
    let newRoot = makeTempDir().appendingPathComponent("container", isDirectory: true)
    try FileManager.default.moveItem(at: oldRoot, to: newRoot)
    root = newRoot
    setFailing([])
    boot()
    store.resume("moved", phase: .queued)
    engine.kick(id: "moved")
    await waitUntil("done") { phase("moved") == .done }

    XCTAssertEqual(store.statusOf("moved")?.outputPath, assets.dir("moved").path)
    XCTAssertTrue(assets.dir("moved").path.hasPrefix(newRoot.path))
    XCTAssertFalse(FileManager.default.fileExists(atPath: oldRoot.path), "files were written to the old container")
    let played = try await playBack("moved")
    XCTAssertEqual(played, s.plain)
    // A new process reading the stored status sees the current path too.
    boot()
    XCTAssertEqual(store.listStatuses().first { $0.id == "moved" }?.outputPath, assets.dir("moved").path)
  }

  func testResumeWithNewUrlKeepsSegmentsOfTheSameStreamAndRestartsForAnotherOne() async throws {
    let s = TestStream(count: 4, seed: 3)
    streams["/a"] = s
    streams["/b"] = s
    setFailing(["/a/seg3.ts"])
    try start("ep3", url: http.url("/a/high.m3u8"))
    await waitUntil("failed") { phase("ep3") == .failed }
    shutdown()
    let kept = Set(try EncryptedHlsOutput(assetDir: assets.dir("ep3"), wrapper: wrapper).committed.keys)
    XCTAssertFalse(kept.isEmpty, "the test needs at least one finished segment")
    setFailing([])
    boot()
    store.resume("ep3", phase: .queued, newUrl: http.url("/b/high.m3u8?sig=2"))
    engine.kick(id: "ep3")
    await waitUntil("done") { phase("ep3") == .done }
    // Same rendition: finished segments are not downloaded again (one of them is fetched once to compare).
    XCTAssertEqual(kept.filter { http.requests(for: "/b/seg\($0).ts") > 0 }.count, 1)
    let played3 = try await playBack("ep3")
    XCTAssertEqual(played3, s.plain)

    // Another rendition behind the new URL: nothing is mixed, everything is fetched again.
    let other = TestStream(count: 4, seed: 4)
    streams["/c"] = s
    streams["/d"] = other
    setFailing(["/c/seg3.ts"])
    try start("ep4", url: http.url("/c/high.m3u8"))
    await waitUntil("failed") { phase("ep4") == .failed }
    shutdown()
    setFailing([])
    boot()
    store.resume("ep4", phase: .queued, newUrl: http.url("/d/high.m3u8"))
    engine.kick(id: "ep4")
    await waitUntil("done") { phase("ep4") == .done }
    // Every segment once, plus the one that was fetched to find out that this is another stream.
    let counts = (0..<4).map { http.requests(for: "/d/seg\($0).ts") }
    XCTAssertTrue(counts.allSatisfy { $0 >= 1 }, "\(counts)")
    XCTAssertEqual(counts.reduce(0, +), 5, "\(counts)")
    let played4 = try await playBack("ep4")
    XCTAssertEqual(played4, other.plain)
  }

  func testSampleAesAndFmp4FailAsUnsupportedProtocol() async throws {
    overrides["/x/sample.m3u8"] = .init(body: Data("#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST\n".utf8))
    overrides["/x/fmp4.m3u8"] = .init(body: Data("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2,\na.m4s\n#EXT-X-ENDLIST\n".utf8))
    try start("sample", url: http.url("/x/sample.m3u8"))
    try start("fmp4", url: http.url("/x/fmp4.m3u8"))
    await waitUntil("both failed") { phase("sample") == .failed && phase("fmp4") == .failed }
    XCTAssertEqual(store.statusOf("sample")?.errorCode, "unsupported_protocol")
    XCTAssertEqual(store.statusOf("fmp4")?.errorCode, "unsupported_protocol")
  }

  func testHtmlWhereASegmentShouldBeFailsAsUnexpectedContent() async throws {
    let s = TestStream(count: 2, seed: 5)
    streams["/a"] = s
    overrides["/a/seg1.ts"] = .init(body: Data("<html>login</html>".utf8), headers: ["Content-Type": "text/html"])
    try start("html", url: http.url("/a/high.m3u8"))
    await waitUntil("failed") { phase("html") == .failed }
    XCTAssertEqual(store.statusOf("html")?.errorCode, "unexpected_content")
  }

  func testBrokenAndFailingAnswersAreRetriedAndNothingBrokenIsKept() async throws {
    let s = TestStream(count: 2, seed: 6)
    var calls = 0
    http.handler = { [unowned self] path in
      self.lock.withLock {
        if path == "/a/seg0.ts" {
          calls += 1
          // First a body that is not a whole number of cipher blocks, then a 503, then the real one.
          if calls == 1 { return .init(body: Data(s.encrypted[0].prefix(17))) }
          if calls == 2 { return .init(status: 503) }
        }
        return s.respond(String(path.dropFirst(3))) ?? .init(status: 404)
      }
    }
    try start("retry", url: http.url("/a/high.m3u8"))
    await waitUntil("done") { phase("retry") == .done }
    XCTAssertGreaterThanOrEqual(http.requests(for: "/a/seg0.ts"), 3)
    let played = try await playBack("retry")
    XCTAssertEqual(played, s.plain)
  }

  func testNoNetworkLeavesTheJobWaiting() async throws {
    shutdown()
    var cfg = EngineConfig(
      rules: HttpRules(allowLocalHttp: true),
      makeSession: { d in URLSession(configuration: .default, delegate: d, delegateQueue: nil) })
    cfg.network = { false }
    engine = DownloadEngine(store: store, assets: assets, config: cfg)
    streams["/a"] = TestStream(count: 2, seed: 7)
    let spec = JobSpec(
      id: "wait", url: http.url("/a/high.m3u8"), headers: [:], outputPath: assets.dir("wait").path, kind: .encryptedHls,
      expiresInMs: nil)
    try store.begin(spec, phase: .waitingNetwork)
    engine.kick(id: "wait")
    try await Task.sleep(nanoseconds: 300_000_000)
    XCTAssertEqual(phase("wait"), .waitingNetwork)
    XCTAssertEqual(http.requests(for: "/a/high.m3u8"), 0)
    XCTAssertEqual(store.refreshIdle(.queued), 1)
    XCTAssertEqual(phase("wait"), .queued)
  }

  /// Network lost while segments are in flight: the job shows waitingNetwork, keeps its tasks,
  /// and goes back to downloading and finishes when the network returns.
  func testRunningJobShowsWaitingNetworkWhileOffline() async throws {
    shutdown()
    let online = LockedBool(true)
    var cfg = EngineConfig(
      rules: HttpRules(allowLocalHttp: true),
      makeSession: { d in URLSession(configuration: .default, delegate: d, delegateQueue: nil) })
    cfg.network = { online.value }
    cfg.reserveBytes = 0
    engine = DownloadEngine(store: store, assets: assets, config: cfg)
    let s = TestStream(count: 4, seed: 11)
    streams["/n"] = s
    lock.withLock { overrides["/n/seg3.ts"] = .init(body: s.encrypted[3], headers: ["Content-Type": "video/mp2t"], delay: 2.0) }
    try start("net", url: http.url("/n/high.m3u8"))
    await waitUntil("downloading") { phase("net") == .downloading }

    online.value = false
    await engine.networkChanged()
    XCTAssertEqual(phase("net"), .waitingNetwork)
    XCTAssertEqual(store.refreshIdle(.waitingNetwork), 0, "already waiting")
    await engine.networkChanged()  // repeated: no new status
    XCTAssertEqual(phases("net").filter { $0 == .waitingNetwork }.count, 1)

    online.value = true
    await engine.networkChanged()
    XCTAssertEqual(phase("net"), .downloading)
    await waitUntil("done") { phase("net") == .done }
    XCTAssertEqual(http.requests(for: "/n/seg3.ts"), 1, "the task was kept, not restarted")
    let played = try await playBack("net")
    XCTAssertEqual(played, s.plain)
  }
}

final class LockedBool: @unchecked Sendable {
  private let lock = NSLock()
  private var v: Bool
  init(_ v: Bool) { self.v = v }
  var value: Bool {
    get { lock.withLock { v } }
    set { lock.withLock { v = newValue } }
  }
}
