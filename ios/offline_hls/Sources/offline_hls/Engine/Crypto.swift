import CommonCrypto
import CryptoKit
import Foundation

enum HlsCrypto {
  /// The HLS default IV: the media sequence number as a 16-byte big-endian integer.
  static func iv(forSequence sequence: Int64) -> Data {
    var out = [UInt8](repeating: 0, count: 16)
    var s = UInt64(bitPattern: sequence)
    for i in stride(from: 15, through: 8, by: -1) {
      out[i] = UInt8(s & 0xff)
      s >>= 8
    }
    return Data(out)
  }

  static func sha256Hex(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }

  static func randomBytes(_ count: Int) -> Data {
    var d = Data(count: count)
    let status = d.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, count, $0.baseAddress!) }
    precondition(status == errSecSuccess, "SecRandomCopyBytes failed")
    return d
  }
}

/// Streaming AES-128-CBC with PKCS7 padding (CommonCrypto).
final class CBCCryptor {
  private var ref: CCCryptorRef?

  init(encrypt: Bool, key: Data, iv: Data) throws {
    guard key.count == 16, iv.count == 16 else { throw InvalidSegmentError(reason: "bad key or iv length") }
    let status = key.withUnsafeBytes { k in
      iv.withUnsafeBytes { v in
        CCCryptorCreate(
          CCOperation(encrypt ? kCCEncrypt : kCCDecrypt), CCAlgorithm(kCCAlgorithmAES),
          CCOptions(kCCOptionPKCS7Padding), k.baseAddress, key.count, v.baseAddress, &ref)
      }
    }
    guard status == kCCSuccess else { throw InvalidSegmentError(reason: "cryptor init \(status)") }
  }

  deinit { if let r = ref { CCCryptorRelease(r) } }

  func update(_ input: Data) throws -> Data {
    if input.isEmpty { return Data() }
    var out = Data(count: CCCryptorGetOutputLength(ref, input.count, false))
    var moved = 0
    let outCount = out.count
    let status = input.withUnsafeBytes { i in
      out.withUnsafeMutableBytes { o in
        CCCryptorUpdate(ref, i.baseAddress, input.count, o.baseAddress, outCount, &moved)
      }
    }
    guard status == kCCSuccess else { throw InvalidSegmentError(reason: "cryptor update \(status)") }
    out.removeSubrange(moved...)
    return out
  }

  func finish() throws -> Data {
    var out = Data(count: CCCryptorGetOutputLength(ref, 0, true))
    var moved = 0
    let outCount = out.count
    let status = out.withUnsafeMutableBytes { o in
      CCCryptorFinal(ref, o.baseAddress, outCount, &moved)
    }
    guard status == kCCSuccess else { throw InvalidSegmentError(reason: "decrypt failed") }
    out.removeSubrange(moved...)
    return out
  }
}
