import Foundation

/// What a job produces.
enum JobKind: String, Codable {
  /// One MP4 file at `outputPath` (Android only).
  case mp4 = "MP4"

  /// An encrypted local HLS asset in the directory `outputPath`.
  case encryptedHls = "ENCRYPTED_HLS"
}

/// What a job was asked to do. Persisted, so a new process can pick it up.
struct JobSpec: Codable, Equatable {
  var id: String
  var url: String
  var headers: [String: String]
  var outputPath: String
  var kind: JobKind = .encryptedHls
  /// Lifetime of an encrypted asset, counted from completion; nil for no expiry.
  var expiresInMs: Int64?
}

private struct StoredStatus: Codable {
  var id: String
  var phase: String
  var received: Int64
  var total: Int64?
  var estimate: Bool
  var error: String?
  var output: String?
}

/// Job storage under `root/<sha256(id)>/`. All mutations are serialized by one
/// lock. Pause, remove, begin and resume bump a generation, so a late write from
/// an old run (which carries the generation it started with) is rejected.
///
/// A job directory holds `spec.json`, `status.json`, the download plan and the
/// downloaded-but-not-yet-committed segments.
final class JobStore: @unchecked Sendable {
  static let idle: Set<HlsJobPhase> = [.queued, .waitingNetwork]
  static let active: Set<HlsJobPhase> = [.queued, .waitingNetwork, .downloading, .muxing]

  let root: URL
  private let lock = NSRecursiveLock()
  private var gens: [String: Int64] = [:]
  private var latest: [String: HlsJobStatus] = [:]
  private let sink: (HlsJobStatus) -> Void
  private let existingBytes: (String) -> Int64
  private let outputDir: ((String) -> URL)?

  /// `existingBytes` gets a job key and returns the bytes already stored for it.
  /// `outputDir` gets a job key and returns where its output lives now: iOS can
  /// move the app's data container (its path changes on app updates), so a
  /// stored absolute `outputPath` is replaced by this when read.
  init(
    root: URL, existingBytes: @escaping (String) -> Int64 = { _ in 0 }, outputDir: ((String) -> URL)? = nil,
    sink: @escaping (HlsJobStatus) -> Void = { _ in }
  ) {
    self.root = root
    self.sink = sink
    self.existingBytes = existingBytes
    self.outputDir = outputDir
  }

  static func keyOf(_ id: String) -> String { Files.sha256Hex(id) }

  func withLock<T>(_ body: () throws -> T) rethrows -> T {
    lock.lock()
    defer { lock.unlock() }
    return try body()
  }

  func dir(_ id: String) -> URL { dir(key: JobStore.keyOf(id)) }
  func dir(key: String) -> URL { root.appendingPathComponent(key, isDirectory: true) }
  private func specFile(_ key: String) -> URL { dir(key: key).appendingPathComponent("spec.json") }
  private func statusFile(_ key: String) -> URL { dir(key: key).appendingPathComponent("status.json") }

  private func bump(_ key: String) { gens[key, default: 0] += 1 }

  func gen(key: String) -> Int64 { withLock { gens[key] ?? 0 } }
  func isCurrent(key: String, token: Int64) -> Bool { gen(key: key) == token }

  // MARK: reads

  func statusOf(_ id: String) -> HlsJobStatus? { statusOf(key: JobStore.keyOf(id)) }

  func statusOf(key: String) -> HlsJobStatus? {
    withLock { latest[key] ?? readStatus(statusFile(key)) }
  }

  func listStatuses() -> [HlsJobStatus] {
    withLock {
      var out: [HlsJobStatus] = []
      for d in Files.contents(root) where Files.isDirectory(d) {
        guard let st = readStatus(d.appendingPathComponent("status.json")) else { continue }
        // The process can die between `done` and finish(): do not leave the URL and segments behind.
        if st.phase == .done {
          for f in Files.contents(d) where f.lastPathComponent != "status.json" { Files.delete(f) }
        }
        out.append(latest[d.lastPathComponent] ?? st)
      }
      return out
    }
  }

  func readSpec(_ id: String) -> JobSpec? { readSpec(key: JobStore.keyOf(id)) }

  func readSpec(key: String) -> JobSpec? {
    withLock {
      guard let data = try? Data(contentsOf: specFile(key)) else { return nil }
      return try? JSONDecoder().decode(JobSpec.self, from: data)
    }
  }

  // MARK: mutations from the API

