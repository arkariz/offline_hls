# offline_hls

Download an HLS (`.m3u8`) video stream on Android in the background and save
it as **one `.mp4` file**, without FFmpeg.

- **Background and resumable.** Runs under WorkManager, continues per segment,
  and survives the app being closed or the process being killed.
- **No FFmpeg.** Segments are fetched and decrypted in Kotlin; the final remux
  uses Android's own `MediaExtractor` and `MediaMuxer`. Nothing is re-encoded.
- **Honest about failure.** Expired URLs, dropped connections and truncated
  segments each have a defined behaviour (below), and a fault-injection test
  suite checks it.

> **Status: v0.1, Android only, not published.** The engine is covered by JVM
> tests. The `MediaMuxer` step and real process kills are checked by hand on a
> device ([`tool/device_checks.md`](tool/device_checks.md)); this repository does
> not claim they have been run on any particular device. No performance numbers
> are published; see [`tool/bench/`](tool/bench/README.md) for how to measure
> your own.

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

## Failure model

| Failure | Behaviour |
|---|---|
| Connection drops mid-segment | That segment is retried (three times, with backoff); completed segments are never fetched again. After the retries are spent the job is rescheduled by WorkManager a few times, then fails with `network`. |
| Process killed | WorkManager reschedules the job; progress is restored from disk and the download continues at the next segment. A half-written segment is discarded. |
| URL expired (HTTP 401, 403, 404, 410) | The job fails with `url_expired` and keeps its segments. Call `resume(id, newUrl: …)`. The first segment of the new URL is fetched once and compared with the stored one; if it differs, the download starts over instead of mixing two renditions. |
| Truncated or wrong-length segment | Rejected and fetched again, never appended. |
| HTML (or other non-media) answer where a segment should be | Fails with `unexpected_content`. |
| Source is AES-128 | Decrypted while downloading; each key is fetched once. |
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

The fault-injection tests are in
`android/src/test/kotlin/com/arkarizdev/offline_hls/engine/ChaosTest.kt`. They
run a local HTTP server that drops connections, truncates bodies, expires URLs
and throttles bandwidth, and assert that the bytes handed to the remux step
equal the reference stream and that no already committed segment is requested
again. `MediaMuxer` does not run on the JVM, so the remux itself is not part of
that suite.

## License

MIT, see [`LICENSE`](LICENSE).
