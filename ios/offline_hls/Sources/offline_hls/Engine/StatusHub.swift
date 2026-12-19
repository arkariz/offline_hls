import Foundation

/// Fans job status out to every `statusStream` subscriber. One hub per process;
/// it lives even when the Flutter UI is gone.
final class StatusHub: @unchecked Sendable {
  private let lock = NSLock()
  private var subscribers: [UUID: AsyncThrowingStream<HlsJobStatus, Error>.Continuation] = [:]

  func emit(_ status: HlsJobStatus) {
    let subs = lock.withLock { Array(subscribers.values) }
    for c in subs { c.yield(status) }
  }

  func stream() -> AsyncThrowingStream<HlsJobStatus, Error> {
    AsyncThrowingStream(HlsJobStatus.self, bufferingPolicy: .bufferingNewest(256)) { continuation in
      let id = UUID()
      self.lock.withLock { self.subscribers[id] = continuation }
      continuation.onTermination = { [weak self] _ in
        self?.lock.withLock { _ = self?.subscribers.removeValue(forKey: id) }
      }
    }
  }
}
