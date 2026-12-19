import XCTest

@testable import offline_hls

final class HlsPlaylistTests: XCTestCase {
  private let base = "https://example.test/v/index.m3u8"

  func testMasterPicksHighestBandwidth() throws {
    let text = """
      #EXTM3U
      #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
      low/index.m3u8
      #EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720
      high/index.m3u8
      #EXT-X-STREAM-INF:BANDWIDTH=1200000
      mid/index.m3u8
      """
    guard case .master(let best) = try HlsPlaylist.parse(text, baseUrl: base) else { return XCTFail("expected master") }
    XCTAssertEqual(best, "https://example.test/v/high/index.m3u8")
  }

  func testMediaPlaylistSegmentsAndSequence() throws {
    let text = """
      #EXTM3U
      #EXT-X-TARGETDURATION:6
      #EXT-X-MEDIA-SEQUENCE:7
      #EXTINF:6.0,
      a.ts
      #EXTINF:4.5,
      /abs/b.ts
      #EXT-X-ENDLIST
      """
    guard case .media(let segs, let map) = try HlsPlaylist.parse(text, baseUrl: base) else { return XCTFail("expected media") }
    XCTAssertNil(map)
    XCTAssertEqual(segs.map(\.uri), ["https://example.test/v/a.ts", "https://example.test/abs/b.ts"])
    XCTAssertEqual(segs.map(\.sequence), [7, 8])
    XCTAssertEqual(segs.map(\.duration), [6.0, 4.5])
    XCTAssertEqual(segs[0].iv(), HlsCrypto.iv(forSequence: 7))
  }

  func testAes128KeyLine() throws {
    let text = """
      #EXTM3U
      #EXT-X-MEDIA-SEQUENCE:3
      #EXT-X-KEY:METHOD=AES-128,URI="keys/k.bin",IV=0x000102030405060708090A0B0C0D0E0F
      #EXTINF:2,
      a.ts
      #EXT-X-KEY:METHOD=AES-128,URI="keys/k2.bin"
      #EXTINF:2,
      b.ts
      #EXT-X-KEY:METHOD=NONE
      #EXTINF:2,
      c.ts
      #EXT-X-ENDLIST
      """
    guard case .media(let segs, _) = try HlsPlaylist.parse(text, baseUrl: base) else { return XCTFail("expected media") }
    XCTAssertEqual(segs[0].key?.uri, "https://example.test/v/keys/k.bin")
    XCTAssertEqual(segs[0].iv(), Data((0..<16).map { UInt8($0) }))
    XCTAssertEqual(segs[1].iv(), HlsCrypto.iv(forSequence: 4))
    XCTAssertNil(segs[2].key)
  }

  func testSampleAesAndOtherKeyFormatsAreRejected() {
    for key in [
      "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"",
      "#EXT-X-KEY:METHOD=AES-128,URI=\"k\",KEYFORMAT=\"com.apple.streamingkeydelivery\"",
    ] {
      let text = "#EXTM3U\n\(key)\n#EXTINF:2,\na.ts\n#EXT-X-ENDLIST\n"
      XCTAssertThrowsError(try HlsPlaylist.parse(text, baseUrl: base)) {
        XCTAssertEqual(($0 as? DownloadError)?.code, "unsupported_protocol")
      }
    }
  }

  func testMapIsParsedForTheDownloaderToRefuse() throws {
    let text = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2,\na.m4s\n#EXT-X-ENDLIST\n"
    guard case .media(_, let map) = try HlsPlaylist.parse(text, baseUrl: base) else { return XCTFail("expected media") }
    XCTAssertEqual(map?.uri, "https://example.test/v/init.mp4")
    // An encrypted init segment is refused outright.
    let enc = "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2,\na.m4s\n#EXT-X-ENDLIST\n"
    XCTAssertThrowsError(try HlsPlaylist.parse(enc, baseUrl: base)) {
      XCTAssertEqual(($0 as? DownloadError)?.code, "unsupported_protocol")
    }
  }

  func testLiveAndBrokenPlaylists() {
    let live = "#EXTM3U\n#EXTINF:2,\na.ts\n"
    XCTAssertThrowsError(try HlsPlaylist.parse(live, baseUrl: base)) {
      XCTAssertEqual(($0 as? DownloadError)?.code, "unsupported_protocol")
    }
    XCTAssertThrowsError(try HlsPlaylist.parse("<html></html>", baseUrl: base)) {
      XCTAssertEqual(($0 as? DownloadError)?.code, "unexpected_content")
    }
  }

  func testByteRanges() throws {
    let text = "#EXTM3U\n#EXTINF:2,\n#EXT-X-BYTERANGE:100@0\na.ts\n#EXTINF:2,\n#EXT-X-BYTERANGE:50\na.ts\n#EXT-X-ENDLIST\n"
    guard case .media(let segs, _) = try HlsPlaylist.parse(text, baseUrl: base) else { return XCTFail("expected media") }
    XCTAssertEqual(segs[0].offset, 0)
    XCTAssertEqual(segs[0].length, 100)
    XCTAssertEqual(segs[1].offset, 100)
    XCTAssertEqual(segs[1].length, 50)
  }
}
