import 'package:flutter/foundation.dart';

/// Phase of a download job.
enum HlsJobPhase {
  /// Waiting for its turn.
  queued,

  /// Not running because no suitable network is available. It continues by
  /// itself when one returns.
  waitingNetwork,

  /// Fetching segments.
  downloading,

  /// All segments are here and are being remuxed into the MP4 (or the asset
  /// is being finalized).
  muxing,

  /// The MP4 (or the encrypted asset) is complete.
  done,

  /// Stopped by [OfflineHls.pause]. The downloaded segments are kept.
  paused,

  /// Stopped by an error, see [HlsJobStatus.errorCode]. The downloaded
  /// segments are kept unless the cause makes them useless.
  failed,
}

/// Values of [HlsJobStatus.errorCode].
abstract final class HlsErrorCode {
  /// The server refused the URL (HTTP 401, 403, 404 or 410), typically because
  /// a signed URL expired. Call `resume(id, newUrl: ...)` with a fresh one.
  static const urlExpired = 'url_expired';

  /// The network kept failing after the retry budget was spent.
  static const network = 'network';

  /// The device ran out of storage.
  static const noSpace = 'no_space';

  /// The stream is not something this package can handle: live playlists,
  /// SAMPLE-AES or other DRM key formats, a scheme other than HTTPS.
  static const unsupportedProtocol = 'unsupported_protocol';

  /// The server answered with something that is not the expected media, for
  /// example an HTML login page where a segment should be.
  static const unexpectedContent = 'unexpected_content';

  /// The segments were downloaded but could not be remuxed into an MP4.
  static const muxFailed = 'mux_failed';

  /// The finished media could not be saved to the gallery.
  static const saveFailed = 'save_failed';

  /// Anything else, including a job that lost its background worker.
  static const internal = 'internal';
}

/// State of a download job.
@immutable
class HlsJobStatus {
  /// Creates a status.
  const HlsJobStatus({
    required this.id,
    required this.phase,
    required this.receivedBytes,
    required this.totalIsEstimate,
    this.totalBytes,
    this.errorCode,
    this.outputPath,
    this.outputUri,
  });

  /// The id given when the job was started.
  final String id;

  /// Where the job is.
  final HlsJobPhase phase;

  /// Decrypted bytes downloaded so far.
  final int receivedBytes;

  /// Expected final size of the download, if known. HLS playlists do not state
  /// a size, so this is an extrapolation and null until a few segments are in.
  final int? totalBytes;

  /// Whether [totalBytes] is an extrapolation.
  final bool totalIsEstimate;

  /// One of the [HlsErrorCode] values; only set when [phase] is
  /// [HlsJobPhase.failed].
  final String? errorCode;

  /// Absolute path of the finished MP4; only set when [phase] is
  /// [HlsJobPhase.done]. For an encrypted save this is the asset's private
  /// directory, which is not playable on its own: use `playbackUrl`.
  final String? outputPath;

  /// `content://` URI of the finished gallery item; only set when [phase] is
  /// [HlsJobPhase.done] and the job was exported to the gallery.
  final Uri? outputUri;

  /// Download progress between 0 and 1, or null while [totalBytes] is unknown.
  double? get progress {
    final total = totalBytes;
    if (total == null || total <= 0) return null;
    return (receivedBytes / total).clamp(0.0, 1.0);
  }

  @override
  bool operator ==(Object other) =>
      other is HlsJobStatus &&
      other.id == id &&
      other.phase == phase &&
      other.receivedBytes == receivedBytes &&
      other.totalBytes == totalBytes &&
      other.totalIsEstimate == totalIsEstimate &&
      other.errorCode == errorCode &&
      other.outputPath == outputPath &&
      other.outputUri == outputUri;

  @override
  int get hashCode => Object.hash(
        id,
        phase,
        receivedBytes,
        totalBytes,
        totalIsEstimate,
        errorCode,
        outputPath,
        outputUri,
      );

  @override
  String toString() => 'HlsJobStatus($id, ${phase.name}, '
      '$receivedBytes/${totalBytes ?? '?'} bytes'
      '${errorCode == null ? '' : ', error: $errorCode'}'
      '${outputPath == null ? '' : ', output: $outputPath'}'
      '${outputUri == null ? '' : ', output: $outputUri'})';
}
