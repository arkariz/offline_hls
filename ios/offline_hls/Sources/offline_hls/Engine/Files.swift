import CryptoKit
import Foundation

/// File helpers: protection class, atomic writes, backup exclusion.
enum Files {
  /// Downloads must keep running while the device is locked.
  static let protection = FileProtectionType.completeUntilFirstUserAuthentication
  static var attributes: [FileAttributeKey: Any] { [.protectionKey: protection] }

  static func makeDir(_ url: URL) throws {
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true, attributes: attributes)
  }

  /// Creates `root` (and parents), excluded from iCloud/iTunes backup.
  static func makeRoot(_ url: URL) throws {
    try makeDir(url)
    var u = url
    var values = URLResourceValues()
    values.isExcludedFromBackup = true
    try u.setResourceValues(values)
  }

  /// Writes `data` to a temporary file, flushes it to disk, and renames it over `target`.
  static func writeAtomic(_ target: URL, _ data: Data) throws {
    let tmp = target.deletingLastPathComponent().appendingPathComponent(target.lastPathComponent + ".tmp")
    FileManager.default.createFile(atPath: tmp.path, contents: nil, attributes: attributes)
    do {
      let h = try FileHandle(forWritingTo: tmp)
      defer { try? h.close() }
      try h.truncate(atOffset: 0)
      try h.write(contentsOf: data)
      try h.synchronize()
      try rename(tmp, target)
    } catch {
      try? FileManager.default.removeItem(at: tmp)
      throw error
    }
  }

  /// Atomic replace (POSIX rename).
  static func rename(_ from: URL, _ to: URL) throws {
    if Darwin.rename(from.path, to.path) != 0 {
      throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno))
    }
  }

  static func sha256Hex(_ s: String) -> String {
    HlsCrypto.sha256Hex(Data(s.utf8))
  }

  static func size(_ url: URL) -> Int64 {
    ((try? FileManager.default.attributesOfItem(atPath: url.path))?[.size] as? NSNumber)?.int64Value ?? -1
  }

  static func exists(_ url: URL) -> Bool { FileManager.default.fileExists(atPath: url.path) }

  static func isDirectory(_ url: URL) -> Bool {
    var isDir: ObjCBool = false
    return FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir) && isDir.boolValue
  }

  static func contents(_ dir: URL) -> [URL] {
    (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
  }

  static func delete(_ url: URL) { try? FileManager.default.removeItem(at: url) }

  /// Bytes the app may still write to the volume that holds `url`.
  static func usableSpace(_ url: URL) -> Int64 {
    let values = try? url.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
    return values?.volumeAvailableCapacityForImportantUsage ?? Int64.max
  }
}

extension HlsJobPhase {
  /// Persisted name; the same strings the Android engine writes.
  var wire: String {
    switch self {
    case .queued: return "QUEUED"
    case .waitingNetwork: return "WAITING_NETWORK"
    case .downloading: return "DOWNLOADING"
    case .muxing: return "MUXING"
    case .done: return "DONE"
    case .paused: return "PAUSED"
    case .failed: return "FAILED"
    }
  }

  init?(wire: String) {
    guard let p = HlsJobPhase.allCases.first(where: { $0.wire == wire }) else { return nil }
    self = p
  }
}
