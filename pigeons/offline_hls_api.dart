// Contract between Dart and the native download engines (Android, iOS).
// Regenerate with: dart run pigeon --input pigeons/offline_hls_api.dart
import 'package:pigeon/pigeon.dart';

@ConfigurePigeon(
  PigeonOptions(
    dartOut: 'lib/src/messages.g.dart',
    dartOptions: DartOptions(),
    kotlinOut:
        'android/src/main/kotlin/com/arkarizdev/offline_hls/Messages.g.kt',
    kotlinOptions: KotlinOptions(package: 'com.arkarizdev.offline_hls'),
    swiftOut: 'ios/offline_hls/Sources/offline_hls/Messages.g.swift',
    swiftOptions: SwiftOptions(),
  ),
)
/// Phase of a download job.
///
/// [waitingNetwork]: not running because no suitable network is available;
/// it continues by itself when one returns.
enum HlsJobPhase {
  queued,
  waitingNetwork,
  downloading,
  muxing,
  done,
  paused,
  failed,
}

/// State of a job. [errorCode] is only set in [HlsJobPhase.failed]:
/// `url_expired`, `network`, `no_space`, `unsupported_protocol`,
/// `unexpected_content`, `mux_failed`, `internal`.
class HlsJobStatus {
  HlsJobStatus({
    required this.id,
    required this.phase,
    required this.receivedBytes,
    required this.totalIsEstimate,
    this.totalBytes,
    this.errorCode,
    this.outputPath,
  });

  String id;
  HlsJobPhase phase;
  int receivedBytes;
  int? totalBytes;

  /// HLS playlists do not state a size, so [totalBytes] is an extrapolation.
  bool totalIsEstimate;
  String? errorCode;

  /// Absolute path of the finished file; set in [HlsJobPhase.done].
  String? outputPath;
}

/// A finished encrypted asset.
class OfflineAssetInfo {
  OfflineAssetInfo({
    required this.id,
    required this.createdAt,
    required this.sizeBytes,
    required this.isExpired,
    this.expiresAt,
  });

  String id;

  /// Epoch milliseconds.
  int createdAt;

  /// Epoch milliseconds; null when the asset does not expire.
  int? expiresAt;

  /// Size of the stored (encrypted) segments.
  int sizeBytes;
  bool isExpired;
}

@HostApi()
abstract class OfflineHlsHostApi {
  /// Starts a job. With an id that already exists (failed or paused) the spec
  /// is replaced and already downloaded segments are reused when the stream is
  /// unchanged. No effect while that job is running.
  void exportMp4(
    String id,
    String url,
    Map<String, String> headers,
    String outputPath,
  );

  /// Starts a job that keeps the stream as HLS re-encrypted at rest instead of
  /// an MP4. Same lifecycle as [exportMp4]. [expiresInMs] counts from
  /// completion; null means the asset never expires.
  void saveEncrypted(
    String id,
    String url,
    Map<String, String> headers,
    int? expiresInMs,
  );

  /// Stops the job but keeps the downloaded segments.
  void pause(String id);

  /// Continues a paused or failed job with its stored spec, or with [newUrl]
  /// when given (for example a freshly signed URL after `url_expired`).
  void resume(String id, String? newUrl);

  /// Stops the job and deletes its segments and records. A finished output
  /// file is not touched. Safe for unknown ids.
  void remove(String id);

  /// Starts (or reuses) the loopback server and returns the playlist URL of
  /// the asset. Throws a platform error with code `asset_not_found`,
  /// `asset_incomplete` or `asset_expired`.
  String playbackUrl(String id);

  /// Closes the loopback server and forgets its token.
  void stopPlayback();

  /// Finished encrypted assets, expired ones included until they are requested
  /// or removed.
  List<OfflineAssetInfo> assets();

  /// Deletes an asset and, if it is still downloading, its job.
  void removeAsset(String id);

  /// Every job the engine still has a record of.
  List<HlsJobStatus> jobs();

  /// Phase changes (immediately) and progress (at most twice per second).
  Stream<HlsJobStatus> statusStream();
}
