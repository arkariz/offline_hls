import Foundation
import Network

/// Follows the default network path and reports whether a suitable network exists,
/// so a waiting job can show `queued` or `waitingNetwork` while the app runs.
final class NetworkMonitor: @unchecked Sendable {
  private let monitor = NWPathMonitor()
  private let queue = DispatchQueue(label: "offline_hls.network")
  private let lock = NSLock()
  private var satisfied = true
  private let onChange: (Bool) -> Void

  /// Optimistic until the first path update arrives.
  var isSatisfied: Bool { lock.withLock { satisfied } }

  init(onChange: @escaping (Bool) -> Void) {
    self.onChange = onChange
  }

  func start() {
    monitor.pathUpdateHandler = { [weak self] path in
      guard let self = self else { return }
      let ok = path.status == .satisfied
      let changed = self.lock.withLock { () -> Bool in
        defer { self.satisfied = ok }
        return self.satisfied != ok
      }
      // Also report the first update, so the stored phases match the real network at launch.
      if changed || !self.reportedFirst {
        self.reportedFirst = true
        self.onChange(ok)
      }
    }
    monitor.start(queue: queue)
  }

  func stop() { monitor.cancel() }

  private var reportedFirst = false
}
