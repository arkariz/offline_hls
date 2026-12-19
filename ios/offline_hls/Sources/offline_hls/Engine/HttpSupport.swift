import Foundation
import Network

/// Request rules shared by playlist, key and segment fetches: scheme rules,
/// header filtering, redirects. `allowLocalHttp` is for debug builds and tests only.
struct HttpRules: Sendable {
  var allowLocalHttp: Bool
  var maxRedirects = 5

  func checkScheme(_ url: URL) throws {
    if url.scheme == "https" { return }
    let host = url.host?.lowercased()
    let local = host == "localhost" || host == "127.0.0.1"
    if url.scheme == "http" && allowLocalHttp && local { return }
    throw DownloadError("unsupported_protocol", "scheme not allowed")
  }

  /// Cookie and Authorization are only sent to `originHost`.
  func request(_ urlString: String, headers: [String: String], range: String?, originHost: String) throws -> URLRequest {
    guard let url = URL(string: urlString), url.host != nil else { throw DownloadError("unsupported_protocol", "bad url") }
    try checkScheme(url)
    var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 30)
    req.httpShouldHandleCookies = false
    let sameHost = url.host?.caseInsensitiveCompare(originHost) == .orderedSame
    for (k, v) in headers {
      if k.isEmpty || k.contains("\r") || k.contains("\n") || v.contains("\r") || v.contains("\n") { continue }
      if !sameHost && (k.caseInsensitiveCompare("cookie") == .orderedSame || k.caseInsensitiveCompare("authorization") == .orderedSame) {
        continue
      }
      req.setValue(v, forHTTPHeaderField: k)
    }
    if let r = range { req.setValue(r, forHTTPHeaderField: "Range") }
    req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
    return req
  }

  /// The request to follow for a redirect, or nil to refuse it. Credentials
  /// never follow a redirect to another host.
  func redirect(from task: URLSessionTask, to new: URLRequest, hop: Int) -> URLRequest? {
    guard hop <= maxRedirects, let url = new.url, (try? checkScheme(url)) != nil else { return nil }
    var req = new
    if url.host?.lowercased() != task.originalRequest?.url?.host?.lowercased() {
      req.setValue(nil, forHTTPHeaderField: "Cookie")
      req.setValue(nil, forHTTPHeaderField: "Authorization")
    }
    return req
  }
}

/// How an HTTP status is handled.
enum HttpOutcome: Equatable {
  case ok
  /// 401, 403, 404, 410: the URL is no longer valid.
  case urlExpired
  /// 429 and 5xx: try again.
  case retry
  /// Any other status.
  case other

  init(status: Int) {
    switch status {
    case 200, 206: self = .ok
    case 401, 403, 404, 410: self = .urlExpired
    case 429, 500...599: self = .retry
    default: self = .other
    }
  }
}

/// Redirect handling for one foreground request.
private final class RedirectGuard: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
  let rules: HttpRules
  private var hops = 0

  init(_ rules: HttpRules) { self.rules = rules }

  func urlSession(
    _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
  ) {
    hops += 1
    completionHandler(rules.redirect(from: task, to: request, hop: hops))
  }
}

/// Small foreground fetches (playlists, keys, the first segment of a new URL).
struct HttpFetcher {
  let session: URLSession
  let rules: HttpRules

  /// Returns the body and the final response. Statuses other than 200/206 are
  /// translated: `url_expired`, a retryable `URLError`, or `network`.
  func get(
    _ url: String, headers: [String: String], range: String? = nil, originHost: String, maxBytes: Int
  ) async throws -> (Data, HTTPURLResponse) {
    let req = try rules.request(url, headers: headers, range: range, originHost: originHost)
    let (bytes, response) = try await session.bytes(for: req, delegate: RedirectGuard(rules))
    guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
    switch HttpOutcome(status: http.statusCode) {
    case .ok: break
    case .urlExpired: throw DownloadError("url_expired")
    case .retry: throw URLError(.badServerResponse)
    case .other: throw DownloadError("network", "http \(http.statusCode)")
    }
    var data = Data()
    for try await b in bytes {
      data.append(b)
      if data.count > maxBytes { throw DownloadError("unexpected_content", "body too large") }
    }
    if http.expectedContentLength >= 0 && Int64(data.count) < http.expectedContentLength && range == nil {
      throw URLError(.networkConnectionLost)
    }
    return (data, http)
  }
}
