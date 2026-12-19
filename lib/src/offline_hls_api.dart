import 'dart:io' show Platform;

import 'package:flutter/foundation.dart';

import 'hls_job_status.dart';
import 'messages.g.dart' as pigeon;

/// Downloads HLS streams in the background and exports them to MP4.
///
/// Android only: on other platforms every method throws [UnsupportedError].
///
/// A job is identified by an id you choose. Jobs survive the app being closed
/// and the process being killed; read their state with [jobs] after a restart.
class OfflineHls {
  OfflineHls._(this._api, this._supported);

  /// Creates an instance on top of a fake host API, for tests.
  @visibleForTesting
  OfflineHls.withHostApi(pigeon.OfflineHlsHostApi api, {bool supported = true})
      : this._(api, supported);

  /// The shared instance.
  static final OfflineHls instance =
      OfflineHls._(pigeon.OfflineHlsHostApi(), Platform.isAndroid);

  final pigeon.OfflineHlsHostApi _api;
  final bool _supported;

  void _checkSupported() {
    if (!_supported) {
      throw UnsupportedError('offline_hls only supports Android.');
    }
  }

  /// Starts downloading the stream at [url] and remuxes it into one MP4 file
  /// at [outputPath] (an absolute path in storage your app can write, such as
  /// the app documents directory).
  ///
  /// [url] may be a master or a media playlist; for a master playlist the
  /// highest bandwidth variant is used. [headers] are sent with every request
  /// to the playlist's host; `Cookie` and `Authorization` are never sent to
  /// other hosts.
  ///
  /// With an [id] that already exists (failed or paused) the job is restarted
  /// and the segments already downloaded are reused when the stream is
  /// unchanged. Has no effect while that job is running.
  ///
  /// Progress arrives on [statusStream]. The returned future completes once
  /// the job is queued, not when it finishes.
  Future<void> exportMp4({
    required String id,
    required Uri url,
    Map<String, String> headers = const {},
    required String outputPath,
  }) {
    _checkSupported();
    if (id.isEmpty) throw ArgumentError.value(id, 'id', 'must not be empty');
    if (!outputPath.startsWith('/')) {
      throw ArgumentError.value(
          outputPath, 'outputPath', 'must be an absolute path');
    }
    return _api.exportMp4(id, url.toString(), headers, outputPath);
  }

  /// Stops the job but keeps the segments downloaded so far.
  Future<void> pause(String id) {
    _checkSupported();
    return _api.pause(id);
  }

  /// Continues a paused or failed job.
  ///
  /// After [HlsErrorCode.urlExpired] pass a freshly signed [newUrl]. The first
  /// segment of the new URL is compared with the one already stored; if they
  /// differ (another rendition) the download starts over rather than mixing
  /// the two.
  Future<void> resume(String id, {Uri? newUrl}) {
    _checkSupported();
    return _api.resume(id, newUrl?.toString());
  }

  /// Stops the job and deletes its downloaded segments and records. A finished
  /// MP4 is not touched. Safe to call for an unknown id.
  Future<void> remove(String id) {
    _checkSupported();
    return _api.remove(id);
  }

  /// Every job the engine still has a record of, finished ones included until
  /// they are [remove]d.
  Future<List<HlsJobStatus>> jobs() async {
    _checkSupported();
    return (await _api.jobs()).map(_fromPigeon).toList();
  }

  /// Phase changes (immediately) and download progress (at most twice per
  /// second) for all jobs.
  Stream<HlsJobStatus> get statusStream {
    _checkSupported();
    return _api.statusStream().map(_fromPigeon);
  }

  static HlsJobStatus _fromPigeon(pigeon.HlsJobStatus s) => HlsJobStatus(
        id: s.id,
        phase: HlsJobPhase.values.byName(s.phase.name),
        receivedBytes: s.receivedBytes,
        totalBytes: s.totalBytes,
        totalIsEstimate: s.totalIsEstimate,
        errorCode: s.errorCode,
        outputPath: s.outputPath,
      );
}
