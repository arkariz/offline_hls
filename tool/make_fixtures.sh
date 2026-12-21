#!/usr/bin/env bash
# Regenerates the media in android/src/androidTest/assets. Needs ffmpeg and
# ffprobe (a development tool here, not a dependency of the package).
#
# Period "a" (3.6 s) and "b" (5 s) both start near 0.1 s, as a stream does
# after EXT-X-DISCONTINUITY. The audio starts 93 ms before the video. The .txt
# files hold the timestamps of every frame (microseconds) as ffprobe sees them.
set -euo pipefail
OUT="$(cd "$(dirname "$0")/.." && pwd)/android/src/androidTest/assets"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
mkdir -p "$OUT"; cd "$TMP"

make() { # name seconds tone
  local v=(-f lavfi -i "testsrc2=size=160x90:rate=30,hue=h=$3")
  local a=(-f lavfi -i "sine=frequency=$3:sample_rate=44100")
  local vc=(-c:v libx264 -profile:v main -bf 2 -g 30 -b:v 80k -pix_fmt yuv420p)
  local ac=(-c:a aac -b:a 48k)
  local hls=(-muxdelay 0 -muxpreload 0 -f hls -hls_time 2 -hls_playlist_type vod)
  local shift=(-output_ts_offset 0.1)
  ffmpeg -v error -y "${v[@]}" "${a[@]}" -t "$2" -vf setpts=PTS+0.07/TB -fps_mode passthrough "${vc[@]}" "${ac[@]}" "${shift[@]}" "${hls[@]}" -hls_segment_filename "$1-av-%d.ts" "$1-av.m3u8"
  # The separate renditions carry the same tracks on the same clock.
  ffmpeg -v error -y -copyts -i <(cat "$1"-av-?.ts) -map 0:v -c copy -copyts "${hls[@]}" -hls_segment_filename "$1-v-%d.ts" "$1-v.m3u8" -map 0:a -c copy -copyts "${hls[@]}" -hls_segment_filename "$1-a-%d.ts" "$1-a.m3u8"
  ffmpeg -v error -y -copyts -i <(cat "$1"-av-?.ts) -map 0 -c copy -bsf:a aac_adtstoasc -copyts "${hls[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "$1-fav-init" -hls_segment_filename "$1-fav-%d.m4s" "$1-fav.m3u8" \
    -map 0:v -c copy -copyts "${hls[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "$1-fv-init" -hls_segment_filename "$1-fv-%d.m4s" "$1-fv.m3u8" \
    -map 0:a -c copy -bsf:a aac_adtstoasc -copyts "${hls[@]}" -hls_segment_type fmp4 -hls_fmp4_init_filename "$1-fa-init" -hls_segment_filename "$1-fa-%d.m4s" "$1-fa.m3u8"
  for k in av v a; do cat "$1-$k"-?.ts > "$OUT/$1-$k.ts"; done
  for k in fav fv fa; do cp "$1-$k-init" "$OUT/$1-$k.init"; cat "$1-$k"-?.m4s > "$OUT/$1-$k.m4s"; done
  for s in v a; do
    ffprobe -v error -select_streams $s -show_entries packet=pts -of csv=p=0 "$OUT/$1-av.ts" | tr -d ', ' | grep . | awk '{printf "%d\n", $1*100/9}' > "$OUT/$1-$s.txt"
  done
}
make a 3.6 40
make b 5 200
ls -l "$OUT"
