import CryptoKit
import Foundation

/// What the engine remembers about the stream, next to the committed segments.
struct StreamFingerprint: Codable, Equatable {
  var urlHash: String
  var segmentCount: Int
  var totalDuration: Double
  var mediaSequence: Int64
  /// Plain SHA-256 of one committed segment, used to check that a new URL serves the same rendition.
  var probeIndex: Int?
  var probeSha: String?
}

/// Keeps the stream as HLS, re-encrypted at rest: a random content key per
/// asset, every segment AES-128-CBC encrypted with the HLS default IV (the
/// media sequence number), the key stored only wrapped by a `KeyWrapper`.
///
/// Files in `assetDir`:
/// - `seg-<n>.ts.enc`: the encrypted segments, the only copy of the media;
/// - `progress.json`: the wrapped key, the committed segments (the resume journal)
///   and the fingerprint of the stream they belong to;
/// - `asset.json`: written last; its presence means the asset is complete.
///
/// Segments may be committed in any order (background downloads finish in any
/// order); each is independent of the others.
final class EncryptedHlsOutput {
  struct Entry: Equatable {
    var plain: Int64
    var stored: Int64
  }

  private struct Saved: Codable {
    var wrappedKey: String
    var fingerprint: StreamFingerprint?
    /// `[index, plainSize, storedSize]`
    var committed: [[Int64]]
  }

  let assetDir: URL
  private let wrapper: KeyWrapper
  private(set) var wrappedKey = Data()
  private var contentKey = Data()
  private(set) var committed: [Int: Entry] = [:]
  var fingerprint: StreamFingerprint?

  private var progressFile: URL { assetDir.appendingPathComponent("progress.json") }

  init(assetDir: URL, wrapper: KeyWrapper) throws {
    self.assetDir = assetDir
    self.wrapper = wrapper
    try Files.makeDir(assetDir)
    for f in Files.contents(assetDir) where f.lastPathComponent.hasSuffix(".tmp") { Files.delete(f) }
    if !load() { try startFresh() }
  }

  var plainBytes: Int64 { committed.values.reduce(0) { $0 + $1.plain } }
  var storedBytes: Int64 { committed.values.reduce(0) { $0 + $1.stored } }

  /// Reads the bytes already stored for a job without opening the key.
  static func committedBytes(assetDir: URL) -> Int64 {
    guard let data = try? Data(contentsOf: assetDir.appendingPathComponent("progress.json")),
      let saved = try? JSONDecoder().decode(Saved.self, from: data)
    else { return 0 }
    return saved.committed.reduce(0) { $0 + ($1.count == 3 ? $1[1] : 0) }
  }

  private func load() -> Bool {
    guard let data = try? Data(contentsOf: progressFile), let saved = try? JSONDecoder().decode(Saved.self, from: data),
      let wrapped = Data(base64Encoded: saved.wrappedKey), let key = try? wrapper.unwrap(wrapped)
    else { return false }
    wrappedKey = wrapped
    contentKey = key
    fingerprint = saved.fingerprint
    committed = [:]
    for e in saved.committed where e.count == 3 {
      let index = Int(e[0])
      // Only trust entries whose file is really there with the recorded size.
      if Files.size(AssetStore.segmentFile(assetDir, index)) == e[2] {
        committed[index] = Entry(plain: e[1], stored: e[2])
      }
    }
    removeUnjournaled()
    return true
  }

  private func startFresh() throws {
    for f in Files.contents(assetDir) { Files.delete(f) }
    contentKey = HlsCrypto.randomBytes(16)
    wrappedKey = try wrapper.wrap(contentKey)
    committed = [:]
    fingerprint = nil
    try persist()
  }

  /// Anything on disk beyond the journal (a torn commit) goes.
  private func removeUnjournaled() {
    for f in Files.contents(assetDir) {
      let name = f.lastPathComponent
      guard name.hasPrefix("seg-"), name.hasSuffix(".ts.enc"),
        let n = Int(name.dropFirst(4).dropLast(7))
      else { continue }
      if committed[n] == nil { Files.delete(f) }
    }
  }

  /// Forgets every committed segment (and deletes their files); keeps the content key.
  func reset() throws {
    committed = [:]
    fingerprint = nil
    removeUnjournaled()
    try persist()
  }

