import Foundation

/// Knobs of the engine; tests replace them (a default `URLSession`, no backoff, a fake network).
struct EngineConfig {
  var rules: HttpRules
  /// Pauses between the attempts at one request or segment; the length is the number of retries.
  var backoff: [TimeInterval] = [1, 3, 9]
  /// Delay before the whole job is tried again after the retries are spent (doubles each time).
  var retryBase: TimeInterval = 10
  /// How often a job is tried before it fails with `network`.
  var maxRuns = 5
  var reserveBytes: Int64 = 50 * 1024 * 1024
  /// Whether a suitable network is available.
  var network: () -> Bool = { true }
  var usableSpace: (URL) -> Int64 = Files.usableSpace
  var clockMs: () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
  /// Creates the session for the segment downloads (a background session in the app).
  var makeSession: (URLSessionDownloadDelegate) -> URLSession
}

/// One downloadable segment of a stored plan.
struct PlanSegment: Codable, Equatable {
  var uri: String
  var duration: Double
  var offset: Int64?
  var length: Int64?
  var keyUri: String?
  /// Explicit source IV as hex, when the playlist gave one.
  var iv: String?
  var sequence: Int64

  var ivData: Data? {
    guard let hex = iv else { return nil }
    var out = Data()
    var i = hex.startIndex
    while i < hex.endIndex {
      let j = hex.index(i, offsetBy: 2)
      out.append(UInt8(hex[i..<j], radix: 16) ?? 0)
      i = j
    }
    return out
  }
}

/// The media playlist of a job, stored in the job directory so a relaunched
/// process can reattach to running background downloads without fetching it again.
struct Plan: Codable, Equatable {
  var urlHash: String
  /// Names the downloads of this plan; downloads of an older plan are cancelled and their files dropped.
  var runId: String
  var mediaSequence: Int64
  var segments: [PlanSegment]

  var totalDuration: Double { segments.reduce(0) { $0 + $1.duration } }
}

