import Foundation

/// A finished encrypted asset, as recorded in `asset.json`. The file has the
/// same fields as on Android.
struct Asset: Equatable {
  struct Segment: Equatable {
    var duration: Double
    /// Size of the stored (encrypted) segment in bytes.
    var size: Int64
  }

  static let schemaVersion = 1

  var id: String
  var wrappedKey: Data
  var createdAt: Int64
  var expiresAt: Int64?
  var mediaSequence: Int64
  var segments: [Segment]

  var durations: [Double] { segments.map(\.duration) }
  var sizeBytes: Int64 { segments.reduce(0) { $0 + $1.size } }

  func isExpired(now: Int64) -> Bool { expiresAt.map { now >= $0 } ?? false }
}

extension Asset: Codable {
  private enum CodingKeys: String, CodingKey {
    case schemaVersion, id, wrappedKey, createdAt, expiresAt, mediaSequence, segments
  }

  private struct Seg: Codable {
    var duration: Double
    var size: Int64
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    guard try c.decode(Int.self, forKey: .schemaVersion) == Asset.schemaVersion else {
      throw DecodingError.dataCorruptedError(forKey: .schemaVersion, in: c, debugDescription: "unsupported asset schema")
    }
    id = try c.decode(String.self, forKey: .id)
    guard let key = Data(base64Encoded: try c.decode(String.self, forKey: .wrappedKey)) else {
      throw DecodingError.dataCorruptedError(forKey: .wrappedKey, in: c, debugDescription: "bad base64")
    }
    wrappedKey = key
    createdAt = try c.decode(Int64.self, forKey: .createdAt)
    expiresAt = try c.decodeIfPresent(Int64.self, forKey: .expiresAt)
    mediaSequence = try c.decode(Int64.self, forKey: .mediaSequence)
    segments = try c.decode([Seg].self, forKey: .segments).map { Segment(duration: $0.duration, size: $0.size) }
  }

  func encode(to encoder: Encoder) throws {
    var c = encoder.container(keyedBy: CodingKeys.self)
    try c.encode(Asset.schemaVersion, forKey: .schemaVersion)
    try c.encode(id, forKey: .id)
    try c.encode(wrappedKey.base64EncodedString(), forKey: .wrappedKey)
    try c.encode(createdAt, forKey: .createdAt)
    try c.encode(expiresAt, forKey: .expiresAt)  // null when the asset does not expire
    try c.encode(mediaSequence, forKey: .mediaSequence)
    try c.encode(segments.map { Seg(duration: $0.duration, size: $0.size) }, forKey: .segments)
  }
}

/// State of an asset id, as seen by playback.
enum AssetState { case missing, incomplete, expired, ready }

/// Encrypted assets under `root/<sha256(id)>/`. A directory is an asset only
/// once it holds `asset.json`; before that it is a download in progress.
final class AssetStore: @unchecked Sendable {
  static let assetFile = "asset.json"
  /// Marker left by `expire`: the asset existed and expired.
  static let expiredFile = "expired"

  let root: URL
  let wrapper: KeyWrapper
  private let clock: () -> Int64

  init(root: URL, wrapper: KeyWrapper, clock: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) {
    self.root = root
    self.wrapper = wrapper
    self.clock = clock
  }

  func now() -> Int64 { clock() }

  func dir(_ id: String) -> URL { root.appendingPathComponent(JobStore.keyOf(id), isDirectory: true) }

  /// Directory for a key as it appears in playback URLs (the hash of the id).
  func dir(byKey key: String) -> URL? {
    guard key.count == 64, key.allSatisfy({ $0.isASCII && ($0.isNumber || ("a"..."f").contains($0)) }) else { return nil }
    return root.appendingPathComponent(key, isDirectory: true)
  }

  func read(_ dir: URL) -> Asset? {
    guard let data = try? Data(contentsOf: dir.appendingPathComponent(AssetStore.assetFile)) else { return nil }
    return try? JSONDecoder().decode(Asset.self, from: data)
  }

  func state(_ id: String) -> AssetState {
    let d = dir(id)
    if !Files.isDirectory(d) { return .missing }
    if isTombstone(d) { return .expired }
    guard let asset = read(d) else { return .incomplete }
    return asset.isExpired(now: clock()) ? .expired : .ready
  }

  func get(_ id: String) -> Asset? { read(dir(id)) }

  func list() -> [Asset] {
    Files.contents(root).filter { Files.isDirectory($0) }.compactMap { read($0) }
  }

  /// Deletes the asset and every trace of it.
  func remove(_ id: String) { Files.delete(dir(id)) }

  /// Deletes an expired asset's files but leaves a marker, so later requests
  /// still see it as expired (410, `asset_expired`) rather than missing.
  /// `remove` clears the marker.
  func expire(_ id: String) { expireDir(dir(id)) }

  func expireDir(_ dir: URL) {
    // Marker first: a request that arrives while the files are going sees 410, never 404.
    try? Files.makeDir(dir)
    FileManager.default.createFile(atPath: dir.appendingPathComponent(AssetStore.expiredFile).path, contents: Data(), attributes: Files.attributes)
    for f in Files.contents(dir) where f.lastPathComponent != AssetStore.expiredFile { Files.delete(f) }
  }

  func isTombstone(_ dir: URL) -> Bool { Files.exists(dir.appendingPathComponent(AssetStore.expiredFile)) }

  /// The plaintext content key. Keep it only as long as needed.
  func contentKey(_ asset: Asset) throws -> Data { try wrapper.unwrap(asset.wrappedKey) }

  func isExpired(_ asset: Asset) -> Bool { asset.isExpired(now: clock()) }

  static func segmentFile(_ dir: URL, _ index: Int) -> URL {
    dir.appendingPathComponent("seg-\(index).ts.enc")
  }
}
