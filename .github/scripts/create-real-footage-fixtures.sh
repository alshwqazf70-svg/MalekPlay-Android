#!/usr/bin/env bash
set -euo pipefail

OUT="${1:-real-footage-evidence}"
SOURCE_URL="https://upload.wikimedia.org/wikipedia/commons/2/20/Fox_cubs_playing_in_an_English_garden.webm"
SOURCE="$OUT/source-1080p.webm"
mkdir -p "$OUT/variants" "$OUT/frames"

echo "Downloading CC0 camera footage..."
curl --fail --location --retry 4 --retry-all-errors --connect-timeout 30 "$SOURCE_URL" -o "$SOURCE"
test -s "$SOURCE"

echo "Validating source stream..."
ffprobe -v error -select_streams v:0 -show_entries stream=codec_name,width,height,r_frame_rate,pix_fmt -show_entries format=duration -of json "$SOURCE" > "$OUT/source-metadata.json"
grep -q '"width": 1920' "$OUT/source-metadata.json"
grep -q '"height": 1080' "$OUT/source-metadata.json"

# Use one identical 8-second interval for every rendition. A high-quality
# 1080p transcode is the reference; lower resolutions are downscaled from it.
# All files are H.264/yuv420p MP4 so the Android test uses a common decoder path.
START="00:00:08.000"
DURATION="8"
encode() {
  local label="$1" width="$2" height="$3" bitrate="$4"
  ffmpeg -hide_banner -loglevel error -y -ss "$START" -i "$SOURCE" -t "$DURATION" \
    -map 0:v:0 -an -vf "scale=${width}:${height}:flags=lanczos,fps=24,format=yuv420p" \
    -c:v libx264 -preset medium -profile:v high -level:v 4.1 \
    -b:v "$bitrate" -maxrate "$bitrate" -bufsize "$((${bitrate%k} * 2))k" \
    -g 48 -keyint_min 48 -sc_threshold 0 -movflags +faststart \
    "$OUT/variants/$label.mp4"
  ffprobe -v error -select_streams v:0 -show_entries stream=codec_name,width,height,avg_frame_rate,bit_rate,pix_fmt -show_entries format=duration,size -of json \
    "$OUT/variants/$label.mp4" > "$OUT/variants/$label.json"
  ffmpeg -hide_banner -loglevel error -y -ss 4 -i "$OUT/variants/$label.mp4" -frames:v 1 \
    "$OUT/frames/$label.png"
}

encode "1080p-reference" 1920 1080 3500k
encode "480p" 854 480 700k
encode "360p" 640 360 420k
encode "240p" 426 240 220k
encode "144p" 256 144 110k

# Create a same-timecode visual overview without rescaling the individual PNGs.
ffmpeg -hide_banner -loglevel error -y \
  -i "$OUT/frames/1080p-reference.png" -i "$OUT/frames/480p.png" \
  -i "$OUT/frames/360p.png" -i "$OUT/frames/240p.png" -i "$OUT/frames/144p.png" \
  -filter_complex "[0:v]scale=480:270:flags=lanczos[a];[1:v]scale=480:270:flags=lanczos[b];[2:v]scale=480:270:flags=lanczos[c];[3:v]scale=480:270:flags=lanczos[d];[4:v]scale=480:270:flags=lanczos[e];[a][b][c][d][e]hstack=inputs=5[out]" \
  -map "[out]" -frames:v 1 "$OUT/same-frame-resolution-overview.png"

(
  cd "$OUT"
  find source-1080p.webm variants frames same-frame-resolution-overview.png source-metadata.json -type f -print0 \
    | sort -z | xargs -0 sha256sum > SHA256SUMS.txt
)

echo "REAL_FOOTAGE_FIXTURES=PASS"
cat "$OUT/source-metadata.json"
for f in "$OUT"/variants/*.json; do echo "=== $f ==="; cat "$f"; done
