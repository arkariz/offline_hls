import 'dart:io' show Platform;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart' show PlatformException;

import 'hls_export.dart';
import 'hls_job_status.dart';
import 'messages.g.dart' as pigeon;
import 'offline_asset.dart';

/// Downloads HLS streams in the background and exports them to MP4 or keeps
/// them as encrypted local HLS.
///
/// Android supports everything. iOS supports the encrypted local HLS form
/// ([saveEncrypted], [playbackUrl] and friends) only: [exportMp4], [export]
/// and [setUnmeteredOnly] throw [UnsupportedError] there. On other platforms every method throws
/// [UnsupportedError].
///
/// A job is identified by an id you choose. Jobs survive the app being closed
/// and the process being killed; read their state with [jobs] after a restart.
class OfflineHls {
  OfflineHls._(this._api, this._supported, this._mp4Supported);

  /// Creates an instance on top of a fake host API, for tests. [mp4Supported]
  /// is false to behave like iOS, where [exportMp4] is not available.
  @visibleForTesting
  OfflineHls.withHostApi(
    pigeon.OfflineHlsHostApi api, {
    bool supported = true,
    bool mp4Supported = true,
  }) : this._(api, supported, mp4Supported);

  /// The shared instance.
  static final OfflineHls instance = OfflineHls._(
    pigeon.OfflineHlsHostApi(),
    Platform.isAndroid || Platform.isIOS,
    Platform.isAndroid,
  );

  final pigeon.OfflineHlsHostApi _api;
  final bool _supported;
  final bool _mp4Supported;