  func persist() throws {
    let saved = Saved(
      wrappedKey: wrappedKey.base64EncodedString(), fingerprint: fingerprint,
      committed: committed.keys.sorted().map { [Int64($0), committed[$0]!.plain, committed[$0]!.stored] })
    try Files.writeAtomic(progressFile, try JSONEncoder().encode(saved))
  }

  /// Decrypts `staged` (when the source was AES-128) and re-encrypts it into
  /// `seg-<index>.ts.enc` with the content key and the IV for `sequence`.
  /// `range` selects bytes of the staged file (a server that ignored Range).
  /// Records the segment in the journal. Returns the SHA-256 of the plain segment.
  @discardableResult
  func commit(
    index: Int, staged: URL, range: Range<Int64>?, sourceKey: Data?, sourceIv: Data?, sequence: Int64,
    cancelled: () throws -> Void = {}
  ) throws -> String {
    let target = AssetStore.segmentFile(assetDir, index)
    let tmp = assetDir.appendingPathComponent(target.lastPathComponent + ".tmp")
    defer { Files.delete(tmp) }
    FileManager.default.createFile(atPath: tmp.path, contents: nil, attributes: Files.attributes)
    var plain: Int64 = 0
    var sha = SHA256()
    let input = try FileHandle(forReadingFrom: staged)
    defer { try? input.close() }
    let output = try FileHandle(forWritingTo: tmp)
    defer { try? output.close() }
    let dec = try sourceKey.map { try CBCCryptor(encrypt: false, key: $0, iv: sourceIv ?? HlsCrypto.iv(forSequence: sequence)) }
    let enc = try CBCCryptor(encrypt: true, key: contentKey, iv: HlsCrypto.iv(forSequence: sequence))

    func emit(_ plainChunk: Data) throws {
      if plainChunk.isEmpty { return }
      plain += Int64(plainChunk.count)
      sha.update(data: plainChunk)
      let e = try enc.update(plainChunk)
      if !e.isEmpty { try output.write(contentsOf: e) }
    }

    var offset = range?.lowerBound ?? 0
    let limit = range?.upperBound ?? Int64.max
    try input.seek(toOffset: UInt64(offset))
    var raw: Int64 = 0
    while offset < limit {
      try cancelled()
      let want = Int(min(64 * 1024, limit - offset))
      guard let chunk = try input.read(upToCount: want), !chunk.isEmpty else { break }
      offset += Int64(chunk.count)
      raw += Int64(chunk.count)
      try emit(dec == nil ? chunk : try dec!.update(chunk))
    }
    if raw == 0 { throw InvalidSegmentError(reason: "empty segment") }
    if let r = range, raw != r.upperBound - r.lowerBound { throw InvalidSegmentError(reason: "short body") }
    if let d = dec {
      if raw % 16 != 0 { throw InvalidSegmentError(reason: "bad ciphertext length") }
      try emit(try d.finish())
    }
    let tail = try enc.finish()
    if !tail.isEmpty { try output.write(contentsOf: tail) }
    try output.synchronize()
    try output.close()
    try Files.rename(tmp, target)
    let shaHex = sha.finalize().map { String(format: "%02x", $0) }.joined()
    committed[index] = Entry(plain: plain, stored: Files.size(target))
    if fingerprint != nil && fingerprint?.probeSha == nil {
      fingerprint?.probeIndex = index
      fingerprint?.probeSha = shaHex
    }
    try persist()
    return shaHex
  }

  /// Writes `asset.json`: from now on the asset is complete.
  func finish(id: String, durations: [Double], mediaSequence: Int64, expiresInMs: Int64?, now: Int64) throws {
    guard durations.count == committed.count, !durations.isEmpty else {
      throw DownloadError("internal", "segment count mismatch")
    }
    var segs: [Asset.Segment] = []
    for (i, d) in durations.enumerated() {
      guard let e = committed[i] else { throw DownloadError("internal", "segment \(i) missing") }
      segs.append(Asset.Segment(duration: d, size: e.stored))
    }
    let asset = Asset(
      id: id, wrappedKey: wrappedKey, createdAt: now, expiresAt: expiresInMs.map { now + $0 },
      mediaSequence: mediaSequence, segments: segs)
    try Files.writeAtomic(assetDir.appendingPathComponent(AssetStore.assetFile), try JSONEncoder().encode(asset))
  }
}
