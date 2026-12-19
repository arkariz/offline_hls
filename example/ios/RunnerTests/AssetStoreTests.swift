import XCTest

@testable import offline_hls

final class AssetStoreTests: XCTestCase {
  private var root: URL!
  private var now: Int64 = 1_000
  private var store: AssetStore!

  override func setUp() {
    root = makeTempDir()
    store = AssetStore(root: root, wrapper: FakeKeyWrapper(), clock: { [unowned self] in self.now })
  }

  override func tearDown() { try? FileManager.default.removeItem(at: root) }

  private func writeAsset(_ id: String, expiresAt: Int64?) throws {
    let dir = store.dir(id)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let a = Asset(
      id: id, wrappedKey: Data([1, 2, 3]), createdAt: 500, expiresAt: expiresAt, mediaSequence: 9,
      segments: [Asset.Segment(duration: 2.5, size: 32), Asset.Segment(duration: 1, size: 48)])
    try JSONEncoder().encode(a).write(to: dir.appendingPathComponent("asset.json"))
    try Data(count: 32).write(to: AssetStore.segmentFile(dir, 0))
    try Data(count: 48).write(to: AssetStore.segmentFile(dir, 1))
  }

  func testDirectoryNameIsTheSha256OfTheId() {
    XCTAssertEqual(store.dir("abc").lastPathComponent, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
  }

  func testStates() throws {
    XCTAssertEqual(store.state("a"), .missing)
    try FileManager.default.createDirectory(at: store.dir("a"), withIntermediateDirectories: true)
    XCTAssertEqual(store.state("a"), .incomplete)
    try writeAsset("a", expiresAt: 2_000)
    XCTAssertEqual(store.state("a"), .ready)
    now = 2_000
    XCTAssertEqual(store.state("a"), .expired)
    XCTAssertTrue(store.isExpired(store.get("a")!))
    try writeAsset("b", expiresAt: nil)
    now = Int64.max / 2
    XCTAssertEqual(store.state("b"), .ready)
  }

  func testAssetJsonHasTheAndroidFields() throws {
    try writeAsset("a", expiresAt: nil)
    let json = try JSONSerialization.jsonObject(with: Data(contentsOf: store.dir("a").appendingPathComponent("asset.json"))) as! [String: Any]
    XCTAssertEqual(Set(json.keys), ["schemaVersion", "id", "wrappedKey", "createdAt", "expiresAt", "mediaSequence", "segments"])
    XCTAssertTrue(json["expiresAt"] is NSNull)
    XCTAssertEqual(json["wrappedKey"] as? String, Data([1, 2, 3]).base64EncodedString())
    let segs = json["segments"] as! [[String: Any]]
    XCTAssertEqual(Set(segs[0].keys), ["duration", "size"])
    XCTAssertEqual(store.get("a")?.sizeBytes, 80)
  }

  func testListSkipsIncompleteAndExpiredMarkers() throws {
    try writeAsset("a", expiresAt: nil)
    try FileManager.default.createDirectory(at: store.dir("half"), withIntermediateDirectories: true)
    try writeAsset("gone", expiresAt: nil)
    store.expire("gone")
    XCTAssertEqual(store.list().map(\.id), ["a"])
  }

  func testExpireLeavesOnlyTheMarkerAndStaysExpired() throws {
    try writeAsset("a", expiresAt: 1_500)
    now = 1_500
    store.expire("a")
    let left = try FileManager.default.contentsOfDirectory(atPath: store.dir("a").path)
    XCTAssertEqual(left, ["expired"])
    XCTAssertEqual(store.state("a"), .expired)
    XCTAssertTrue(store.isTombstone(store.dir("a")))
    XCTAssertNil(store.get("a"))
    // Only removal (or saving the id again) clears it.
    store.remove("a")
    XCTAssertEqual(store.state("a"), .missing)
  }

  func testKeychainWrapperRoundTrip() throws {
    let service = "offline_hls_test_" + UUID().uuidString
    let w = KeychainKeyWrapper(service: service, account: "master")
    defer { w.deleteMasterKey() }
    let key = pseudoRandomBytes(16, seed: 3)
    let wrapped = try w.wrap(key)
    XCTAssertEqual(wrapped.count, 12 + 16 + 16)
    XCTAssertNotEqual(wrapped.suffix(32).prefix(16), key)
    XCTAssertEqual(try w.unwrap(wrapped), key)
    // A second wrapper over the same Keychain item opens it too (the key is persistent, not per instance).
    XCTAssertEqual(try KeychainKeyWrapper(service: service, account: "master").unwrap(wrapped), key)
    // Another master key cannot open it.
    let other = KeychainKeyWrapper(service: "offline_hls_test_" + UUID().uuidString, account: "master")
    defer { other.deleteMasterKey() }
    XCTAssertThrowsError(try other.unwrap(wrapped))
  }
}
