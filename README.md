# offline_hls

Download an HLS (`.m3u8`) video stream in the background and keep it in one of
two forms, without FFmpeg:

1. **MP4 export** (Android only): one portable `.mp4` file.
2. **Encrypted local HLS** (Android and iOS): the segments stay HLS,
   re-encrypted at rest with a per-asset key that is wrapped by the Android
   Keystore or, on iOS, by a master key in the Keychain, with an optional
   expiry. Played back through a loopback HTTP server, so any HLS player (for
   example `video_player`) can use it.

| | Android | iOS |
|---|---|---|
| Encrypted local HLS (`saveEncrypted`, `playbackUrl`, `assets`, `removeAsset`) | yes | yes |
| MP4 export (`exportMp4`) | yes | **no**, throws `UnsupportedError` |
| Background work | WorkManager | background `URLSession` |
| Content key wrapped by | Android Keystore | Keychain master key |
| Minimum OS | Android 10 (API 29) | iOS 15 |

- **Background and resumable.** Runs under WorkManager (Android) or a
  background `URLSession` (iOS), continues per segment, and survives the app
  being closed or the process being killed.
- **No FFmpeg.** Segments are fetched and decrypted in Kotlin; the final remux
  uses Android's own `MediaExtractor` and `MediaMuxer`. Nothing is re-encoded.
- **Both forms share one engine.** Playlist parsing, per-segment resume and
  the failure model below are the same for both.
- **Honest about failure.** Expired URLs, dropped connections and truncated
  segments each have a defined behaviour (below), and a fault-injection test
  suite checks it.

