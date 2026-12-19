import Foundation

/// Why a segment download did not produce a file.
enum SegmentFailure: Equatable {
  case urlExpired
  case fatal(String)
  case retry(String)
}

/// Identifies a task by its description: `<jobKey>|<runId>|<segmentIndex>`.
struct SegmentTaskInfo: Equatable {
  let key: String
  let runId: String
  let index: Int

  var description: String { "\(key)|\(runId)|\(index)" }

  init(key: String, runId: String, index: Int) {
    self.key = key
    self.runId = runId
    self.index = index
  }

  init?(_ description: String?) {
    guard let parts = description?.split(separator: "|", omittingEmptySubsequences: false), parts.count == 3,
      let i = Int(parts[2])
    else { return nil }
    self.init(key: String(parts[0]), runId: String(parts[1]), index: i)
  }

  /// Where a finished download waits until the engine commits it: `seg_<runId>_<index>_<status>.dl`.
  static func stagedName(runId: String, index: Int, status: Int) -> String { "seg_\(runId)_\(index)_\(status).dl" }

  static func parseStaged(_ name: String) -> (runId: String, index: Int, status: Int)? {
    guard name.hasPrefix("seg_"), name.hasSuffix(".dl") else { return nil }
    let parts = name.dropFirst(4).dropLast(3).split(separator: "_")
    guard parts.count == 3, let i = Int(parts[1]), let s = Int(parts[2]) else { return nil }
    return (String(parts[0]), i, s)
  }
}

/// `URLSession` delegate for the segment downloads. A finished file is moved
/// into the job directory right here (the system deletes it when the callback
/// returns), then the engine is told. Everything else a callback reports is
/// forwarded to the engine as a `SegmentFailure`.
final class SegmentDelegate: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
  weak var engine: DownloadEngine?
  private let store: JobStore
  private let rules: HttpRules
  private let lock = NSLock()
  private var hops: [Int: Int] = [:]
  private var blocked: Set<Int> = []
  /// Called when the background session has delivered all queued events.
  var onBackgroundEventsFinished: (() -> Void)?

  init(store: JobStore, rules: HttpRules) {
    self.store = store
    self.rules = rules
  }

  func urlSession(
    _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
  ) {
    let hop = lock.withLock { () -> Int in
      hops[task.taskIdentifier, default: 0] += 1
      return hops[task.taskIdentifier]!
    }
    let next = rules.redirect(from: task, to: request, hop: hop)
    if next == nil { lock.withLock { _ = blocked.insert(task.taskIdentifier) } }
    completionHandler(next)
  }

  func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
    guard let info = SegmentTaskInfo(downloadTask.taskDescription) else { return }
    let wasBlocked = lock.withLock { blocked.contains(downloadTask.taskIdentifier) }
    guard let http = downloadTask.response as? HTTPURLResponse else {
      return report(info, .retry("no response"))
    }
    if wasBlocked { return report(info, .fatal("unsupported_protocol")) }
    switch HttpOutcome(status: http.statusCode) {
    case .urlExpired: return report(info, .urlExpired)
    case .retry: return report(info, .retry("http \(http.statusCode)"))
    case .other: return report(info, .fatal("network"))
    case .ok: break
    }
    if let ct = http.value(forHTTPHeaderField: "Content-Type")?.lowercased().trimmingCharacters(in: .whitespaces),
      ct.hasPrefix("text/html")
    {
      return report(info, .fatal("unexpected_content"))
    }
    let dir = store.dir(key: info.key)
    guard Files.isDirectory(dir) else { return }  // the job was removed meanwhile
    let dest = dir.appendingPathComponent(SegmentTaskInfo.stagedName(runId: info.runId, index: info.index, status: http.statusCode))
    Files.delete(dest)
    do {
      try FileManager.default.moveItem(at: location, to: dest)
      try? FileManager.default.setAttributes(Files.attributes, ofItemAtPath: dest.path)
    } catch {
      return report(info, .retry("move failed: \(error)"))
    }
    let engine = self.engine
    Task { await engine?.staged(key: info.key) }
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    lock.withLock {
      hops[task.taskIdentifier] = nil
      blocked.remove(task.taskIdentifier)
    }
    guard let error = error, let info = SegmentTaskInfo(task.taskDescription) else { return }
    if (error as? URLError)?.code == .cancelled { return }
    report(info, .retry("\(error.localizedDescription)"))
  }

  func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
    onBackgroundEventsFinished?()
  }

  private func report(_ info: SegmentTaskInfo, _ failure: SegmentFailure) {
    let engine = self.engine
    Task { await engine?.segmentFailed(info, failure) }
  }
}
