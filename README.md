# offline_hls

[![CI](https://github.com/arkariz/offline_hls/actions/workflows/ci.yml/badge.svg)](https://github.com/arkariz/offline_hls/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/arkariz/offline_hls/blob/main/LICENSE)

Download HLS (`.m3u8`) videos in the background so your users can watch them
without a connection. No FFmpeg, no re-encoding.

Pick one of two forms per download:

- **Encrypted local HLS** (Android and iOS): the video stays inside your app,
  encrypted on disk, optionally with an expiry date. You play it with
  `video_player` or any other HLS player.
- **MP4 or audio export** (Android): one ordinary `.mp4` or `.m4a` the user
  can keep, share or edit, saved as a file or straight to the gallery.

Downloads continue when the app is closed, resume after the app is killed or
the connection drops, and never fetch a finished segment twice.

## Contents

- [Which form do I need?](#which-form-do-i-need)
- [Platform support](#platform-support)
- [Installation](#installation)
- [Platform setup](#platform-setup)
- [Quick start](#quick-start)
- [Tracking progress](#tracking-progress)
- [Downloading on Wi-Fi only](#downloading-on-wi-fi-only)
- [Handling errors](#handling-errors)
- [API overview](#api-overview)
- [What the encryption protects](#what-the-encryption-protects)
- [What happens when things go wrong](#what-happens-when-things-go-wrong)
- [Limitations](#limitations)
- [Project status](#project-status)
- [Development](#development)

## Which form do I need?

| Your app | Use |
|---|---|
| Paid or private content that may be watched offline only inside the app, for example course videos or premium episodes | `saveEncrypted` + `playbackUrl` |
| The video belongs to the user and they may keep it, for example a recording of their own livestream | `export` or `exportMp4` |
| Studio content protected by Widevine or FairPlay DRM | Not this package. Use your player's own offline support (for example Media3 `DownloadService`). |

## Platform support

| | Android | iOS |
|---|---|---|
| Encrypted local HLS | ✅ | ✅ |
| MP4 and audio export, to a file or the gallery | ✅ | ❌ throws `UnsupportedError` |
| Unmetered networks only | ✅ | ❌ throws `UnsupportedError` |
| Runs in the background | WorkManager, with a progress notification | Background `URLSession` |
| Key storage | Android Keystore | Keychain |
| Minimum version | Android 10 (API 29) | iOS 15 |

Other platforms throw `UnsupportedError`.

## Installation

```bash
flutter pub add offline_hls
```

Until the first release is on pub.dev, depend on the repository instead:

```yaml
dependencies:
  offline_hls:
    git:
      url: https://github.com/arkariz/offline_hls.git
```

## Platform setup

The encrypted form plays from a small HTTP server on `127.0.0.1` inside your
app. Android and iOS block plain HTTP by default, so allow it for that address
only. The exports need none of this.

### Android

1. Set `minSdk` to 29 or higher in `android/app/build.gradle(.kts)`.
2. Create `android/app/src/main/res/xml/network_security_config.xml`:

   ```xml
   <?xml version="1.0" encoding="utf-8"?>
   <network-security-config>
       <domain-config cleartextTrafficPermitted="true">
           <domain includeSubdomains="false">127.0.0.1</domain>
       </domain-config>
   </network-security-config>
   ```

3. Reference it in `android/app/src/main/AndroidManifest.xml`:

   ```xml
   <application
       android:networkSecurityConfig="@xml/network_security_config"
       ...>
   ```

That is all. The plugin adds its own permissions (`INTERNET`,
`ACCESS_NETWORK_STATE`, foreground service and `POST_NOTIFICATIONS`) and ships
its own R8/ProGuard rules.

On Android 13 and later, the progress notification is only visible after your
app has asked for and been granted the notification permission (for example
with `permission_handler`). Downloads run without it. To change the
notification texts, override the `offline_hls_*` string resources; the name
shown next to them is `notificationTitle` of `export`.

### iOS

1. Set the iOS deployment target to 15.0 or higher.
2. Add this to `ios/Runner/Info.plist`:

   ```xml
   <key>NSAppTransportSecurity</key>
   <dict>
     <key>NSAllowsLocalNetworking</key>
     <true/>
   </dict>
   ```

Nothing else is needed. The plugin is added through Swift Package Manager,
which Flutter uses by default; it has no CocoaPods podspec, so don't turn Swift
Package Manager off in your app. You don't have to change your `AppDelegate`
for background downloads. Source streams must be HTTPS.

## Quick start

### Save encrypted and play offline

```dart
import 'package:offline_hls/offline_hls.dart';
import 'package:video_player/video_player.dart';

final hls = OfflineHls.instance;

// 1. Start the download. It continues in the background.
await hls.saveEncrypted(
  id: 'lesson-42', // your own stable id
  url: Uri.parse('https://cdn.example.com/lesson-42/master.m3u8'),
  headers: {'Authorization': 'Bearer $token'}, // optional
  expiresIn: const Duration(days: 7), // optional, counted from completion
);

// 2. Later, even without a connection, once the job is done:
try {
  final url = await hls.playbackUrl('lesson-42');
  final controller = VideoPlayerController.networkUrl(url);
  await controller.initialize();
  await controller.play();
} on OfflineHlsException catch (e) {
  final message = switch (e.code) {
    OfflineHlsErrorCode.assetExpired => 'This video has expired. Download it again.',
    OfflineHlsErrorCode.assetIncomplete => 'Still downloading.',
    OfflineHlsErrorCode.assetNotFound => 'Not downloaded.',
  };
  showMessage(message); // your own UI
}

// 3. When the player is closed:
await hls.stopPlayback();
```

### Export an MP4 (Android)

```dart
import 'package:path_provider/path_provider.dart';

final dir = await getApplicationDocumentsDirectory();
await hls.exportMp4(
  id: 'stream-2026-12-19',
  url: Uri.parse('https://cdn.example.com/recording/master.m3u8'),
  outputPath: '${dir.path}/stream-2026-12-19.mp4',
);
// When the job is done, HlsJobStatus.outputPath is the finished file.
```

`outputPath` must be in storage your app owns.

### Export to the gallery, or only the audio (Android)

`export` does the same with more choices:

```dart
// A video in the gallery. No storage permission is needed.
await hls.export(
  id: 'stream-2026-12-19',
  url: Uri.parse('https://cdn.example.com/recording/video.m3u8'),
  // Only when the stream keeps its audio in a playlist of its own:
  audio: HlsAudioSource(
    Uri.parse('https://cdn.example.com/recording/audio.m3u8'),
  ),
  target: const HlsExportTarget.gallery(
    relativePath: 'Movies/My App',
    displayName: 'Recording 19 December',
  ),
  notificationTitle: 'Recording 19 December',
);
// When the job is done, HlsJobStatus.outputUri is the content:// URI.

// Only the audio, as an .m4a file.
await hls.export(
  id: 'stream-2026-12-19-audio',
  url: Uri.parse('https://cdn.example.com/recording/master.m3u8'),
  media: HlsMedia.audio,
  target: HlsExportTarget.file('${dir.path}/recording.m4a'),
);
```

- A gallery item becomes visible when it is complete. If the job is paused or
  removed, or the process dies while saving, nothing half-written stays behind
  and nothing is saved twice.
- Video can go below `Movies`, `DCIM` or `Pictures`; audio below `Music`,
  `Podcasts`, `Audiobooks`, `Ringtones`, `Alarms` or `Notifications`. If the
  name is taken, the system adds a number to it.
- `audio` has its own `headers`; those of the video are not used for it.
- For audio only, `url` can be the audio playlist itself.

The [example app](https://github.com/arkariz/offline_hls/tree/main/example)
does both with Apple's public test stream.

## Tracking progress

Every job reports on one stream. Statuses are kept on disk, so after a restart
`jobs()` tells you where each download is.

```dart
hls.statusStream.listen((s) {
  final percent = s.progress == null ? '…' : '${(s.progress! * 100).round()}%';
  print('${s.id}: ${s.phase.name} $percent');
});

final all = await hls.jobs(); // for example when your downloads screen opens
```

| Phase | Meaning |
|---|---|
| `queued` | Waiting to start. |
| `waitingNetwork` | No connection, or only a metered one while [unmetered only](#downloading-on-wi-fi-only) is on. Continues by itself. |
| `downloading` | Fetching segments. `progress` is 0 to 1, or `null` while the size is unknown (`totalIsEstimate` tells you when it is a guess). |
| `muxing` | Exports only: writing the file or gallery item. |
| `done` | Finished. |
| `paused` | Paused with `pause()`. |
| `failed` | Stopped. See `errorCode`. |

```dart
await hls.pause('lesson-42');
await hls.resume('lesson-42');
await hls.remove('lesson-42'); // stops the job and deletes its partial data
```

## Downloading on Wi-Fi only

```dart
await hls.setUnmeteredOnly(true); // Android
```

Downloads then run only on networks the system reports as unmetered, which
usually means Wi-Fi. The setting covers all jobs and survives a restart. You
can change it at any time: running downloads stop at once and wait in
`waitingNetwork`, and waiting ones start if they now may. Finished segments
are kept; the few that were in flight are fetched again. The default is off.

## Handling errors

A failed job has an `errorCode`; compare it with the `HlsErrorCode` constants.

| `errorCode` | What to do |
|---|---|
| `url_expired` | The server answered 401, 403, 404 or 410, usually because a signed CDN URL expired. Get a fresh URL from your backend and call `resume(id, newUrl: freshUrl)`, with `newAudioUrl` for a separate audio playlist. Finished segments are kept. |
| `network` | Retried several times without success. Offer a retry button that calls `resume(id)`. |
| `no_space` | The device is out of storage. |
| `unsupported_protocol` | The stream is something this package cannot handle: a live stream, DRM, plain HTTP, fMP4 segments in the encrypted form, or an audio playlist of bare `.aac` segments. See [Limitations](#limitations). |
| `unexpected_content` | The server returned something that is not video, such as an HTML error page. |
| `mux_failed` | Exports only: the codecs cannot be stored in MP4 on this device, there is no AAC audio for an audio export, or the stream changes its codec settings halfway. The downloaded data is kept. |
| `save_failed` | Gallery only: the system refused the item. The downloaded data is kept; `resume(id)` only saves again. |
| `internal` | A bug. Please [open an issue](https://github.com/arkariz/offline_hls/issues). |

```dart
hls.statusStream.listen((s) async {
  if (s.phase == HlsJobPhase.failed && s.errorCode == HlsErrorCode.urlExpired) {
    final freshUrl = await myBackend.signedUrlFor(s.id);
    await hls.resume(s.id, newUrl: freshUrl);
  }
});
```

When you resume with a new URL, the package checks that it still points to the
same video. If it does not, the download starts over instead of mixing two
videos.

## API overview

| Method | |
|---|---|
| `saveEncrypted({id, url, headers, expiresIn})` | Start an encrypted download. |
| `exportMp4({id, url, headers, outputPath})` | Start an MP4 export to a file (Android). |
| `export({id, url, target, media, headers, audio, notificationTitle})` | Start a video or audio export to a file or the gallery (Android). |
| `setUnmeteredOnly(enabled)` / `isUnmeteredOnly()` | Download only on unmetered networks (Android). |
| `statusStream` | Status updates for all jobs. |
| `jobs()` | The current status of every job. |
| `pause(id)` / `resume(id, {newUrl, newAudioUrl})` / `remove(id)` | Control a job. |
| `playbackUrl(id)` | A local URL for a finished encrypted asset. Throws `OfflineHlsException`. |
| `stopPlayback()` | Stop the local server. |
| `assets()` | Saved encrypted assets: `id`, `createdAt`, `expiresAt`, `sizeBytes`, `isExpired`. |
| `removeAsset(id)` | Delete a saved asset. |

Ids are yours to choose; use the id of the video in your backend. Starting a
job again with the id of a failed or paused job restarts it and reuses the
segments it already has; while that job is running, the call has no effect.

`remove` deletes a job's partial data and its record but never a finished file
or gallery item.
Delete saved encrypted assets with `removeAsset`.

`headers` are sent with every request to the playlist's host. `Cookie` and
`Authorization` are never sent to other hosts.

## What the encryption protects

Every encrypted asset has its own random key. Each segment is stored encrypted
(AES-128), and the key itself is stored only in encrypted form under a key in
the Android Keystore or the iOS Keychain. The local server listens on
`127.0.0.1` only, and every URL contains a random token that changes each
session.

So copying the app's files off the phone gives nothing that plays, and an
expired asset is refused and deleted inside your app.

It is **not DRM**. A determined user with a rooted or jailbroken phone can get
the video out, and changing the phone's clock can extend an expiry date. If a
deadline really matters, check it on your server as well.

## What happens when things go wrong

| Situation | Behaviour |
|---|---|
| Connection drops | The segment is retried. Finished segments are never downloaded again. |
| No network | The job waits in `waitingNetwork` and continues when the network returns. |
| App closed or killed | The download continues in the background or the next time the system runs it, from the last finished segment. |
| Signed URL expires | `failed` with `url_expired`; resume with a new URL. |
| Truncated segment | Thrown away and downloaded again. |
| HTTP proxy on the device | Handled on Android: local playback skips the proxy. |
| Phone storage full | `failed` with `no_space`. |

A fault-injection test suite checks this by dropping connections, truncating
responses, expiring URLs and throttling bandwidth on purpose.

## Limitations

- **HLS on demand only.** No live streams and no DASH.
- **Only the highest quality is downloaded.** For a master playlist, the
  variant with the highest bandwidth is used.
- **Separate audio tracks are not found by themselves.** If the stream puts
  audio in its own rendition (`#EXT-X-MEDIA`), pass that playlist as `audio`
  to `export`; with `exportMp4` and `saveEncrypted` the result has no sound.
  Its segments must be MPEG-TS or fMP4, not bare `.aac`. Subtitles are not
  downloaded.
- **Joined streams must keep their codec settings.** Parts separated by
  `#EXT-X-DISCONTINUITY` end up in one MP4 only if resolution and codec
  settings stay the same; otherwise the export fails with `mux_failed`.
- **The encrypted form needs MPEG-TS segments.** fMP4/CMAF streams fail with
  `unsupported_protocol`; the exports handle them.
- **No DRM content**, and no SAMPLE-AES. Plain AES-128 streams are supported.
- **No transcoding.** Exports keep the original codecs.
- **iOS has no exports and no unmetered setting yet.**
- On iOS the status is not updated while the app is suspended; it catches up
  when the app is opened. A download is cancelled by iOS if the user
  force-quits the app from the app switcher.

## Project status

Version 0.3. The API may still change.

- Android has been checked by hand on an Android 17 emulator, an Android 10
  emulator and a Xiaomi POCO F4 (Android 14). To repeat the checks on your
  device, follow
  [`tool/device_checks.md`](https://github.com/arkariz/offline_hls/blob/main/tool/device_checks.md).
- What 0.3.0 added (`export`, joined streams, unmetered only) has been checked
  on those two emulators, with a release build for `export`, but not on a
  phone yet.
- iOS has been checked on the simulator only, not on an iPhone yet.
- Measured on one phone over home Wi-Fi: a median of about 17 MB/s
  ([how to measure](https://github.com/arkariz/offline_hls/blob/main/tool/bench/README.md)).
  Your network decides most of this.

Bug reports and device results are welcome in the
[issue tracker](https://github.com/arkariz/offline_hls/issues).

## Development

```bash
flutter pub get
flutter analyze
flutter test

# Android engine tests (JVM)
cd example && flutter build apk --config-only --debug
cd android && ./gradlew :offline_hls:testDebugUnitTest

# Android remux and MediaStore tests (needs a device or emulator)
./gradlew :offline_hls:connectedDebugAndroidTest

# iOS engine tests (XCTest, on a simulator)
cd example && flutter build ios --simulator --debug
cd ios && xcodebuild test -workspace Runner.xcworkspace -scheme Runner \
  -destination 'platform=iOS Simulator,name=iPhone 17'
```

The design, the storage format and the test plan are in
[`doc/DESIGN.md`](https://github.com/arkariz/offline_hls/blob/main/doc/DESIGN.md).
Regenerate the platform channel code with
`dart run pigeon --input pigeons/offline_hls_api.dart`.

## License

MIT. See [LICENSE](https://github.com/arkariz/offline_hls/blob/main/LICENSE).
