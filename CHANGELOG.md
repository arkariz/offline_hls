## Unreleased

- Fix: release builds crashed at startup with
  `NoSuchMethodException: androidx.work.impl.WorkDatabase_Impl.<init>` because
  R8 full mode removed the constructor (WorkManager 2.10 depends on Room 2.6.1,
  whose keep rule omits it). The plugin now ships `consumer-rules.pro` with the
  rule Room 2.7 uses.
- Device checks run on an Android 17 (API 37) emulator; results in
  `tool/device_checks.md`. The process-death procedure there now uses
  `kill -9`, because `am kill` does nothing while the worker holds its
  foreground service.
- Documented: an HTTP proxy on the device breaks loopback playback unless
  `127.0.0.1` is in its bypass list.

## 0.1.0

First version. Android only, not published to pub.dev yet.

- MP4 export: download an HLS VOD stream in the background and remux it into
  one `.mp4` with `MediaExtractor` and `MediaMuxer`. No FFmpeg, no re-encoding.
- Background work through WorkManager, resumable per segment, safe across
  process death.
- Expired URLs fail with `url_expired`; `resume(id, newUrl:)` continues with a
  fresh URL after checking that it serves the same rendition.
- AES-128 sources are decrypted while downloading. SAMPLE-AES and other key
  formats fail with `unsupported_protocol`.
- Encrypted local HLS: `saveEncrypted`, `playbackUrl`, `stopPlayback`,
  `assets`, `removeAsset`. Segments re-encrypted at rest (AES-128-CBC) with a
  per-asset key wrapped by the Android Keystore, optional expiry, played back
  through a token-protected loopback server. MPEG-TS only.
- JVM test suite, including fault-injection ("chaos") tests, and CI.
