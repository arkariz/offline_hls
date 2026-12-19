import 'package:flutter/foundation.dart';

/// A finished encrypted asset saved with `OfflineHls.saveEncrypted`.
@immutable
class OfflineAsset {
  /// Creates an asset description.
  const OfflineAsset({
    required this.id,
    required this.createdAt,
    required this.sizeBytes,
    required this.isExpired,
    this.expiresAt,
  });

  /// The id given to `saveEncrypted`.
  final String id;

  /// When the download completed.
  final DateTime createdAt;

  /// When the asset stops being playable and is deleted, or null if never.
  final DateTime? expiresAt;

  /// Size of the stored, encrypted segments.
  final int sizeBytes;

  /// Whether [expiresAt] has passed. An expired asset is deleted the next time
  /// it is requested for playback or removed.
  final bool isExpired;

  @override
  bool operator ==(Object other) =>
      other is OfflineAsset &&
      other.id == id &&
      other.createdAt == createdAt &&
      other.expiresAt == expiresAt &&
      other.sizeBytes == sizeBytes &&
      other.isExpired == isExpired;

  @override
  int get hashCode => Object.hash(id, createdAt, expiresAt, sizeBytes, isExpired);

  @override
  String toString() => 'OfflineAsset($id, $sizeBytes bytes'
      '${expiresAt == null ? '' : ', expires $expiresAt'}'
      '${isExpired ? ', expired' : ''})';
}

/// Why `playbackUrl` could not give a URL.
enum OfflineHlsErrorCode {
  /// No asset with that id.
  assetNotFound('asset_not_found'),

  /// The asset is still downloading, or its download failed.
  assetIncomplete('asset_incomplete'),

  /// The asset's lifetime is over; it has been deleted.
  assetExpired('asset_expired');

  const OfflineHlsErrorCode(this.wireCode);

  /// The code the platform side uses.
  final String wireCode;
}

/// Thrown by `playbackUrl` when the asset cannot be played.
class OfflineHlsException implements Exception {
  /// Creates the exception.
  const OfflineHlsException(this.code, this.message);

  /// What went wrong.
  final OfflineHlsErrorCode code;

  /// A human-readable description.
  final String message;

  @override
  String toString() => 'OfflineHlsException(${code.wireCode}): $message';
}
