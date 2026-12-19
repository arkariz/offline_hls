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
