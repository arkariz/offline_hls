## Unreleased

**Added**

- iOS 15+ support for encrypted local HLS: `saveEncrypted`, `playbackUrl`,
  `stopPlayback`, `assets`, `removeAsset`, `pause`, `resume`, `remove`, `jobs`
  and `statusStream`, with the same Dart API as Android. Downloads run in a
  background `URLSession`, and content keys are wrapped by a Keychain master
  key. The app must set `NSAllowsLocalNetworking` for playback (see the
  README). `exportMp4` throws `UnsupportedError` on iOS. Not verified on a
  physical device yet.
- `OfflineHls.withHostApi` takes `mp4Supported` for tests.

**Changed**

- An expired asset keeps answering 410, and `playbackUrl()` keeps throwing
  `asset_expired`, until `removeAsset` is called or the id is saved again.
  Before, it was reported as `asset_not_found` once its files were deleted.
- While the app runs, a waiting job's phase follows the network, so it shows
  `waitingNetwork` for the whole outage.

**Fixed**

- Release builds crashed at startup with `NoSuchMethodException:
  androidx.work.impl.WorkDatabase_Impl.<init>` because R8 removed the
  constructor. The plugin now ships the keep rule.
- MP4 export failed with `mux_failed` on devices whose extractor returns the
  H.264 SPS and PPS together.
- MP4 audio could run 87 ms ahead of the video on Android 10.
- A device HTTP proxy no longer breaks playback: `playbackUrl()` installs a
  `ProxySelector` that connects to loopback addresses directly.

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
