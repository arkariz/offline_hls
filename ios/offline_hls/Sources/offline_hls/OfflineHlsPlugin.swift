import Flutter
import UIKit

/// Flutter entry point: implements the Pigeon host API on top of the download
/// engine (a background `URLSession`) and the job and asset stores.
///
/// iOS supports the encrypted local HLS form only; `exportMp4` answers with the
/// error code `unsupported`.
public class OfflineHlsPlugin: NSObject, FlutterPlugin, FlutterApplicationLifeCycleDelegate, OfflineHlsHostApi {
  private var runtime: EngineRuntime { EngineRuntime.shared }
  private var messenger: FlutterBinaryMessenger?

  public static func register(with registrar: FlutterPluginRegistrar) {
    let instance = OfflineHlsPlugin()
    instance.messenger = registrar.messenger()
    OfflineHlsHostApiSetup.setUp(binaryMessenger: registrar.messenger(), api: instance)
    registrar.addApplicationDelegate(instance)
    // Starts the engine, which reattaches to downloads that kept running in the background session.
    _ = EngineRuntime.shared
  }

  public func detachFromEngine(for registrar: FlutterPluginRegistrar) {
    OfflineHlsHostApiSetup.setUp(binaryMessenger: registrar.messenger(), api: nil)
    runtime.stopServer()
  }

  // MARK: app lifecycle

  /// The system relaunched the app because background downloads finished. The
  /// session is recreated by the engine; `completionHandler` is called when it
  /// has delivered everything.
  public func application(
    _ application: UIApplication, handleEventsForBackgroundURLSession identifier: String,
    completionHandler: @escaping () -> Void
  ) -> Bool {
    guard identifier == EngineRuntime.sessionIdentifier else { return false }
    runtime.setBackgroundCompletionHandler(completionHandler)
    return true
  }

  // MARK: host API

  func exportMp4(id: String, url: String, headers: [String: String], outputPath: String) throws {
    throw PigeonError(code: "unsupported", message: "exportMp4 is not supported on iOS yet.", details: nil)
  }

  func export(request: HlsExportRequest) throws {
    throw PigeonError(code: "unsupported", message: "export is not supported on iOS yet.", details: nil)
  }

  func resumeExport(id: String, newUrl: String?, newAudioUrl: String?) throws {
    throw PigeonError(code: "unsupported", message: "newAudioUrl is not supported on iOS yet.", details: nil)
  }

  func setUnmeteredOnly(enabled: Bool) throws {
    throw PigeonError(code: "unsupported", message: "setUnmeteredOnly is not supported on iOS yet.", details: nil)
  }

  func isUnmeteredOnly() throws -> Bool {
    throw PigeonError(code: "unsupported", message: "isUnmeteredOnly is not supported on iOS yet.", details: nil)
  }

  func saveEncrypted(id: String, url: String, headers: [String: String], expiresInMs: Int64?) throws {
    let rt = runtime
    try wrapping {
      try rt.store.withLock {
        let st = rt.store.statusOf(id)
        if let st = st, JobStore.active.contains(st.phase) { return }
        // A job that is not running and is started again starts over: a new content key, no old segments.
        // (A paused or failed job continues through resume() instead.)
        if st == nil || st?.phase == .done { rt.assets.remove(id) }
        let spec = JobSpec(
          id: id, url: url, headers: headers, outputPath: rt.assets.dir(id).path, kind: .encryptedHls, expiresInMs: expiresInMs)
        try rt.store.begin(spec, phase: rt.idlePhase)
      }
    }
    rt.engine.kick(id: id)
  }

  func pause(id: String) throws {
    let rt = runtime
    rt.store.withLock { _ = rt.store.pause(id) }
    rt.engine.kick(id: id)
  }

  func resume(id: String, newUrl: String?) throws {
    let rt = runtime
    rt.store.withLock {
      guard let st = rt.store.statusOf(id) else { return }
      // A job that is already running keeps its URL.
      if JobStore.active.contains(st.phase) { return }
      _ = rt.store.resume(id, phase: rt.idlePhase, newUrl: newUrl)
    }
    rt.engine.kick(id: id)
  }

  func remove(id: String) throws {
    let rt = runtime
    rt.store.withLock {
      let kind = rt.store.readSpec(id)?.kind
      rt.store.remove(id)
      // A finished asset stays (use removeAsset); a half-downloaded one has no use without its job.
      if kind == .encryptedHls && rt.assets.state(id) == .incomplete { rt.assets.remove(id) }
    }
    rt.engine.kick(id: id)
  }

  func playbackUrl(id: String) throws -> String {
    let rt = runtime
    switch rt.assets.state(id) {
    case .missing:
      throw PigeonError(code: "asset_not_found", message: "No asset with id '\(id)'.", details: nil)
    case .incomplete:
      throw PigeonError(code: "asset_incomplete", message: "Asset '\(id)' is still downloading or failed.", details: nil)
    case .expired:
      rt.assets.expire(id)
      throw PigeonError(code: "asset_expired", message: "Asset '\(id)' has expired and was deleted.", details: nil)
    case .ready:
      break
    }
    do {
      return try rt.startServer().urlFor(id)
    } catch {
      throw PigeonError(code: "internal", message: "Could not start the playback server: \(error)", details: nil)
    }
  }

  func stopPlayback() throws {
    runtime.stopServer()
  }

  func assets() throws -> [OfflineAssetInfo] {
    let rt = runtime
    return rt.assets.list().map {
      OfflineAssetInfo(
        id: $0.id, createdAt: $0.createdAt, expiresAt: $0.expiresAt, sizeBytes: $0.sizeBytes, isExpired: rt.assets.isExpired($0))
    }
  }

  func removeAsset(id: String) throws {
    let rt = runtime
    rt.store.withLock {
      rt.store.remove(id)
      rt.assets.remove(id)
    }
    rt.engine.kick(id: id)
  }

  func jobs() throws -> [HlsJobStatus] {
    runtime.store.listStatuses()
  }

  func statusStream() -> AsyncThrowingStream<HlsJobStatus, Error> {
    runtime.hub.stream()
  }

  /// Reports a failed store write as a platform error with a stable code.
  private func wrapping(_ body: () throws -> Void) throws {
    do {
      try body()
    } catch let e as PigeonError {
      throw e
    } catch {
      throw PigeonError(code: isNoSpace(error) ? "no_space" : "internal", message: "\(error)", details: nil)
    }
  }
}
