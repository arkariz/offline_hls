import Foundation

/// The per-process engine: stores, download engine, network monitor, loopback
/// server. Shared by every Flutter engine that attaches the plugin, and created
/// as soon as the first one does, which also reattaches to downloads that kept
/// running in the background session.
final class EngineRuntime: @unchecked Sendable {
  static let shared = EngineRuntime()

  let hub = StatusHub()
  let store: JobStore
  let assets: AssetStore
  let engine: DownloadEngine
  private(set) var monitor: NetworkMonitor!

  private let lock = NSLock()
  private var server: LoopbackServer?
  private var completionHandler: (() -> Void)?
  private var eventsFinished = false

  static var sessionIdentifier: String { "offline_hls." + (Bundle.main.bundleIdentifier ?? "app") }

  private init() {
    let base = (try? FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true))
      ?? FileManager.default.temporaryDirectory
    let jobsRoot = base.appendingPathComponent("offline_hls_jobs", isDirectory: true)
    let assetsRoot = base.appendingPathComponent("offline_hls_assets", isDirectory: true)
    try? Files.makeRoot(jobsRoot)
    try? Files.makeRoot(assetsRoot)

    assets = AssetStore(root: assetsRoot, wrapper: KeychainKeyWrapper())
    let hub = self.hub
    store = JobStore(
      root: jobsRoot,
      // Never the stored outputPath: the data container's path can change between launches.
      existingBytes: { key in
        EncryptedHlsOutput.committedBytes(assetDir: assetsRoot.appendingPathComponent(key, isDirectory: true))
      },
      outputDir: { key in assetsRoot.appendingPathComponent(key, isDirectory: true) },
      sink: { hub.emit($0) })

    var allowLocalHttp = false
    #if DEBUG
      allowLocalHttp = true
    #endif
    var cfg = EngineConfig(rules: HttpRules(allowLocalHttp: allowLocalHttp), makeSession: { _ in URLSession.shared })
    cfg.makeSession = { delegate in
      let c = URLSessionConfiguration.background(withIdentifier: EngineRuntime.sessionIdentifier)
      c.sessionSendsLaunchEvents = true
      c.isDiscretionary = false
      c.waitsForConnectivity = true
      c.httpMaximumConnectionsPerHost = 4
      c.httpCookieStorage = nil
      c.httpShouldSetCookies = false
      c.urlCache = nil
      c.requestCachePolicy = .reloadIgnoringLocalCacheData
      let queue = OperationQueue()
      queue.maxConcurrentOperationCount = 1
      return URLSession(configuration: c, delegate: delegate, delegateQueue: queue)
    }
    // The network closure needs the monitor, which needs the engine: bridge through a box.
    let box = NetworkBox()
    cfg.network = { box.monitor?.isSatisfied ?? true }
    engine = DownloadEngine(store: store, assets: assets, config: cfg)

    engine.delegate.onBackgroundEventsFinished = { [unowned self] in self.backgroundEventsFinished() }
    let store = self.store
    let engine = self.engine
    let box2 = box
    let monitor = NetworkMonitor { _ in
      Task {
        // Running jobs first, so refreshIdle below sees them as running and leaves them alone.
        await engine.networkChanged()
        // While the app runs, waiting jobs move between queued and waitingNetwork.
        let ok = box2.monitor?.isSatisfied ?? true
        store.refreshIdle(ok ? .queued : .waitingNetwork)
        engine.kickAll()
      }
    }
    box.monitor = monitor
    self.monitor = monitor
    monitor.start()
    engine.kickAll()
  }

  private final class NetworkBox: @unchecked Sendable {
    var monitor: NetworkMonitor?
  }

  var idlePhase: HlsJobPhase { monitor.isSatisfied ? .queued : .waitingNetwork }

  // MARK: background session

  /// The system relaunched the app for finished background downloads; `handler`
  /// must be called once the session has delivered them all.
  func setBackgroundCompletionHandler(_ handler: @escaping () -> Void) {
    let callNow = lock.withLock { () -> Bool in
      if eventsFinished {
        eventsFinished = false
        return true
      }
      completionHandler = handler
      return false
    }
    if callNow { DispatchQueue.main.async(execute: handler) }
  }

  private func backgroundEventsFinished() {
    let handler = lock.withLock { () -> (() -> Void)? in
      guard let h = completionHandler else {
        eventsFinished = true
        return nil
      }
      completionHandler = nil
      return h
    }
    if let h = handler { DispatchQueue.main.async(execute: h) }
  }

  // MARK: playback server

  func startServer() throws -> LoopbackServer {
    try lock.withLock {
      if let s = server, s.isRunning { return s }
      let s = try LoopbackServer(store: assets)
      server = s
      return s
    }
  }

  func stopServer() {
    lock.withLock {
      server?.stop()
      server = nil
    }
  }
}