  /// Replaces the spec and sets the status to `phase` (queued or waitingNetwork).
  /// Segments of an earlier run stay; the engine decides whether they are still
  /// valid for the new URL.
  @discardableResult
  func begin(_ spec: JobSpec, phase: HlsJobPhase = .queued) throws -> HlsJobStatus {
    try withLock {
      let key = JobStore.keyOf(spec.id)
      try Files.makeDir(dir(key: key))
      bump(key)
      try Files.writeAtomic(specFile(key), try JSONEncoder().encode(spec))
      let st = fresh(spec.id, key, phase)
      try put(key, st, persist: true)
      return st
    }
  }

  /// Pauses; true when the status changed.
  @discardableResult
  func pause(_ id: String) -> Bool {
    withLock {
      let key = JobStore.keyOf(id)
      bump(key)
      guard let st = statusOf(key: key), JobStore.active.contains(st.phase) else { return false }
      var s = st
      s.phase = .paused
      s.receivedBytes = existingBytes(key)  // progress numbers are throttled; use the real size
      s.errorCode = nil
      try? put(key, s, persist: true)
      return true
    }
  }

  /// Sets `phase` with the stored spec, optionally with a new URL; nil when there is no spec.
  @discardableResult
  func resume(_ id: String, phase: HlsJobPhase = .queued, newUrl: String? = nil) -> HlsJobStatus? {
    withLock {
      let key = JobStore.keyOf(id)
      guard var spec = readSpec(key: key) else { return nil }
      bump(key)
      if let u = newUrl, u != spec.url {
        spec.url = u
        try? Files.writeAtomic(specFile(key), try JSONEncoder().encode(spec))
      }
      let st = fresh(id, key, phase)
      try? put(key, st, persist: true)
      return st
    }
  }

  /// Sets every waiting job (queued or waitingNetwork) to `phase`, the idle phase
  /// for the current network. Does not bump the generation. Returns how many changed.
  @discardableResult
  func refreshIdle(_ phase: HlsJobPhase) -> Int {
    withLock {
      precondition(JobStore.idle.contains(phase), "not an idle phase")
      var changed = 0
      for st in listStatuses() where JobStore.idle.contains(st.phase) && st.phase != phase {
        var s = st
        s.phase = phase
        try? put(JobStore.keyOf(st.id), s, persist: true)
        changed += 1
      }
      return changed
    }
  }

  /// Deletes everything without emitting.
  func remove(_ id: String) {
    withLock {
      let key = JobStore.keyOf(id)
      bump(key)
      latest[key] = nil
      Files.delete(dir(key: key))
    }
  }

  // MARK: mutations from a run (with token)

  func write(key: String, token: Int64, status: HlsJobStatus, persist: Bool) -> Bool {
    withLock {
      guard alive(key, token) else { return false }
      do { try put(key, status, persist: persist) } catch { return false }
      return true
    }
  }

  /// After done: only status.json stays.
  func finish(key: String, token: Int64) -> Bool {
    withLock {
      guard alive(key, token) else { return false }
      for f in Files.contents(dir(key: key)) where f.lastPathComponent != "status.json" { Files.delete(f) }
      return true
    }
  }

  // MARK: internal

  private func alive(_ key: String, _ token: Int64) -> Bool {
    (gens[key] ?? 0) == token && Files.isDirectory(dir(key: key))
  }

  private func fresh(_ id: String, _ key: String, _ phase: HlsJobPhase) -> HlsJobStatus {
    HlsJobStatus(id: id, phase: phase, receivedBytes: existingBytes(key), totalBytes: nil, totalIsEstimate: false, errorCode: nil, outputPath: nil)
  }

  private func put(_ key: String, _ st: HlsJobStatus, persist: Bool) throws {
    latest[key] = st
    if persist {
      let s = StoredStatus(
        id: st.id, phase: st.phase.wire, received: st.receivedBytes, total: st.totalBytes,
        estimate: st.totalIsEstimate, error: st.errorCode, output: st.outputPath)
      try Files.writeAtomic(statusFile(key), try JSONEncoder().encode(s))
    }
    sink(st)
  }

  private func readStatus(_ f: URL) -> HlsJobStatus? {
    guard let data = try? Data(contentsOf: f), let s = try? JSONDecoder().decode(StoredStatus.self, from: data),
      let phase = HlsJobPhase(wire: s.phase)
    else { return nil }
    let key = f.deletingLastPathComponent().lastPathComponent
    let output = s.output.map { stored in outputDir?(key).path ?? stored }
    return HlsJobStatus(
      id: s.id, phase: phase, receivedBytes: s.received, totalBytes: s.total,
      totalIsEstimate: s.estimate, errorCode: s.error, outputPath: output)
  }
}
