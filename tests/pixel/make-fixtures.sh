#!/usr/bin/env bash
# DESC: Make the 10 s hwdec test fixtures and put them on the Pixel (/sdcard/Movies/hwdec-fixtures/).
# Runs on comrade. The VVC fixture is encoded on the Pixel (comrade's ffmpeg has no libvvenc).
set -euo pipefail
OUT="$(cd "$(dirname "$0")" && pwd)/fixtures"
PHONE=system@100.69.13.12
DEST=/sdcard/Movies/hwdec-fixtures
mkdir -p "$OUT"

src() { # $1 size  $2 rate
  echo -f lavfi -i "testsrc2=size=$1:rate=$2:duration=10" -f lavfi -i "sine=frequency=440:duration=10"
}
enc() { ffmpeg -hide_banner -loglevel error -y "$@"; }

enc $(src 1920x1080 30) -c:v libx264 -pix_fmt yuv420p -c:a aac "$OUT/h264_1080p.mp4"
enc $(src 3840x2160 30) -c:v libx265 -pix_fmt yuv420p10le -x265-params log-level=error -c:a aac "$OUT/hevc10_2160p.mkv"
enc $(src 3840x2160 60) -vf setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc \
  -c:v libsvtav1 -preset 10 -pix_fmt yuv420p10le \
  -svtav1-params "enable-hdr=1:mastering-display=G(0.17,0.797)B(0.131,0.046)R(0.708,0.292)WP(0.3127,0.329)L(1000,0.0001):content-light=1000,400" \
  -color_primaries bt2020 -color_trc smpte2084 -colorspace bt2020nc -c:a libopus "$OUT/av1_hdr10_2160p.mkv"
ffmpeg -hide_banner -loglevel error -y -f lavfi -i "testsrc2=size=1280x2856:rate=30:duration=10" -c:v libx264 -pix_fmt yuv420p -an "$OUT/videoonly_portrait.mp4"   # screen-recording shape, no audio
enc $(src 1920x1080 30) -c:v libx264 -pix_fmt yuv420p10le -c:a aac "$OUT/h264hi10_1080p.mp4"
enc $(src 1920x1080 30) -c:v libvpx-vp9 -deadline realtime -cpu-used 8 -pix_fmt yuv420p -c:a libopus "$OUT/vp9_1080p.webm"

ffmpeg -hide_banner -loglevel error -y -f lavfi -i "sine=frequency=330:duration=90" -c:a libopus -b:a 96k "$OUT/tone.opus"   # audio-only
ssh -p 8022 "$PHONE" "mkdir -p $DEST"
scp -q -P 8022 "$OUT"/*.mp4 "$OUT"/*.mkv "$OUT"/*.webm "$OUT"/*.opus "$PHONE:$DEST/"
ssh -p 8022 "$PHONE" "cd $DEST && ffmpeg -hide_banner -loglevel error -y -i h264_1080p.mp4 -c:v libvvenc -preset faster -c:a copy vvc_1080p.mkv"

# gesture scrub test: a 2-minute clip (fine vs fast scrub needs length)
ssh -p 8022 "$PHONE" "cd $DEST && ffmpeg -hide_banner -loglevel error -nostdin -y -stream_loop 11 -i h264_1080p.mp4 -c copy h264_long.mp4"

# browser tests: a 2-song "album" folder (sorts first in the fixture listing)
ssh -p 8022 "$PHONE" "cd $DEST && mkdir -p album && cp tone.opus 'album/01 tone.opus' && cp tone.opus 'album/02 tone.opus'"

ssh -p 8022 "$PHONE" "cd $DEST && for f in *; do printf '%s ' \$f; ffprobe -v error -select_streams v:0 -show_entries stream=codec_name,pix_fmt,width,height,color_transfer -of csv=p=0 \$f; done"