/// Runs encrypted-HLS jobs. One download task per remaining segment goes to a
/// `URLSession` (a background session in the app, so the system keeps
/// downloading when the app is suspended or killed and relaunches it to
/// deliver the results). Finished segments arrive in any order; each is
/// re-encrypted and journalled on its own, so a new process continues with the
/// segments that are not committed yet.
///
/// The job state lives in the `JobStore` (status, spec) and on disk (plan,
/// progress); this actor only holds what a running process needs.
actor DownloadEngine {
  private final class Run {
    let key: String
    let id: String
    let gen: Int64
    let spec: JobSpec
    let assetDir: URL
    let jobDir: URL
    var output: EncryptedHlsOutput!
    var plan: Plan!
    var originHost = ""
    var ready = false
    var keys: [String: Data] = [:]
    var failures: [Int: Int] = [:]
    var waitingRetry: Set<Int> = []
    var received: Int64 = 0
    var estimate: Int64?
    var lastEmit: Int64 = 0
    var lastPersist: Int64 = 0
    /// No network: the session's tasks wait for connectivity, the status shows waitingNetwork.
    var offline = false
    var activePhase: HlsJobPhase { offline ? .waitingNetwork : .downloading }

    init(key: String, spec: JobSpec, gen: Int64, jobDir: URL, assetDir: URL) {
      self.key = key
      self.id = spec.id
      self.gen = gen
      self.spec = spec
      // Derived from the id, not spec.outputPath: iOS moves the data container on app updates.
      self.assetDir = assetDir
      self.jobDir = jobDir
    }

    var planFile: URL { jobDir.appendingPathComponent("plan.json") }
  }

  nonisolated let store: JobStore
  nonisolated let assets: AssetStore
  nonisolated let delegate: SegmentDelegate
  nonisolated let session: URLSession
  private let config: EngineConfig
  private let fetcher: HttpFetcher
  private var runs: [String: Run] = [:]
  private var tasks: [String: [Int: URLSessionDownloadTask]] = [:]
  private var attempts: [String: (gen: Int64, count: Int)] = [:]

  init(store: JobStore, assets: AssetStore, config: EngineConfig) {
    self.store = store
    self.assets = assets
    self.config = config
    let d = SegmentDelegate(store: store, rules: config.rules)
    delegate = d
    session = config.makeSession(d)
    let fg = URLSessionConfiguration.ephemeral
    fg.httpCookieStorage = nil
    fg.httpShouldSetCookies = false
    fg.timeoutIntervalForRequest = 30
    fetcher = HttpFetcher(session: URLSession(configuration: fg), rules: config.rules)
    d.engine = self
  }

  // MARK: entry points

  /// Brings the run of job `key` in line with its stored status: starts it when
  /// it should run, stops it when it should not.
  nonisolated func kick(id: String) {
    let key = JobStore.keyOf(id)
    Task { await self.reconcile(key: key) }
  }

  nonisolated func kickAll() {
    Task { await self.reconcileAll() }
  }

  func idlePhase() -> HlsJobPhase { config.network() ? .queued : .waitingNetwork }

  /// The network changed. A running job keeps its tasks (the session waits for
  /// connectivity) but shows waitingNetwork while there is none, and downloading
  /// again when it returns. Reads the network itself, so calls that arrive out of
  /// order still end in the right state.
  func networkChanged() {
    let offline = !config.network()
    for run in runs.values where run.offline != offline {
      run.offline = offline
      try? phase(run, run.activePhase)
    }
  }

  func reconcileAll() {
    for st in store.listStatuses() where JobStore.active.contains(st.phase) {
      reconcile(key: JobStore.keyOf(st.id))
    }
    // A run whose job is gone (removed) must not linger.
    for key in Array(runs.keys) where store.statusOf(key: key) == nil { stopRun(key) }
  }

  func reconcile(key: String) {
    guard let st = store.statusOf(key: key), JobStore.active.contains(st.phase), let spec = store.readSpec(key: key) else {
      stopRun(key)
      return
    }
    let gen = store.gen(key: key)
    if let r = runs[key] {
      if r.gen == gen { return }
      stopRun(key)
    }
    // Without a network the job keeps showing waitingNetwork; it starts when one returns.
    guard config.network() else { return }
    if attempts[key]?.gen != gen { attempts[key] = (gen, 0) }
    let run = Run(key: key, spec: spec, gen: gen, jobDir: store.dir(key: key), assetDir: assets.dir(spec.id))
    runs[key] = run
    Task { await self.prepare(run) }
  }

  /// A downloaded segment is waiting in the job directory.
  func staged(key: String) {
    guard let run = runs[key], run.ready else { return }
    do { try drainStaged(run) } catch { handle(error, run) }
  }

  func segmentFailed(_ info: SegmentTaskInfo, _ failure: SegmentFailure) {
    guard let run = runs[info.key], run.ready, run.plan.runId == info.runId else { return }
    tasks[info.key]?[info.index] = nil
    if run.output.committed[info.index] != nil { return }
    switch failure {
    case .urlExpired: fail(run, "url_expired")
    case .fatal(let code): fail(run, code)
    case .retry: retrySegment(run, info.index)
    }
  }

  /// Stops the downloads of `key`; the files stay.
  private func stopRun(_ key: String) {
    runs[key] = nil
    if let running = tasks[key] { for t in running.values { t.cancel() } }
    tasks[key] = nil
  }

  // MARK: run

  private func prepare(_ run: Run) async {
    do {
      try await prepareRun(run)
    } catch {
      handle(error, run)
    }
  }

  private func handle(_ error: Error, _ run: Run) {
    switch error {
    case is SupersededError, is CancellationError:
      break
    case let e as DownloadError:
      fail(run, e.code)
    case is RetriesExhaustedError:
      exhausted(run)
    default:
      fail(run, isNoSpace(error) ? "no_space" : "internal")
    }
  }

  private func current(_ run: Run) throws {
    guard runs[run.key] === run, store.isCurrent(key: run.key, token: run.gen) else { throw SupersededError() }
  }

  private func prepareRun(_ run: Run) async throws {
    let spec = run.spec
    guard spec.kind == .encryptedHls else { throw DownloadError("unsupported_protocol", "only the encrypted form is supported") }
    guard let origin = URL(string: spec.url)?.host else { throw DownloadError("unsupported_protocol", "bad url") }
    run.originHost = origin
    let output = try EncryptedHlsOutput(assetDir: run.assetDir, wrapper: assets.wrapper)
    run.output = output
    run.received = output.plainBytes
    try phase(run, run.activePhase)

    let urlHash = Files.sha256Hex(spec.url)
    if let saved = readPlan(run), saved.urlHash == urlHash, output.fingerprint?.urlHash == urlHash,
      output.fingerprint?.segmentCount == saved.segments.count
    {
      run.plan = saved
      try await loadKeys(run)
    } else {
      let media = try await loadMedia(run)
      try current(run)
      guard case .media(let segments, let map) = media else { throw DownloadError("unexpected_content") }
      if map != nil { throw DownloadError("unsupported_protocol", "init segment (fMP4) not supported by this output") }
      var plan = Plan(
        urlHash: urlHash, runId: UUID().uuidString, mediaSequence: segments[0].sequence,
        segments: segments.map {
          PlanSegment(
            uri: $0.uri, duration: $0.duration, offset: $0.offset, length: $0.length, keyUri: $0.key?.uri,
            iv: $0.key?.iv.map { $0.map { String(format: "%02x", $0) }.joined() }, sequence: $0.sequence)
        })
      run.plan = plan
      try await loadKeys(run)
      try current(run)
      try await resumeState(run, &plan)
      try current(run)
      run.plan = plan
      try Files.writeAtomic(run.planFile, try JSONEncoder().encode(plan))
      run.received = output.plainBytes
    }
    try current(run)
    run.ready = true
    try drainStaged(run)
    if run.output.committed.count == run.plan.segments.count { return try finish(run) }
    try await enqueue(run)
  }

  // MARK: playlist, keys, resume

  private func retrying<T>(_ block: () async throws -> T) async throws -> T {
    var failures = 0
    while true {
      try Task.checkCancellation()
      do {
        return try await block()
      } catch let e as DownloadError {
        throw e
      } catch is CancellationError {
        throw CancellationError()
      } catch {
        if (error as? URLError)?.code == .cancelled { throw CancellationError() }
        if isNoSpace(error) { throw DownloadError("no_space") }
        failures += 1
        if failures > config.backoff.count { throw RetriesExhaustedError() }
        try await Task.sleep(nanoseconds: UInt64(config.backoff[failures - 1] * 1_000_000_000))
      }
    }
  }

  private func loadMedia(_ run: Run) async throws -> HlsParsed {
    var target = run.spec.url
    for level in 0...1 {
      let (data, http) = try await retrying {
        try await fetcher.get(target, headers: run.spec.headers, originHost: run.originHost, maxBytes: 5 * 1024 * 1024)
      }
      guard let text = String(data: data, encoding: .utf8) else { throw DownloadError("unexpected_content", "not text") }
      let parsed = try HlsPlaylist.parse(text, baseUrl: http.url?.absoluteString ?? target)
      switch parsed {
      case .media:
        return parsed
      case .master(let best):
        if level == 1 { throw DownloadError("unexpected_content", "nested master") }
        target = best
      }
    }
    throw DownloadError("unexpected_content")
  }

  private func readPlan(_ run: Run) -> Plan? {
    guard let data = try? Data(contentsOf: run.planFile) else { return nil }
    return try? JSONDecoder().decode(Plan.self, from: data)
  }

  /// Fetches every distinct source key once.
  private func loadKeys(_ run: Run) async throws {
    for uri in Set(run.plan.segments.compactMap(\.keyUri)) where run.keys[uri] == nil {
      let (data, _) = try await retrying {
        try await fetcher.get(uri, headers: run.spec.headers, originHost: run.originHost, maxBytes: 1024)
      }
      try current(run)
      if data.count != 16 { throw DownloadError("unexpected_content", "key size") }
      run.keys[uri] = data
    }
  }

  /// Continues from the stored segments only when the content is certainly the
  /// same; otherwise starts from zero (the content key is kept).
  private func resumeState(_ run: Run, _ plan: inout Plan) async throws {
    let out = run.output!
    let n = plan.segments.count
    let fresh = StreamFingerprint(urlHash: plan.urlHash, segmentCount: n, totalDuration: plan.totalDuration, mediaSequence: plan.mediaSequence)
    func restart() throws {
      try out.reset()
      out.fingerprint = fresh
      try out.persist()
    }
    guard let saved = out.fingerprint, saved.segmentCount == n, abs(saved.totalDuration - fresh.totalDuration) <= 0.5,
      saved.mediaSequence == plan.mediaSequence, out.committed.keys.allSatisfy({ $0 < n })
    else { return try restart() }
    if saved.urlHash != plan.urlHash {
      // New URL (e.g. a fresh signature): make sure a stored segment is identical so two renditions are never mixed.
      guard let pi = saved.probeIndex, let ps = saved.probeSha, pi < n, out.committed[pi] != nil else { return try restart() }
      let sha = try await probe(run, plan.segments[pi])
      try current(run)
      if sha != ps { return try restart() }
      var f = saved
      f.urlHash = plan.urlHash
      out.fingerprint = f
      try out.persist()
    }
  }

  /// SHA-256 of one decrypted segment of the new URL.
  private func probe(_ run: Run, _ seg: PlanSegment) async throws -> String {
    let (data, http) = try await retrying { () -> (Data, HTTPURLResponse) in
      try await fetcher.get(
        seg.uri, headers: run.spec.headers, range: rangeHeader(seg), originHost: run.originHost, maxBytes: 128 * 1024 * 1024)
    }
    var body = data
    if let len = seg.length {
      let start = Int(seg.offset ?? 0)
      if http.statusCode == 200 && Int64(body.count) >= Int64(start) + len { body = body.subdata(in: start..<(start + Int(len))) }
      if Int64(body.count) != len { throw URLError(.networkConnectionLost) }
    }
    if let uri = seg.keyUri, let key = run.keys[uri] {
      guard body.count % 16 == 0 else { throw DownloadError("unexpected_content", "bad ciphertext length") }
      let dec = try CBCCryptor(encrypt: false, key: key, iv: seg.ivData ?? HlsCrypto.iv(forSequence: seg.sequence))
      do { body = try dec.update(body) + dec.finish() } catch { throw DownloadError("unexpected_content", "decrypt failed") }
    }
    return HlsCrypto.sha256Hex(body)
  }

  private func rangeHeader(_ seg: PlanSegment) -> String? {
    guard let len = seg.length else { return nil }
    let start = seg.offset ?? 0
    return "bytes=\(start)-\(start + len - 1)"
  }

  // MARK: downloads

  /// Adopts downloads that survived in the session (a relaunched process), drops
  /// those of an older plan, and starts a task for every segment that is neither
  /// committed nor running.
  private func enqueue(_ run: Run) async throws {
    for t in await session.allTasks {
      guard let info = SegmentTaskInfo(t.taskDescription), info.key == run.key,
        t.state == .running || t.state == .suspended
      else { continue }
      if info.runId != run.plan.runId {
        t.cancel()
      } else if let d = t as? URLSessionDownloadTask, tasks[run.key]?[info.index] == nil {
        tasks[run.key, default: [:]][info.index] = d
      }
    }
    try current(run)
    for i in run.plan.segments.indices where run.output.committed[i] == nil && tasks[run.key]?[i] == nil && !run.waitingRetry.contains(i) {
      try startTask(run, i)
    }
  }

  private func startTask(_ run: Run, _ index: Int) throws {
    let seg = run.plan.segments[index]
    let req = try config.rules.request(seg.uri, headers: run.spec.headers, range: rangeHeader(seg), originHost: run.originHost)
    let t = session.downloadTask(with: req)
    t.taskDescription = SegmentTaskInfo(key: run.key, runId: run.plan.runId, index: index).description
    tasks[run.key, default: [:]][index] = t
    t.resume()
  }

  private func retrySegment(_ run: Run, _ index: Int) {
    let n = (run.failures[index] ?? 0) + 1
    run.failures[index] = n
    if n > config.backoff.count { return exhausted(run) }
    run.waitingRetry.insert(index)
    let delay = config.backoff[n - 1]
    Task {
      try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
      self.restartSegment(run, index)
    }
  }

  private func restartSegment(_ run: Run, _ index: Int) {
    run.waitingRetry.remove(index)
    guard runs[run.key] === run, run.output.committed[index] == nil, tasks[run.key]?[index] == nil else { return }
    do { try startTask(run, index) } catch { handle(error, run) }
  }

  /// Commits every downloaded segment waiting in the job directory.
  private func drainStaged(_ run: Run) throws {
    for f in Files.contents(run.jobDir) {
      guard let s = SegmentTaskInfo.parseStaged(f.lastPathComponent) else { continue }
      if s.runId != run.plan.runId || s.index >= run.plan.segments.count || run.output.committed[s.index] != nil {
        Files.delete(f)
        continue
      }
      try commit(run, index: s.index, file: f, status: s.status)
      if runs[run.key] !== run { return }  // finished or failed meanwhile
    }
  }

  private func commit(_ run: Run, index: Int, file: URL, status: Int) throws {
    try current(run)
    tasks[run.key]?[index] = nil  // its download is over, whatever becomes of the file
    let seg = run.plan.segments[index]
    if config.usableSpace(run.assetDir) < run.output.storedBytes + config.reserveBytes { throw DownloadError("no_space") }
    var range: Range<Int64>?
    if let len = seg.length, Files.size(file) != len {
      let start = seg.offset ?? 0
      // The server ignored the Range header and sent the whole file.
      if status == 200 && Files.size(file) >= start + len { range = start..<(start + len) }
    }
    do {
      try run.output.commit(
        index: index, staged: file, range: range, sourceKey: seg.keyUri.flatMap { run.keys[$0] }, sourceIv: seg.ivData,
        sequence: seg.sequence)
    } catch is InvalidSegmentError {
      // Broken segment (short, empty, undecryptable): fetch it again, never keep it.
      Files.delete(file)
      return retrySegment(run, index)
    }
    Files.delete(file)
    run.failures[index] = nil
    tasks[run.key]?[index] = nil
    if run.output.committed.count == run.plan.segments.count { return try finish(run) }
    try progress(run)
  }

  // MARK: status

  private func status(_ run: Run, _ phase: HlsJobPhase, error: String? = nil, output: String? = nil) -> HlsJobStatus {
    HlsJobStatus(
      id: run.id, phase: phase, receivedBytes: run.received, totalBytes: run.estimate,
      totalIsEstimate: run.estimate != nil && phase == .downloading, errorCode: error, outputPath: output)
  }

  private func write(_ run: Run, _ st: HlsJobStatus, persist: Bool) throws {
    if !store.write(key: run.key, token: run.gen, status: st, persist: persist) { throw SupersededError() }
  }

  private func phase(_ run: Run, _ p: HlsJobPhase) throws {
    let now = config.clockMs()
    run.lastEmit = now
    run.lastPersist = now
    try write(run, status(run, p), persist: true)
  }

  /// Progress at most twice per second, persisted at most every 5 seconds.
  private func progress(_ run: Run) throws {
    let out = run.output!
    run.received = out.plainBytes
    let done = out.committed.count
    var durationDone = 0.0
    for i in out.committed.keys { durationDone += run.plan.segments[i].duration }
    run.estimate = nil
    if done >= 3 && durationDone > 0 {
      run.estimate = max(run.received, Int64(Double(run.received) / durationDone * run.plan.totalDuration))
    }
    let now = config.clockMs()
    if now - run.lastEmit < 500 { return }
    run.lastEmit = now
    let persist = now - run.lastPersist >= 5_000
    if persist { run.lastPersist = now }
    try write(run, status(run, run.activePhase), persist: persist)
  }

  private func finish(_ run: Run) throws {
    run.received = run.output.plainBytes
    run.estimate = run.received
    try phase(run, .muxing)
    try run.output.finish(
      id: run.id, durations: run.plan.segments.map(\.duration), mediaSequence: run.plan.mediaSequence,
      expiresInMs: run.spec.expiresInMs, now: assets.now())
    try write(run, status(run, .done, output: run.assetDir.path), persist: true)
    _ = store.finish(key: run.key, token: run.gen)
    stopRun(run.key)
    attempts[run.key] = nil
  }

  private func fail(_ run: Run, _ code: String) {
    guard runs[run.key] === run else { return }
    _ = store.write(key: run.key, token: run.gen, status: status(run, .failed, error: code), persist: true)
    stopRun(run.key)
    attempts[run.key] = nil
  }

  /// The retry budget of this run is spent: try the whole job again later, a few times, then fail with `network`.
  private func exhausted(_ run: Run) {
    guard runs[run.key] === run else { return }
    let n = (attempts[run.key]?.count ?? 0) + 1
    if n >= config.maxRuns { return fail(run, "network") }
    attempts[run.key] = (run.gen, n)
    _ = store.write(key: run.key, token: run.gen, status: status(run, idlePhaseNow()), persist: true)
    stopRun(run.key)
    let delay = config.retryBase * pow(2, Double(n - 1))
    let key = run.key
    Task {
      try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
      self.reconcile(key: key)
    }
  }

  private func idlePhaseNow() -> HlsJobPhase { config.network() ? .queued : .waitingNetwork }
}
