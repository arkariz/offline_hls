## 0.3.0

The features added here are Android only and throw `UnsupportedError` on iOS.
Existing calls keep working, and jobs started by 0.2.0 continue after the
update.

**Added**

- `export`: like `exportMp4`, with more choices.
  - `media: HlsMedia.audio` keeps only the audio track, as an `.m4a`. AAC is
    copied, not re-encoded. Works with MPEG-TS and fMP4 (`#EXT-X-MAP`)
    segments.
  - `audio: HlsAudioSource(url)` adds the audio track from a second media
    playlist. Both playlists are one job: one progress, one pause, resume and
    remove. `resume` takes `newAudioUrl` for an expired audio URL.
  - `target: HlsExportTarget.gallery(...)` saves to the shared media
    collection without a storage permission. `HlsJobStatus.outputUri` is the
    `content://` URI of the finished item. An interrupted, paused or removed
    job leaves no half-written item and no second copy.
  - `notificationTitle` sets the name shown in the job's notifications.
- `setUnmeteredOnly` and `isUnmeteredOnly`: download only on unmetered
  networks. Applies to all jobs, encrypted saves included, takes effect at
  once, and is remembered. Off by default.
- `HlsErrorCode.saveFailed`: the finished media could not be saved to the
  gallery.

**Changed**

- iOS: the plugin is available through Swift Package Manager only; the
  CocoaPods podspec is gone. Swift Package Manager is on by default in every
  Flutter version this package supports. Apps that turned it off have to turn
  it on again.
- `waitingNetwork` also covers a metered connection while
  `setUnmeteredOnly(true)` is in force.
- A stream whose parts cannot be joined in one MP4 (the codec settings change
  at an `#EXT-X-DISCONTINUITY`, or the clock jumps back without one) now fails
  with `mux_failed`. Before, the job ended `done` with a broken file.

**Fixed**

- MP4 export of a stream with `#EXT-X-DISCONTINUITY`: when the clock started
  again, frames were lost and the picture and sound drifted apart. The parts
  now follow each other, each with its original distance between audio and
  video.
- MP4 export lost the last video frame of MPEG-TS streams.

## 0.2.0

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