> **Status: v0.1, not published.** Android is the reference platform; iOS has
> the encrypted local HLS form only and has **not been run on a physical
> device or in the background yet** (see [iOS](#ios)). The engine, the encryption and
> the loopback server are covered by JVM tests. The `MediaMuxer` step, the
> Keystore wrapping, real process kills and playback in a real player are
> checked by hand on a device ([`tool/device_checks.md`](tool/device_checks.md)).
> So far they have been run on an Android 17 (API 37) emulator, an Android 10
> (API 29) emulator and one physical device (Xiaomi POCO F4, Android 14); the
> results, with what is still open, are at the end of that file. Numbers from
> one benchmark device are in [`tool/bench/`](tool/bench/README.md); they say
> nothing about other devices or networks. The iOS engine is covered by XCTest
> on a simulator (see [Development](#development)).

## Usage

```dart
import 'package:offline_hls/offline_hls.dart';

final hls = OfflineHls.instance;

hls.statusStream.listen((s) {
  print('${s.id}: ${s.phase.name} ${s.receivedBytes} bytes');
  if (s.phase == HlsJobPhase.failed && s.errorCode == HlsErrorCode.urlExpired) {
    // Ask your backend for a freshly signed URL, then:
    // hls.resume(s.id, newUrl: freshUrl);
  }
});

await hls.exportMp4(
  id: 'episode-1',
  url: Uri.parse('https://example.com/video/master.m3u8'),
  headers: {'Authorization': 'Bearer …'}, // optional
  outputPath: '${appDocumentsDir.path}/episode-1.mp4',
);

await hls.pause('episode-1');
await hls.resume('episode-1');
await hls.remove('episode-1'); // deletes segments and records, not a finished MP4
// exportMp4 is Android only: on iOS it throws UnsupportedError, use saveEncrypted.

final all = await hls.jobs(); // e.g. after the app restarted
```

### Encrypted local HLS

```dart
await hls.saveEncrypted(
  id: 'episode-1',
  url: Uri.parse('https://example.com/video/master.m3u8'),
  expiresIn: const Duration(days: 7), // optional, counted from completion
);
// Same status stream, pause, resume and remove as exportMp4. Wait for done.

try {
  final url = await hls.playbackUrl('episode-1'); // http://127.0.0.1:<port>/<token>/…/index.m3u8
  controller = VideoPlayerController.networkUrl(url); // or any HLS player
} on OfflineHlsException catch (e) {
  // e.code: assetNotFound, assetIncomplete or assetExpired (the asset is deleted)
}

await hls.stopPlayback();             // closes the server and forgets the token
final saved = await hls.assets();     // id, createdAt, expiresAt, sizeBytes, isExpired
await hls.removeAsset('episode-1');
```

How it is stored: a random 16-byte content key per asset; every segment is
AES-128-CBC encrypted (the HLS default IV, the media sequence number) into its
own file `seg-<n>.ts.enc`; the key is kept only as AES-256-GCM ciphertext under
a non-exportable Android Keystore key (`offline_hls_master`), or on iOS under a
256-bit master key kept in the Keychain. The player gets a generated playlist
with `#EXT-X-KEY` pointing at the server's `key` URL.

The playback server listens on `127.0.0.1` only, answers GET only, and every
URL carries a random per-session token (wrong token: 404). An expired asset
answers 410 and its files are deleted; a small marker stays, so it keeps
answering 410 and `playbackUrl()` keeps throwing `assetExpired` until you call
`removeAsset` (or save the same id again).

**Your app must allow cleartext HTTP to `127.0.0.1`**, because Android and iOS
block it by default. On iOS see [iOS](#ios). On Android add a network security config such as the one in
[`example/android/app/src/main/res/xml/network_security_config.xml`](example/android/app/src/main/res/xml/network_security_config.xml)
and reference it from your manifest with `android:networkSecurityConfig`.

**HTTP proxies.** If the device has a global or Wi-Fi HTTP proxy, players that
follow the system proxy (ExoPlayer, and so `video_player`) would send the
`127.0.0.1` requests to it. `playbackUrl()` therefore installs, once per
process, a `ProxySelector` that connects to loopback addresses directly and
leaves every other host to the selector that was there before. A player that
does not use `ProxySelector` (for example a Cronet-based data source) is not
covered.

#### What this protects, honestly

It stops the files from being copied off the device and played elsewhere, and
enforces expiry inside the app. It does **not** stop a determined user on a
rooted device, or another process that learns the session token while playback
is running. It is not DRM. Expiry is checked against the device clock, so a user who sets the clock back can extend it; enforce a hard limit on your server if that matters.

Limits: **MPEG-TS segments only** in this form (a playlist with `#EXT-X-MAP`,
i.e. fMP4/CMAF, fails with `unsupported_protocol`; MP4 export is unaffected),
and only the one rendition the URL resolves to. While a download is running,
the segment being fetched exists as a plaintext temporary file in the app's
private storage until it is committed; after a process kill that file stays
until the job runs again.

### MP4 export details

`outputPath` is an absolute path in storage your app owns, such as the app
documents directory. The package does not write to MediaStore or the gallery.
Android only; on iOS `exportMp4` throws `UnsupportedError`. On other platforms
every method throws `UnsupportedError`.

The example app in [`example/`](example) exports Apple's public `bipbop` test
stream and shows progress.

### iOS

Encrypted local HLS only in this version; `exportMp4` is not implemented.
iOS 15 or later (the podspec and the Swift package both say 15.0). Setup:

1. **Allow loopback HTTP.** `AVPlayer` (and so `video_player`) cannot load
   `http://127.0.0.1` under App Transport Security unless you add this to
   `ios/Runner/Info.plist`:

   ```xml
   <key>NSAppTransportSecurity</key>
   <dict>
     <key>NSAllowsLocalNetworking</key>
     <true/>
   </dict>
   ```

   The plugin does not set it for you. Source streams must be HTTPS (plain HTTP
   to `localhost` is accepted only in debug builds).
2. **Nothing else is required** for the downloads to continue while the app is
   in the background. The plugin implements
   `application(_:handleEventsForBackgroundURLSession:completionHandler:)` through
   Flutter's plugin lifecycle (nothing to add to your `AppDelegate`).

How it differs from Android:

- **Background work is a background `URLSession`** (identifier
  `offline_hls.<bundle id>`). The system keeps downloading while the app is
  suspended or killed (but not after the user force-quits it from the app
  switcher) and relaunches the app to deliver finished segments. One download
  task is created per segment, finished segments are re-encrypted and recorded
  one by one, and a relaunched app reattaches to the running tasks. There is no
  foreground service and no notification.
- **Key wrapping** uses AES-256-GCM under a master key in the Keychain
  (`offline_hls` / `offline_hls_master`, accessible after first unlock, this
  device only, not synced). Unlike app files, a Keychain item survives an app
  reinstall, but the downloaded files do not, so nothing is left to open.
- **Storage** is in Application Support (`offline_hls_jobs`,
  `offline_hls_assets`), excluded from backups, with file protection
  `completeUntilFirstUserAuthentication` so downloads run while the device is
  locked.
- While the app runs, a waiting job shows `waitingNetwork` or `queued`
  following the network. A download that is already running when the network
  drops shows `waitingNetwork` too; its transfers stay queued in the system and
  continue, back in `downloading`, when the network returns. While the app is
  suspended the phase is not updated.
- Retries: a segment is retried three times with backoff; after that the job
  is retried a few times (10 s, 20 s, ...) while the app is running, then
  fails with `network`. These timers do not run while the app is suspended.
- **Not verified on a device.** The engine and the loopback server are tested
  with XCTest on a simulator. The example app was also run on an iPhone 17
  simulator (iOS 27.0): it downloaded Apple's `bipbop` gear1 stream, played it
  back with `AVPlayer` through the loopback server (no `Range` support was
  needed), and after `simctl terminate` in the middle of a download the
  relaunched app finished the job, also when the app was reinstalled in
  between so that its data container moved (as an app update does). Not tried: the system relaunching the app
  to deliver background downloads, behaviour with the device locked, a
  force-quit from the app switcher, and anything on a physical device.

### Requirements

- Android `minSdk` 29.
- The plugin's manifest adds `INTERNET`, `ACCESS_NETWORK_STATE`,
  `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` and `POST_NOTIFICATIONS`,
  and declares WorkManager's foreground service as `dataSync`. Long downloads
  run as a foreground service with a progress notification. On Android 13+ the
  notification is only visible if your app has been granted the notification
  permission; the download runs without it. The notification texts are string
  resources (`offline_hls_*`) you can override.
- Release builds with R8: the plugin ships consumer ProGuard rules (see
  `android/consumer-rules.pro`), so no rules are needed in your app.

## Failure model

| Failure | Behaviour |
|---|---|
| Connection drops mid-segment | That segment is retried (three times, with backoff); completed segments are never fetched again. After the retries are spent the job is rescheduled by WorkManager a few times, then fails with `network`. |
| Process killed | WorkManager reschedules the job; progress is restored from disk and the download continues at the next segment. A half-written segment is discarded. |
| URL expired (HTTP 401, 403, 404, 410) | The job fails with `url_expired` and keeps its segments. Call `resume(id, newUrl: …)`. The first segment of the new URL is fetched once and compared with the stored one; if it differs, the download starts over instead of mixing two renditions. |
| Truncated or wrong-length segment | Rejected and fetched again, never appended. |
| HTML (or other non-media) answer where a segment should be | Fails with `unexpected_content`. |
| Source is AES-128 | Decrypted while downloading; each key is fetched once. |
| fMP4 (`#EXT-X-MAP`) in the encrypted form | Fails with `unsupported_protocol`. |
| SAMPLE-AES, or a `KEYFORMAT` other than `identity` | Fails with `unsupported_protocol`. |
| Live stream (no `#EXT-X-ENDLIST`), non-HTTPS URL | Fails with `unsupported_protocol`. (Plain HTTP to `localhost` is allowed only when the host app is debuggable.) |
| Out of storage | Fails with `no_space`. |
| `exportMp4` on iOS | Throws `UnsupportedError` before reaching native code. |
| Remux fails | Fails with `mux_failed`; the downloaded stream is kept. |

Error codes are available as `HlsErrorCode` constants: `url_expired`,
`network`, `no_space`, `unsupported_protocol`, `unexpected_content`,
`mux_failed`, `internal`.

## Non-goals and limits

- **No DRM.** Widevine and FairPlay content cannot be remuxed by an app. Use
  your player's own offline support (for example Media3 `DownloadService`).
- **iOS has the encrypted local HLS form only.** No MP4 export on iOS yet:
  `AVFoundation` cannot read MPEG-TS segments, so it needs a TS demuxer of its
  own.
- Encrypted local HLS is **not DRM** (see above) and supports MPEG-TS only.
- **No transcoding.** The MP4 contains the source codecs; if Android's
  `MediaMuxer` cannot hold them, the job fails with `mux_failed`.
- A master playlist is reduced to its **highest-bandwidth variant**. Separate
  audio, subtitle or alternate-language renditions (`#EXT-X-MEDIA`) are not
  downloaded. Streams with audio in separate renditions produce a video-only
  MP4.
- The MP4 step needs a video track; audio-only streams fail with `mux_failed`.
- No live streams, DASH, prefetching, subtitles or storage quotas.

## How it works

See [`docs/DESIGN.md`](docs/DESIGN.md) for the design and the full test plan.
The pieces, in `android/src/main/kotlin/com/arkarizdev/offline_hls/`:

- `engine/HlsPlaylist`, `engine/HlsDownloader`: parse the playlist, fetch up to
  four segments at once, decrypt, and hand them **in order** to a
  `SegmentSink`. Progress is recorded after every segment.
- `engine/SegmentSink`: the seam between download and result. `ConcatFileSink`
  appends everything to one file for the MP4 export.
- `engine/JobOutput`: what a job produces from the downloaded stream.
  `Mp4Output` repairs MPEG-TS continuity counters, remuxes with `MediaMuxer`
  into `<outputPath>.part`, and renames it into place.
- `engine/EncryptedHlsOutput`, `engine/AssetStore`, `engine/KeyWrapper`,
  `engine/LoopbackServer`: the encrypted form. `EncryptedHlsOutput` is a
  `JobOutput` whose sink encrypts each committed segment into the asset
  directory; `JobSpec.kind` selects the output.
- `engine/JobStore`, `engine/JobRunner`, `engine/DownloadWorker`: persisted job
  records with generation tokens, the Android-free job logic (tested on the
  JVM), and the WorkManager worker around it.
- `OfflineHlsPlugin`: the Pigeon host API; the contract is in
  [`pigeons/offline_hls_api.dart`](pigeons/offline_hls_api.dart).
- iOS, in `ios/offline_hls/Sources/offline_hls/`: `OfflineHlsPlugin.swift` and
  `Engine/` (`DownloadEngine` over a background `URLSession`, `HlsPlaylist`,
  `EncryptedHlsOutput`, `AssetStore`, `JobStore`, `KeychainKeyWrapper`,
  `LoopbackServer` on `NWListener`, `NetworkMonitor`).

## Development

```bash
flutter pub get
flutter analyze
flutter test
cd example && flutter pub get && flutter build apk --config-only --debug
cd android && ./gradlew :offline_hls:testDebugUnitTest
# iOS: build, then the XCTest suite on a simulator
cd example && flutter build ios --simulator --debug
cd ios && xcodebuild test -workspace Runner.xcworkspace -scheme Runner \
  -destination 'platform=iOS Simulator,name=iPhone 17'
```

Regenerate the Pigeon code with
`dart run pigeon --input pigeons/offline_hls_api.dart`.

The encrypted form is tested in `EncryptedHlsTest.kt` (round trip, playlist,
nothing readable at rest, end to end through the loopback server, server
security, kill and resume, fMP4 refusal).

The iOS tests are in `example/ios/RunnerTests/` (playlist parsing, re-encryption
round trip, asset store and tombstone, loopback server routes, and end-to-end
downloads against an in-process HTTP server with a default `URLSession`,
including resume after an interruption).

The fault-injection tests are in
`android/src/test/kotlin/com/arkarizdev/offline_hls/engine/ChaosTest.kt`. They
run a local HTTP server that drops connections, truncates bodies, expires URLs
and throttles bandwidth, and assert that the bytes handed to the remux step
equal the reference stream and that no already committed segment is requested
again. `MediaMuxer` does not run on the JVM, so the remux itself is not part of
that suite.

## License

MIT, see [`LICENSE`](LICENSE).
