## Unreleased

- iOS support (iOS 15+) for the **encrypted local HLS** form: `saveEncrypted`,
  `playbackUrl`, `stopPlayback`, `assets`, `removeAsset`, `pause`, `resume`,
  `remove`, `jobs` and `statusStream`, with the same Dart API and behaviour as
  Android. Downloads run in a background `URLSession` and resume per segment
  after the app is killed; content keys are wrapped by a Keychain master key
  (AES-256-GCM); playback goes through a loopback server on `NWListener`.
  `exportMp4` is **not** implemented on iOS yet and throws `UnsupportedError`
  (Dart) / the error code `unsupported` (native). The app must allow
  `NSAllowsLocalNetworking` for playback (see the README). Not verified on a
  physical device. The Pigeon API gained Swift output; the Dart and Kotlin
  generated files are unchanged.
- `OfflineHls.withHostApi` takes `mp4Supported` for tests.
- iOS: a download that is running when the network drops now shows
  `waitingNetwork` (it showed `downloading`) and goes back to `downloading`
  when the network returns, without restarting its transfers.
- iOS derives asset paths from the job id on every launch instead of reading
  stored absolute paths, because iOS can move the app's data container (found
  on the simulator: after a reinstall the engine kept writing to the old
  container).
- The example app builds for iOS (the Export MP4 button reports
  `UnsupportedError` there).

- Fix: release builds crashed at startup with
  `NoSuchMethodException: androidx.work.impl.WorkDatabase_Impl.<init>` because
  R8 full mode removed the constructor (WorkManager 2.10 depends on Room 2.6.1,
  whose keep rule omits it). The plugin now ships `consumer-rules.pro` with the
  rule Room 2.7 uses.
- Device checks run on an Android 17 (API 37) emulator; results in
  `tool/device_checks.md`. The process-death procedure there now uses
  `kill -9`, because `am kill` does nothing while the worker holds its
  foreground service.
- Fix: MP4 export failed with `mux_failed` on devices whose extractor puts the
  H.264 SPS and PPS together in `csd-0` (seen on a Qualcomm Xiaomi, Android
  14). The remuxer now splits them into `csd-0` and `csd-1`.
- Fix: on Android 10 the extractor gave several AAC frames one timestamp and
  shifted the rest of the audio 87 ms early. The remuxer now spaces AAC frames
  by one frame duration when they arrive early.
- Fix: a device HTTP proxy no longer breaks playback. `playbackUrl()` installs
  a `ProxySelector` that sends loopback addresses direct.
- CI builds the example release APK and checks that R8 kept the constructors
  of `WorkDatabase_Impl` and `DownloadWorker` (`tool/check_release_dex.sh`).
- Device checks repeated on a Xiaomi POCO F4 (Android 14) and an Android 10
  emulator, including a process kill on a release build; results in
  `tool/device_checks.md`.
- An expired asset leaves an `expired` marker when its files are deleted, so a
  player's retry gets 410 again (it got 404) and a later `playbackUrl()` throws
  `asset_expired` (it threw `asset_not_found`). `removeAsset` clears the marker.
- A waiting job's phase now follows the network while the app runs: it shows
  `waitingNetwork` during an outage even if the worker was stopped while
  another network was still up (seen on a phone with mobile data).
- `tool/bench/run_bench.sh` now runs the benchmark; first results in
  `tool/bench/README.md`.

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
