# offline_hls

Download an HLS (`.m3u8`) video stream on Android in the background and keep it
in one of two forms, without FFmpeg:

1. **MP4 export**: one portable `.mp4` file.
2. **Encrypted local HLS**: the segments stay HLS, re-encrypted at rest with a
   per-asset key that is wrapped by the Android Keystore, with an optional
   expiry. Played back through a loopback HTTP server, so any HLS player (for
   example `video_player`) can use it.

- **Background and resumable.** Runs under WorkManager, continues per segment,
  and survives the app being closed or the process being killed.
- **No FFmpeg.** Segments are fetched and decrypted in Kotlin; the final remux
  uses Android's own `MediaExtractor` and `MediaMuxer`. Nothing is re-encoded.
- **Both forms share one engine.** Playlist parsing, per-segment resume and
  the failure model below are the same for both.
- **Honest about failure.** Expired URLs, dropped connections and truncated
  segments each have a defined behaviour (below), and a fault-injection test
  suite checks it.

> **Status: v0.1, Android only, not published.** The engine, the encryption and
> the loopback server are covered by JVM tests. The `MediaMuxer` step, the
> Keystore wrapping, real process kills and playback in a real player are
> checked by hand on a device ([`tool/device_checks.md`](tool/device_checks.md)).
> So far they have been run on an Android 17 (API 37) emulator, an Android 10
> (API 29) emulator and one physical device (Xiaomi POCO F4, Android 14); the
> results, with what is still open, are at the end of that file. Numbers from
> one benchmark device are in [`tool/bench/`](tool/bench/README.md); they say
> nothing about other devices or networks.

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
a non-exportable Android Keystore key (`offline_hls_master`). The player gets a
generated playlist with `#EXT-X-KEY` pointing at the server's `key` URL.

The playback server listens on `127.0.0.1` only, answers GET only, and every
URL carries a random per-session token (wrong token: 404). An expired asset
answers 410 and its files are deleted.

**Your app must allow cleartext HTTP to `127.0.0.1`**, because Android blocks
it by default. Add a network security config such as the one in
[`example/android/app/src/main/res/xml/network_security_config.xml`](example/android/app/src/main/res/xml/network_security_config.xml)
and reference it from your manifest with `android:networkSecurityConfig`.

**HTTP proxies.** If the device has a global or Wi-Fi HTTP proxy, players that
follow the system proxy (ExoPlayer, and so `video_player`) would send the
`127.0.0.1` requests to it. `playbackUrl()` therefore installs, once per
process, a `ProxySelector` that connects to loopback addresses directly and
leaves every other host to the selector that was there before. A player that
does not use `ProxySelector` (for example a Cronet-based data source) is not
covered.

**Expiry during playback.** The first request after an asset expires gets 410
and deletes the files; a player that retries then gets 404. After an expiry
in the middle of playback the app therefore sees the asset as missing
(`assetNotFound`), not as expired.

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
On other platforms every method throws `UnsupportedError`.

The example app in [`example/`](example) exports Apple's public `bipbop` test
stream and shows progress.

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
| Remux fails | Fails with `mux_failed`; the downloaded stream is kept. |

Error codes are available as `HlsErrorCode` constants: `url_expired`,
`network`, `no_space`, `unsupported_protocol`, `unexpected_content`,
`mux_failed`, `internal`.

## Non-goals and limits

- **No DRM.** Widevine and FairPlay content cannot be remuxed by an app. Use
  your player's own offline support (for example Media3 `DownloadService`).
- **Android only.** There is no iOS implementation.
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

## Development

```bash
flutter pub get
flutter analyze
flutter test
cd example && flutter pub get && flutter build apk --config-only --debug
cd android && ./gradlew :offline_hls:testDebugUnitTest
```

Regenerate the Pigeon code with
`dart run pigeon --input pigeons/offline_hls_api.dart`.

The encrypted form is tested in `EncryptedHlsTest.kt` (round trip, playlist,
nothing readable at rest, end to end through the loopback server, server
security, kill and resume, fMP4 refusal).

The fault-injection tests are in
`android/src/test/kotlin/com/arkarizdev/offline_hls/engine/ChaosTest.kt`. They
run a local HTTP server that drops connections, truncates bodies, expires URLs
and throttles bandwidth, and assert that the bytes handed to the remux step
equal the reference stream and that no already committed segment is requested
again. `MediaMuxer` does not run on the JVM, so the remux itself is not part of
that suite.

## License

MIT, see [`LICENSE`](LICENSE).
