# offline_hls — design

Status: v0.1 scope, Android only. iOS is not supported yet and the Dart API says so at runtime.

## What it is

A Flutter plugin that downloads an HLS stream for offline use **without FFmpeg**, in one of two forms:

1. **MP4 export** — a single portable `.mp4` file (share, edit, open in other apps).
2. **Encrypted local HLS** — segments kept as HLS, re-encrypted at rest with a per-asset key that is
   wrapped by the Android Keystore, with an optional expiry. Played back through a loopback HTTP
   server so any HLS player (e.g. `video_player`) can use it.

Both forms share one download engine: background (WorkManager), resumable per segment, and safe
across process death.

## Non-goals (v0.1)

- **DRM content (Widevine, FairPlay).** It cannot be remuxed or re-encrypted by an app. Use the
  player's own offline support (Media3 `DownloadService`, `AVAssetDownloadTask`) for that.
- DASH, iOS, prefetch for feeds, subtitles and alternate audio tracks, storage quotas. Possible later.
- Transcoding. Output is a remux of the source codecs; nothing is re-encoded.

## Engine

```
Dart API ──Pigeon──► OfflineHlsPlugin ──► WorkManager job ──► HlsDownloader
                                                             │  playlist → segments (resume per segment,
                                                             │  AES-128 source decrypt, TS continuity check)
                                                             ├─► MP4:  MediaExtractor + MediaMuxer → file
                                                             └─► HLS:  re-encrypt segments + rewritten playlist
JobStore (JSON on disk) records the spec and completed segments, so a new process resumes where the
old one died. Status reaches Dart through Pigeon.
```

### Failure model

| Failure | Behaviour |
|---|---|
| Connection drops mid-segment | Retry that segment with backoff; completed segments are never fetched again |
| Process killed | WorkManager reschedules; JobStore restores progress |
| URL expired (403/410) | Job fails with `url_expired`; the app calls `resume(id, newUrl)`. The first segment of the new URL is compared with the stored one so two renditions are never mixed |
| Truncated / wrong-length segment | Rejected and refetched, never appended |
| Source is AES-128 | Decrypted during download (key fetched once per key URI) |
| Source uses SAMPLE-AES or a KEYFORMAT other than identity | Fails with `unsupported_protocol` (that is DRM territory) |

## Encrypted local HLS

- On save: a random 16-byte **content key** per asset. Each segment is encrypted with AES-128-CBC
  (PKCS7) using the HLS default IV (the media sequence number, big-endian, 16 bytes). The playlist is
  rewritten with `#EXT-X-KEY:METHOD=AES-128,URI="key"` and relative segment URIs.
- The content key is stored only **wrapped**: AES-256-GCM with a non-exportable Android Keystore key
  (alias `offline_hls_master`). Metadata (`asset.json`) holds the wrapped key, `createdAt`,
  optional `expiresAt`, and the segment list.
- Playback: `playbackUrl(id)` starts (or reuses) a loopback server on `127.0.0.1` with a random port
  and a random 128-bit session token: `http://127.0.0.1:<port>/<token>/<id>/index.m3u8`. It serves
  the playlist, the encrypted segments, and the unwrapped key from memory. Wrong token → 404.
  Expired asset → 410 and the asset is deleted. `stopPlayback()` closes the server and forgets the
  token.
- Key wrapping sits behind a `KeyWrapper` interface so the logic can be tested on the JVM with a fake;
  the Keystore implementation is verified on a device.

### What this protects, honestly

It stops the files from being copied off the device and played elsewhere, and enforces expiry inside
the app. It does **not** stop a determined user on a rooted device, or another process that learns the
session token while playback is running. It is not DRM.

## Testing

- **JVM unit tests** (Gradle, no emulator): playlist parsing, TS continuity, resume, JobStore, the
  loopback server, encryption round trip.
- **Chaos tests** (JVM): a local fault-injecting HTTP server drops connections mid-segment, returns
  403 then accepts a refreshed URL, serves truncated segments, throttles bandwidth, and the job is
  cancelled mid-download and restarted from JobStore in a fresh engine instance. Assertion: the
  downloaded media bytes equal the reference stream byte-for-byte, and no completed segment is fetched
  twice.
- **Device-only** (run locally, not in CI): MP4 remux with MediaMuxer, Keystore wrapping, real process
  kill via `adb`, and the benchmark in `tool/bench/`.
