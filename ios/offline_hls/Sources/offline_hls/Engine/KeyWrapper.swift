import CryptoKit
import Foundation
import Security

/// Protects a content key so it can be stored. The wrapped form is all that is
/// ever written to disk. Behind a protocol so tests can use a fake.
protocol KeyWrapper {
  func wrap(_ key: Data) throws -> Data

  /// Throws if `wrapped` cannot be opened (for example the master key is gone).
  func unwrap(_ wrapped: Data) throws -> Data
}

/// AES-256-GCM with a 256-bit master key kept in the Keychain
/// (`kSecClassGenericPassword`, service `offline_hls`, account
/// `offline_hls_master`, accessible after first unlock, this device only, not
/// synced). The wrapped form is `nonce (12 bytes) || ciphertext || tag (16 bytes)`,
/// the same layout as the Android wrapper.
final class KeychainKeyWrapper: KeyWrapper {
  static let service = "offline_hls"
  static let account = "offline_hls_master"

  struct KeychainError: Error { let status: OSStatus }

  private let service: String
  private let account: String
  private let lock = NSLock()
  private var cached: SymmetricKey?

  init(service: String = KeychainKeyWrapper.service, account: String = KeychainKeyWrapper.account) {
    self.service = service
    self.account = account
  }

  func wrap(_ key: Data) throws -> Data {
    let sealed = try AES.GCM.seal(key, using: try masterKey())
    guard let combined = sealed.combined else { throw KeychainError(status: errSecParam) }
    return combined
  }

  func unwrap(_ wrapped: Data) throws -> Data {
    let box = try AES.GCM.SealedBox(combined: wrapped)
    return try AES.GCM.open(box, using: try masterKey())
  }

  /// Removes the master key; for tests.
  func deleteMasterKey() {
    lock.lock()
    defer { lock.unlock() }
    cached = nil
    SecItemDelete(baseQuery() as CFDictionary)
  }

  private func baseQuery() -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account,
      kSecAttrSynchronizable as String: false,
    ]
  }

  private func masterKey() throws -> SymmetricKey {
    lock.lock()
    defer { lock.unlock() }
    if let k = cached { return k }
    var query = baseQuery()
    query[kSecReturnData as String] = true
    query[kSecMatchLimit as String] = kSecMatchLimitOne
    var item: CFTypeRef?
    let status = SecItemCopyMatching(query as CFDictionary, &item)
    if status == errSecSuccess, let data = item as? Data, data.count == 32 {
      let k = SymmetricKey(data: data)
      cached = k
      return k
    }
    if status != errSecItemNotFound && status != errSecSuccess { throw KeychainError(status: status) }
    let fresh = HlsCrypto.randomBytes(32)
    var add = baseQuery()
    add[kSecValueData as String] = fresh
    add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
    var addStatus = SecItemAdd(add as CFDictionary, nil)
    if addStatus == errSecDuplicateItem {
      // An item exists but was unreadable above (wrong size): replace it.
      SecItemDelete(baseQuery() as CFDictionary)
      addStatus = SecItemAdd(add as CFDictionary, nil)
    }
    guard addStatus == errSecSuccess else { throw KeychainError(status: addStatus) }
    let k = SymmetricKey(data: fresh)
    cached = k
    return k
  }
}