  void _checkSupported() {
    if (!_supported) {
      throw UnsupportedError('offline_hls only supports Android and iOS.');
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
  ///
  /// Android only: throws [UnsupportedError] on iOS, where only
  /// [saveEncrypted] is available.
  Future<void> exportMp4({
    required String id,
    required Uri url,
    Map<String, String> headers = const {},
    required String outputPath,
  }) {
    _checkSupported();
    if (!_mp4Supported) {
      throw UnsupportedError('exportMp4 is not supported on iOS yet.');
    }
    if (id.isEmpty) throw ArgumentError.value(id, 'id', 'must not be empty');
    if (!outputPath.startsWith('/')) {
      throw ArgumentError.value(
        outputPath,
        'outputPath',
        'must be an absolute path',
      );
    }
    return _api.exportMp4(id, url.toString(), headers, outputPath);
  }

  /// Downloads a stream and saves its video as an MP4 or its audio as an M4A,
  /// to a file or to the device's gallery. Nothing is re-encoded.
  ///
  /// [url] and [headers] work as in [exportMp4]. When the sound is in a
  /// playlist of its own, pass it as [audio]: both are downloaded as one job
  /// and combined into one file.
  ///
  /// With [HlsMedia.audio] only the audio track (AAC) is kept, also when the
  /// stream has video. Audio delivered as plain `.aac` segments is not
  /// supported and fails with [HlsErrorCode.unsupportedProtocol].
  ///
  /// [notificationTitle] is shown in the progress and result notifications;
  /// by default that is the file name.
  ///
  /// Same lifecycle as [exportMp4]. The background worker does all of it, so
  /// the result is saved even if the app is no longer running.
  ///
  /// Android only: throws [UnsupportedError] on iOS.
  Future<void> export({
    required String id,
    required Uri url,
    Map<String, String> headers = const {},
    HlsAudioSource? audio,
    HlsMedia media = HlsMedia.video,
    required HlsExportTarget target,
    String? notificationTitle,
  }) {
    _checkAndroid('export');
    if (id.isEmpty) throw ArgumentError.value(id, 'id', 'must not be empty');
    if (audio != null && media == HlsMedia.audio) {
      throw ArgumentError.value(
        audio,
        'audio',
        'must be null for HlsMedia.audio: pass the audio playlist as url',
      );
    }
    target.validate(media);
    final file = target is HlsFileTarget ? target : null;
    final gallery = target is HlsGalleryTarget ? target : null;
    return _api.export(
      pigeon.HlsExportRequest(
        id: id,
        url: url.toString(),
        headers: headers,
        audioOnly: media == HlsMedia.audio,
        audioUrl: audio?.url.toString(),
        audioHeaders: audio?.headers,
        outputPath: file?.path,
        galleryPath: gallery?.relativePath,
        galleryName: gallery?.displayName,
        notificationTitle: notificationTitle,
      ),
    );
  }

  void _checkAndroid(String what) {
    _checkSupported();
    if (!_mp4Supported) {
      throw UnsupportedError('$what is not supported on iOS yet.');
    }
  }

  /// Restricts downloads to unmetered networks, typically Wi-Fi. A Wi-Fi
  /// network marked as metered (such as a phone hotspot) does not count.
  ///
  /// Applies to every job, including [saveEncrypted], at once: a running
  /// download that is no longer allowed stops, shows
  /// [HlsJobPhase.waitingNetwork], and continues by itself from the segments
  /// it has. The setting is kept across app restarts; the default is false.
  ///
  /// Android only: throws [UnsupportedError] on iOS.
  Future<void> setUnmeteredOnly(bool enabled) {
    _checkAndroid('setUnmeteredOnly');
    return _api.setUnmeteredOnly(enabled);
  }

  /// The value stored by [setUnmeteredOnly].
  ///
  /// Android only: throws [UnsupportedError] on iOS.
  Future<bool> isUnmeteredOnly() {
    _checkAndroid('isUnmeteredOnly');
    return _api.isUnmeteredOnly();
  }

  /// Downloads the stream and keeps it as HLS **encrypted at rest** instead of
  /// an MP4 (MPEG-TS streams only; fMP4 fails with `unsupported_protocol`).
  ///
  /// Each asset gets its own random content key, stored only wrapped by a key
  /// the OS keeps (Android Keystore, or a master key in the iOS Keychain). Play it with [playbackUrl]. [expiresIn] counts from
  /// completion; null means the asset does not expire.
  ///
  /// Same lifecycle as [exportMp4]: progress on [statusStream], and [pause],
  /// [resume] and [remove] work on the id.
  Future<void> saveEncrypted({
    required String id,
    required Uri url,
    Map<String, String> headers = const {},
    Duration? expiresIn,
  }) {
    _checkSupported();
    if (id.isEmpty) throw ArgumentError.value(id, 'id', 'must not be empty');
    if (expiresIn != null && expiresIn <= Duration.zero) {
      throw ArgumentError.value(expiresIn, 'expiresIn', 'must be positive');
    }
    return _api.saveEncrypted(
      id,
      url.toString(),
      headers,
      expiresIn?.inMilliseconds,
    );
  }

  /// Starts (or reuses) a local server on `127.0.0.1` and returns the URL of the
  /// asset's playlist, for any HLS player such as `video_player`.
  ///
  /// The URL contains a random token that is valid until [stopPlayback] or
  /// until the app process ends. Android blocks cleartext HTTP by default, and
  /// so does iOS App Transport Security: your app must allow it for `127.0.0.1`
  /// (see the README).
  ///
  /// Throws [OfflineHlsException] if the asset does not exist, is not finished,
  /// or has expired (an expired asset is deleted).
  Future<Uri> playbackUrl(String id) async {
    _checkSupported();
    try {
      return Uri.parse(await _api.playbackUrl(id));
    } on PlatformException catch (e) {
      for (final code in OfflineHlsErrorCode.values) {
        if (code.wireCode == e.code) {
          throw OfflineHlsException(code, e.message ?? e.code);
        }
      }
      rethrow;
    }
  }

  /// Closes the local server and forgets its token. Players still using an
  /// earlier URL will fail; ask for [playbackUrl] again to play.
  Future<void> stopPlayback() {
    _checkSupported();
    return _api.stopPlayback();
  }

  /// The finished encrypted assets.
  Future<List<OfflineAsset>> assets() async {
    _checkSupported();
    return (await _api.assets())
        .map(
          (a) => OfflineAsset(
            id: a.id,
            createdAt: DateTime.fromMillisecondsSinceEpoch(a.createdAt),
            expiresAt: a.expiresAt == null
                ? null
                : DateTime.fromMillisecondsSinceEpoch(a.expiresAt!),
            sizeBytes: a.sizeBytes,
            isExpired: a.isExpired,
          ),
        )
        .toList();
  }

  /// Deletes an asset (and its job if it is still downloading). Safe for an
  /// unknown id.
  Future<void> removeAsset(String id) {
    _checkSupported();
    return _api.removeAsset(id);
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
  ///
  /// For a job with a separate audio playlist pass [newAudioUrl] as well; it is
  /// ignored for other jobs and throws [UnsupportedError] on iOS.
  Future<void> resume(String id, {Uri? newUrl, Uri? newAudioUrl}) {
    _checkSupported();
    if (newAudioUrl != null) {
      _checkAndroid('newAudioUrl');
      return _api.resumeExport(id, newUrl?.toString(), newAudioUrl.toString());
    }
    return _api.resume(id, newUrl?.toString());
  }

  /// Stops the job and deletes its downloaded segments and records. A finished
  /// file or gallery item is not touched. Safe to call for an unknown id.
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
        outputUri: s.outputUri == null ? null : Uri.parse(s.outputUri!),
      );
}
