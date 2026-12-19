import Foundation

/// A failure with a stable error code (`url_expired`, `no_space`, ...).
struct DownloadError: Error, CustomStringConvertible {
  let code: String
  var message: String?

  init(_ code: String, _ message: String? = nil) {
    self.code = code
    self.message = message
  }

  var description: String { message.map { "\(code): \($0)" } ?? code }
}

/// The small retry budget is spent; the caller may reschedule the whole job.
struct RetriesExhaustedError: Error {}

/// The job was paused, removed or restarted while this code was working on it.
struct SupersededError: Error {}

/// A segment that arrived broken (short, empty, undecryptable). It is fetched again.
struct InvalidSegmentError: Error, CustomStringConvertible {
  let reason: String
  var description: String { reason }
}

func isNoSpace(_ error: Error) -> Bool {
  var current: NSError? = error as NSError
  var depth = 0
  while let e = current, depth < 6 {
    if e.domain == NSPOSIXErrorDomain && e.code == Int(ENOSPC) { return true }
    if e.domain == NSCocoaErrorDomain && e.code == CocoaError.fileWriteOutOfSpace.rawValue { return true }
    current = e.userInfo[NSUnderlyingErrorKey] as? NSError
    depth += 1
  }
  return false
}
