import XCTest

@testable import offline_hls

// The engine tests live in the files next to this one. They run inside the
// Runner app on a simulator:
//   xcodebuild test -workspace Runner.xcworkspace -scheme Runner -destination '...'

final class JobStoreTests: XCTestCase {
  private var root: URL!
  private var events: [HlsJobStatus] = []

  override func setUp() { root = makeTempDir() }
  override func tearDown() { try? FileManager.default.removeItem(at: root) }

  private func makeStore() -> JobStore {
    JobStore(root: root, existingBytes: { _ in 7 }, sink: { [unowned self] in self.events.append($0) })
  }

  private func spec(_ id: String = "a") -> JobSpec {
    JobSpec(id: id, url: "https://e.test/a.m3u8", headers: ["X": "y"], outputPath: "/tmp/x", kind: .encryptedHls, expiresInMs: 5)
  }

  func testBeginPersistsSpecAndStatusAndEmits() throws {
    let s = makeStore()
    try s.begin(spec(), phase: .waitingNetwork)
    XCTAssertEqual(s.statusOf("a")?.phase, .waitingNetwork)
    XCTAssertEqual(s.statusOf("a")?.receivedBytes, 7)
    XCTAssertEqual(events.map(\.phase), [.waitingNetwork])
    // A second store over the same directory (a new process) sees the same job.
    let again = makeStore()
    XCTAssertEqual(again.readSpec("a"), spec())
    XCTAssertEqual(again.listStatuses().map(\.id), ["a"])
  }

  func testGenerationRejectsLateWrites() throws {
    let s = makeStore()
    try s.begin(spec())
    let key = JobStore.keyOf("a")
    let token = s.gen(key: key)
    var st = s.statusOf("a")!
    st.phase = .downloading
    XCTAssertTrue(s.write(key: key, token: token, status: st, persist: false))
    XCTAssertTrue(s.pause("a"))
    XCTAssertEqual(s.statusOf("a")?.phase, .paused)
    st.phase = .downloading
    XCTAssertFalse(s.write(key: key, token: token, status: st, persist: true), "a late write after pause is rejected")
    XCTAssertEqual(s.statusOf("a")?.phase, .paused)
  }

  func testResumeWithNewUrlAndRefreshIdle() throws {
    let s = makeStore()
    try s.begin(spec())
    s.pause("a")
    XCTAssertNotNil(s.resume("a", phase: .waitingNetwork, newUrl: "https://e.test/b.m3u8"))
    XCTAssertEqual(s.readSpec("a")?.url, "https://e.test/b.m3u8")
    XCTAssertEqual(s.refreshIdle(.queued), 1)
    XCTAssertEqual(s.refreshIdle(.queued), 0)
    XCTAssertNil(s.resume("unknown"))
  }

  func testRemoveDeletesEverythingAndStaysQuiet() throws {
    let s = makeStore()
    try s.begin(spec())
    let before = events.count
    s.remove("a")
    XCTAssertNil(s.statusOf("a"))
    XCTAssertEqual(events.count, before)
    XCTAssertTrue(s.listStatuses().isEmpty)
  }

  func testFinishKeepsOnlyTheStatusRecord() throws {
    let s = makeStore()
    try s.begin(spec())
    let key = JobStore.keyOf("a")
    try Data([1]).write(to: s.dir("a").appendingPathComponent("plan.json"))
    XCTAssertTrue(s.finish(key: key, token: s.gen(key: key)))
    XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: s.dir("a").path), ["status.json"])
  }
}
