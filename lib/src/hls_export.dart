import 'package:flutter/foundation.dart';

/// Which part of the stream an export keeps.
enum HlsMedia {
  /// The video track with its audio, as an MP4.
  video,

  /// Only the audio track, as an M4A.
  audio,
}

/// A media playlist that holds the audio track of an export.
@immutable
class HlsAudioSource {
  /// Creates a source. [headers] are sent with every request to [url]'s host;
  /// the headers of the video are not used here, so repeat them if needed.
  const HlsAudioSource(this.url, {this.headers = const {}});

  /// The playlist.
  final Uri url;

  /// Request headers. `Cookie` and `Authorization` are never sent to a host
  /// other than [url]'s.
  final Map<String, String> headers;
}

/// Where an export is saved.
@immutable
sealed class HlsExportTarget {
  const HlsExportTarget();

  /// A file at [path], an absolute path in storage your app can write. An
  /// existing file is replaced.
  const factory HlsExportTarget.file(String path) = HlsFileTarget;

  /// A new item in the shared media collection (MediaStore), without any
  /// storage permission. The item becomes visible only once it is complete.
  ///
  /// [relativePath] is a standard directory with optional subfolders, such as
  /// `Movies/My App`. Video goes to `Movies`, `DCIM` or `Pictures`; audio to
  /// `Music`, `Podcasts`, `Audiobooks`, `Ringtones`, `Alarms` or
  /// `Notifications`. [displayName] is the file name; `.mp4` or `.m4a` is
  /// added when missing, and the system may add a number when the name is
  /// taken.
  const factory HlsExportTarget.gallery({
    required String relativePath,
    required String displayName,
  }) = HlsGalleryTarget;

  /// Throws [ArgumentError] when the target cannot hold [media].
  @internal
  void validate(HlsMedia media);
}

/// See [HlsExportTarget.file].
final class HlsFileTarget extends HlsExportTarget {
  /// Creates a file target.
  const HlsFileTarget(this.path);

  /// Absolute path of the file.
  final String path;

  @override
  @internal
  void validate(HlsMedia media) {
    if (!path.startsWith('/')) {
      throw ArgumentError.value(path, 'path', 'must be an absolute path');
    }
  }
}

/// See [HlsExportTarget.gallery].
final class HlsGalleryTarget extends HlsExportTarget {
  /// Creates a gallery target.
  const HlsGalleryTarget({
    required this.relativePath,
    required this.displayName,
  });

  /// Directory below the shared storage root.
  final String relativePath;

  /// File name.
  final String displayName;

  static const _video = {'Movies', 'DCIM', 'Pictures'};
  static const _audio = {
    'Music',
    'Podcasts',
    'Audiobooks',
    'Ringtones',
    'Alarms',
    'Notifications',
  };

  @override
  @internal
  void validate(HlsMedia media) {
    final parts = relativePath.split('/');
    final allowed = media == HlsMedia.audio ? _audio : _video;
    if (!allowed.contains(parts.first)) {
      throw ArgumentError.value(
        relativePath,
        'relativePath',
        'must start with one of ${allowed.join(', ')}',
      );
    }
    // One trailing slash is fine; empty and dot segments are not.
    if (parts.last.isEmpty) parts.removeLast();
    if (parts.any((p) => p.trim().isEmpty || p == '.' || p == '..')) {
      throw ArgumentError.value(
        relativePath,
        'relativePath',
        'must not have empty or dot segments',
      );
    }
    if (displayName.trim().isEmpty || displayName.contains('/')) {
      throw ArgumentError.value(
        displayName,
        'displayName',
        'must be a file name',
      );
    }
  }
}
