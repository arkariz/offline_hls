import XCTest

@testable import offline_hls

final class EncryptedHlsOutputTests: XCTestCase {
  private var dir: URL!
  private let wrapper = FakeKeyWrapper()

  override func setUp() { dir = makeTempDir().appendingPathComponent("asset") }
  override func tearDown() { try? FileManager.default.removeItem(at: dir.deletingLastPathComponent()) }

  private func stage(_ data: Data, name: String = "staged.bin") -> URL {
    let u = dir.deletingLastPathComponent().appendingPathComponent(name)
    try! data.write(to: u)
    return u
  }

  func testRoundTripUsesTheSequenceNumberAsIv() throws {
    let out = try EncryptedHlsOutput(assetDir: dir, wrapper: wrapper)
    out.fingerprint = StreamFingerprint(urlHash: "h", segmentCount: 2, totalDuration: 4, mediaSequence: 100)
    let plain0 = pseudoRandomBytes(10_001, seed: 1)
    let plain1 = pseudoRandomBytes(300, seed: 2)
    // Out of order on purpose.
    try out.commit(index: 1, staged: stage(plain1), range: nil, sourceKey: nil, sourceIv: nil, sequence: 101)
    try out.commit(index: 0, staged: stage(plain0), range: nil, sourceKey: nil, sourceIv: nil, sequence: 100)

    let key = try wrapper.unwrap(out.wrappedKey)
    for (i, (plain, seq)) in [(plain0, Int64(100)), (plain1, Int64(101))].enumerated() {
      let stored = try Data(contentsOf: AssetStore.segmentFile(dir, i))
      XCTAssertNotEqual(stored.prefix(64), plain.prefix(64))
      XCTAssertEqual(try cbc(stored, key: key, iv: HlsCrypto.iv(forSequence: seq), encrypt: false), plain)
      XCTAssertEqual(out.committed[i]?.plain, Int64(plain.count))
      XCTAssertEqual(out.committed[i]?.stored, Int64(stored.count))
    }
    // The wrapped key is not the key.
    XCTAssertNotEqual(out.wrappedKey, key)
    XCTAssertNil(try? FileManager.default.contentsOfDirectory(atPath: dir.path).first { $0.hasSuffix(".tmp") })
  }

  func testSourceAes128IsDecryptedBeforeReencrypting() throws {
    let out = try EncryptedHlsOutput(assetDir: dir, wrapper: wrapper)
    out.fingerprint = StreamFingerprint(urlHash: "h", segmentCount: 1, totalDuration: 2, mediaSequence: 5)
    let sourceKey = pseudoRandomBytes(16, seed: 9)
    let plain = pseudoRandomBytes(5_000, seed: 3)
    let sourceIv = Data((0..<16).map { UInt8(255 - $0) })
    let cipher = try cbc(plain, key: sourceKey, iv: sourceIv, encrypt: true)
    let sha = try out.commit(index: 0, staged: stage(cipher), range: nil, sourceKey: sourceKey, sourceIv: sourceIv, sequence: 5)
    XCTAssertEqual(sha, HlsCrypto.sha256Hex(plain))
    let stored = try Data(contentsOf: AssetStore.segmentFile(dir, 0))
    let key = try wrapper.unwrap(out.wrappedKey)
    XCTAssertEqual(try cbc(stored, key: key, iv: HlsCrypto.iv(forSequence: 5), encrypt: false), plain)
  }

  func testBadCiphertextIsRejectedAndNothingIsKept() throws {
    let out = try EncryptedHlsOutput(assetDir: dir, wrapper: wrapper)
    let src = pseudoRandomBytes(16, seed: 9)
    XCTAssertThrowsError(try out.commit(index: 0, staged: stage(Data(repeating: 1, count: 17)), range: nil, sourceKey: src, sourceIv: nil, sequence: 0)) {
      XCTAssertTrue($0 is InvalidSegmentError)
    }
    XCTAssertThrowsError(try out.commit(index: 0, staged: stage(Data()), range: nil, sourceKey: nil, sourceIv: nil, sequence: 0))
    XCTAssertTrue(out.committed.isEmpty)
    XCTAssertFalse(FileManager.default.fileExists(atPath: AssetStore.segmentFile(dir, 0).path))
  }

  func testRangeSlicesAServerThatIgnoredRange() throws {
    let out = try EncryptedHlsOutput(assetDir: dir, wrapper: wrapper)
    let whole = pseudoRandomBytes(1_000, seed: 4)
    try out.commit(index: 0, staged: stage(whole), range: 100..<400, sourceKey: nil, sourceIv: nil, sequence: 0)
    let key = try wrapper.unwrap(out.wrappedKey)
    let stored = try Data(contentsOf: AssetStore.segmentFile(dir, 0))
    XCTAssertEqual(try cbc(stored, key: key, iv: HlsCrypto.iv(forSequence: 0), encrypt: false), whole.subdata(in: 100..<400))
  }

  func testJournalSurvivesReopenAndDropsTornSegments() throws {
    var out: EncryptedHlsOutput? = try EncryptedHlsOutput(assetDir: dir, wrapper: wrapper)
    out?.fingerprint = StreamFingerprint(urlHash: "h", segmentCount: 3, totalDuration: 6, mediaSequence: 0)
    try out?.commit(index: 2, staged: stage(pseudoRandomBytes(100, seed: 1)), range: nil, sourceKey: nil, sourceIv: nil, sequence: 2)
    let wrapped = out?.wrappedKey
    out = nil
    // A segment file that the journal does not know (a commit torn by a kill) and a leftover temp file.
    try Data([1, 2, 3]).write(to: AssetStore.segmentFile(dir, 0))
    try Data([1]).write(to: dir.appendingPathComponent("seg-1.ts.enc.tmp"))

    let again = try EncryptedHlsOutput(assetDir: dir, wrapper: wrapper)
    XCTAssertEqual(Array(again.committed.keys), [2])
    XCTAssertEqual(again.wrappedKey, wrapped)
    XCTAssertEqual(again.fingerprint?.urlHash, "h")
    XCTAssertFalse(FileManager.default.fileExists(atPath: AssetStore.segmentFile(dir, 0).path))
    XCTAssertEqual(EncryptedHlsOutput.committedBytes(assetDir: dir), 100)
  }

  func testUnopenableKeyStartsOver() throws {
    var out: EncryptedHlsOutput? = try EncryptedHlsOutput(assetDir: dir, wrapper: wrapper)
    try out?.commit(index: 0, staged: stage(pseudoRandomBytes(50, seed: 1)), range: nil, sourceKey: nil, sourceIv: nil, sequence: 0)
    out = nil
    // The same wrapper still opens the key: the segment is kept.
    XCTAssertEqual(try EncryptedHlsOutput(assetDir: dir, wrapper: wrapper).committed.count, 1)
    // The master key is gone: the old segments are useless, so they are dropped.
    let lost = FakeKeyWrapper()
    lost.broken = true
    let restarted = try EncryptedHlsOutput(assetDir: dir, wrapper: lost)
    XCTAssertTrue(restarted.committed.isEmpty)
    XCTAssertFalse(FileManager.default.fileExists(atPath: AssetStore.segmentFile(dir, 0).path))
  }
}
