import Foundation

struct HlsKey: Equatable {
  let uri: String
  let iv: Data?
}

struct HlsMap: Equatable {
  let uri: String
  let offset: Int64?
  let length: Int64?
}

/// `offset`/`length` nil means the whole file. `key` nil means not encrypted.
struct HlsSegment: Equatable {
  let uri: String
  let duration: Double
  let offset: Int64?
  let length: Int64?
  let key: HlsKey?
  let sequence: Int64

  /// The explicit IV, or the media sequence number as a 128-bit big-endian integer.
  func iv() -> Data {
    key?.iv ?? HlsCrypto.iv(forSequence: sequence)
  }
}

enum HlsParsed {
  case master(bestUri: String)
  case media(segments: [HlsSegment], map: HlsMap?)
}

/// HLS playlist parser; pure, no network.
enum HlsPlaylist {
  static func parse(_ rawText: String, baseUrl: String) throws -> HlsParsed {
    var text = rawText
    if text.hasPrefix("\u{FEFF}") { text.removeFirst() }
    guard text.hasPrefix("#EXTM3U") else { throw DownloadError("unexpected_content", "not a playlist") }
    guard let base = URL(string: baseUrl), base.scheme != nil else {
      throw DownloadError("unexpected_content", "bad base url")
    }

    var variants: [(Int64, String)] = []
    var segments: [HlsSegment] = []
    var map: HlsMap?
    var key: HlsKey?
    var mediaSeq: Int64 = 0
    var endList = false
    var pendingBandwidth: Int64?
    var pendingDuration: Double?
    var pendingRange: (length: Int64, offset: Int64?)?
    // End of the last sub-range, for BYTERANGE entries that omit the offset.
    var lastRangeUri: String?
    var lastRangeEnd: Int64 = 0

    for rawLine in text.split(whereSeparator: { $0.isNewline }) {
      let line = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
      if line.isEmpty { continue }
      if !line.hasPrefix("#") {
        let uri = try resolve(base, line)
        if let bw = pendingBandwidth {
          variants.append((bw, uri))
          pendingBandwidth = nil
        } else if let dur = pendingDuration {
          var off: Int64?
          var len: Int64?
          if let r = pendingRange {
            let o = r.offset ?? (lastRangeUri == uri ? lastRangeEnd : 0)
            off = o
            len = r.length
            lastRangeUri = uri
            lastRangeEnd = o + r.length
          }
          segments.append(HlsSegment(uri: uri, duration: dur, offset: off, length: len, key: key, sequence: mediaSeq + Int64(segments.count)))
          pendingDuration = nil
          pendingRange = nil
        }
        continue
      }
      let colon = line.firstIndex(of: ":")
      let tag = colon.map { String(line[..<$0]) } ?? line
      let value = colon.map { String(line[line.index(after: $0)...]) } ?? ""
      switch tag {
      case "#EXT-X-STREAM-INF":
        pendingBandwidth = Int64(parseAttrs(value)["BANDWIDTH"] ?? "") ?? 0
      case "#EXTINF":
        let head = value.split(separator: ",", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? ""
        guard let d = Double(head.trimmingCharacters(in: .whitespaces)) else {
          throw DownloadError("unexpected_content", "bad EXTINF")
        }
        pendingDuration = d
      case "#EXT-X-MEDIA-SEQUENCE":
        mediaSeq = Int64(value.trimmingCharacters(in: .whitespaces)) ?? 0
      case "#EXT-X-ENDLIST":
        endList = true
      case "#EXT-X-BYTERANGE":
        pendingRange = try parseRange(value)
      case "#EXT-X-MAP":
        // An encrypted init segment is not supported; ignoring the key would corrupt the output silently.
        if key != nil { throw DownloadError("unsupported_protocol", "encrypted MAP") }
        let a = parseAttrs(value)
        guard let uri = a["URI"] else { throw DownloadError("unexpected_content", "MAP without URI") }
        let r = try a["BYTERANGE"].map { try parseRange($0) }
        let m = HlsMap(uri: try resolve(base, uri), offset: r.map { $0.offset ?? 0 }, length: r?.length)
        // A second, different init segment (or one after the first segment) is not supported.
        if let prev = map, prev != m { throw DownloadError("unsupported_protocol", "multiple MAP") }
        if map == nil && !segments.isEmpty { throw DownloadError("unsupported_protocol", "late MAP") }
        map = m
      case "#EXT-X-KEY":
        let a = parseAttrs(value)
        switch a["METHOD"]?.uppercased() {
        case "NONE":
          key = nil
        case "AES-128":
          if let fmt = a["KEYFORMAT"], fmt != "identity" { throw DownloadError("unsupported_protocol", "keyformat") }
          guard let uri = a["URI"] else { throw DownloadError("unexpected_content", "KEY without URI") }
          key = HlsKey(uri: try resolve(base, uri), iv: try a["IV"].map { try parseIv($0) })
        default:
          throw DownloadError("unsupported_protocol", "key method")
        }
      default:
        break
      }
    }

    if !variants.isEmpty && segments.isEmpty {
      // Equal bandwidth: the first one wins.
      var best = variants[0]
      for v in variants.dropFirst() where v.0 > best.0 { best = v }
      return .master(bestUri: best.1)
    }
    if !endList { throw DownloadError("unsupported_protocol", "no ENDLIST") }
    if segments.isEmpty { throw DownloadError("unexpected_content", "no segments") }
    return .media(segments: segments, map: map)
  }

  private static func resolve(_ base: URL, _ ref: String) throws -> String {
    guard let u = URL(string: ref, relativeTo: base)?.absoluteURL else {
      throw DownloadError("unexpected_content", "bad uri")
    }
    return u.absoluteString
  }

  /// "len" or "len@off".
  private static func parseRange(_ s: String) throws -> (length: Int64, offset: Int64?) {
    let at = s.contains("@")
    let parts = s.split(separator: "@", maxSplits: 1, omittingEmptySubsequences: false)
    let len = Int64(parts[0].trimmingCharacters(in: .whitespaces))
    let off: Int64? = at && parts.count > 1 ? Int64(parts[1].trimmingCharacters(in: .whitespaces)) : nil
    guard let l = len, l > 0, !(at && (off == nil || off! < 0)) else {
      throw DownloadError("unexpected_content", "bad byterange")
    }
    return (l, off)
  }

  private static func parseIv(_ s: String) throws -> Data {
    var hex = s.trimmingCharacters(in: .whitespaces)
    if hex.hasPrefix("0x") || hex.hasPrefix("0X") { hex.removeFirst(2) }
    guard !hex.isEmpty, hex.count <= 32, hex.allSatisfy({ $0.isHexDigit }) else {
      throw DownloadError("unexpected_content", "bad IV")
    }
    let padded = String(repeating: "0", count: 32 - hex.count) + hex
    var out = Data()
    var i = padded.startIndex
    while i < padded.endIndex {
      let j = padded.index(i, offsetBy: 2)
      out.append(UInt8(padded[i..<j], radix: 16)!)
      i = j
    }
    return out
  }

  static func parseAttrs(_ s: String) -> [String: String] {
    var out: [String: String] = [:]
    let chars = Array(s)
    var i = 0
    while i < chars.count {
      guard let eq = chars[i...].firstIndex(of: "=") else { break }
      let k = String(chars[i..<eq]).trimmingCharacters(in: .whitespaces).uppercased()
      let j = eq + 1
      if j < chars.count && chars[j] == "\"" {
        let end = chars[(j + 1)...].firstIndex(of: "\"") ?? chars.count
        out[k] = String(chars[(j + 1)..<end])
        i = end + 2
      } else {
        let end = chars[j...].firstIndex(of: ",") ?? chars.count
        out[k] = String(chars[j..<end]).trimmingCharacters(in: .whitespaces)
        i = end + 1
      }
    }
    return out
  }
}
