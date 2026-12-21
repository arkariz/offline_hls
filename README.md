# offline_hls

[![CI](https://github.com/arkariz/offline_hls/actions/workflows/ci.yml/badge.svg)](https://github.com/arkariz/offline_hls/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/arkariz/offline_hls/blob/main/LICENSE)

Download HLS (`.m3u8`) videos in the background so your users can watch them
without a connection. No FFmpeg, no re-encoding.

Pick one of two forms per download:

- **Encrypted local HLS** (Android and iOS): the video stays inside your app,
  encrypted on disk, optionally with an expiry date. You play it with
  `video_player` or any other HLS player.
- **MP4 export** (Android): one ordinary `.mp4` file the user can keep, share
  or edit.

Downloads continue when the app is closed, resume after the app is killed or
the connection drops, and never fetch a finished segment twice.

## Contents

- [Which form do I need?](#which-form-do-i-need)
- [Platform support](#platform-support)
- [Installation](#installation)
- [Platform setup](#platform-setup)
- [Quick start](#quick-start)
- [Tracking progress](#tracking-progress)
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
| The video belongs to the user and they may keep it, for example a recording of their own livestream | `exportMp4` |
| Studio content protected by Widevine or FairPlay DRM | Not this package. Use your player's own offline support (for example Media3 `DownloadService`). |

## Platform support

| | Android | iOS |
|---|---|---|
| Encrypted local HLS | ✅ | ✅ |
| MP4 export | ✅ | ❌ throws `UnsupportedError` |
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
only. The MP4 export needs none of this.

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
notification texts, override the `offline_hls_*` string resources.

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

Nothing else is needed. You don't have to change your `AppDelegate` for
background downloads. Source streams must be HTTPS.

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

`outputPath` must be in storage your app owns. The package does not write to
the gallery or MediaStore; use a share sheet or another plugin for that.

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
| `waitingNetwork` | No connection. Continues by itself when the network returns. |
| `downloading` | Fetching segments. `progress` is 0 to 1, or `null` while the size is unknown (`totalIsEstimate` tells you when it is a guess). |
| `muxing` | MP4 only: writing the file. |
| `done` | Finished. |
| `paused` | Paused with `pause()`. |
| `failed` | Stopped. See `errorCode`. |

```dart
await hls.pause('lesson-42');
await hls.resume('lesson-42');
await hls.remove('lesson-42'); // stops the job and deletes its partial data
```

## Handling errors

A failed job has an `errorCode`; compare it with the `HlsErrorCode` constants.

| `errorCode` | What to do |
|---|---|
| `url_expired` | The server answered 401, 403, 404 or 410, usually because a signed CDN URL expired. Get a fresh URL from your backend and call `resume(id, newUrl: freshUrl)`. Finished segments are kept. |
| `network` | Retried several times without success. Offer a retry button that calls `resume(id)`. |
| `no_space` | The device is out of storage. |
| `unsupported_protocol` | The stream is something this package cannot handle: a live stream, DRM, plain HTTP, or fMP4 segments in the encrypted form. See [Limitations](#limitations). |
| `unexpected_content` | The server returned something that is not video, such as an HTML error page. |
| `mux_failed` | MP4 only: the codecs cannot be stored in MP4 on this device. The downloaded data is kept. |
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
| `exportMp4({id, url, headers, outputPath})` | Start an MP4 export (Android). |
| `statusStream` | Status updates for all jobs. |
| `jobs()` | The current status of every job. |
| `pause(id)` / `resume(id, {newUrl})` / `remove(id)` | Control a job. |
| `playbackUrl(id)` | A local URL for a finished encrypted asset. Throws `OfflineHlsException`. |
| `stopPlayback()` | Stop the local server. |
| `assets()` | Saved encrypted assets: `id`, `createdAt`, `expiresAt`, `sizeBytes`, `isExpired`. |
| `removeAsset(id)` | Delete a saved asset. |

Ids are yours to choose; use the id of the video in your backend. Starting a
job again with the id of a failed or paused job restarts it and reuses the
segments it already has; while that job is running, the call has no effect.

`remove` deletes a job's partial data and its record but never a finished MP4.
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
- **Separate audio or subtitle tracks are not downloaded.** If the stream puts
  audio in its own rendition (`#EXT-X-MEDIA`), the result has no sound.
- **The encrypted form needs MPEG-TS segments.** fMP4/CMAF streams fail with
  `unsupported_protocol`; the MP4 export handles them.
- **No DRM content**, and no SAMPLE-AES. Plain AES-128 streams are supported.
- **No transcoding.** The MP4 keeps the original codecs.
- **iOS has no MP4 export yet.**
- On iOS the status is not updated while the app is suspended; it catches up
  when the app is opened. A download is cancelled by iOS if the user
  force-quits the app from the app switcher.

## Project status

Version 0.1. The API may still change.

- Android has been checked by hand on an Android 17 emulator, an Android 10
  emulator and a Xiaomi POCO F4 (Android 14). To repeat the checks on your
  device, follow
  [`tool/device_checks.md`](https://github.com/arkariz/offline_hls/blob/main/tool/device_checks.md).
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
