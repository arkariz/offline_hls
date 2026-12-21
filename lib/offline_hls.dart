/// Background, resumable HLS downloads, kept as encrypted local HLS (Android
/// and iOS) or exported to one MP4 without FFmpeg (Android). See the package
/// README for setup, the failure model and the limitations.
library;

export 'src/hls_export.dart';
export 'src/hls_job_status.dart';
export 'src/offline_asset.dart';
export 'src/offline_hls_api.dart' show OfflineHls;
