#!/data/data/com.termux/files/usr/bin/bash
# DESC: MediaCodec hardware-decode test for Termux mpv (and ffmpeg with --ffmpeg).
# ARGS: [--ffmpeg] [case ...]   cases: caps h264 hevc10 vp9 av1_hdr10 vvc hi10 zerocopy auto seek seekmid kill lazy fork nologin (default: all)
# Prints one "PASS|FAIL <case> <reason>" line per case; exit 0 only if all pass.
# Fixtures: /sdcard/Movies/hwdec-fixtures (made by make-fixtures.sh on comrade).
# Every player runs under `timeout -s KILL` so a hang can never leave a process behind.
D=/sdcard/Movies/hwdec-fixtures
L=$HOME/tests/termux/logs/mpv-hwdec-$(date +%Y%m%d-%H%M%S)
mkdir -p "$L" "$HOME/tests/termux/logs"
FF=0; [ "$1" = "--ffmpeg" ] && { FF=1; shift; }
CASES=${*:-"caps h264 hevc10 vp9 av1_hdr10 vvc hi10 zerocopy auto seek seekmid kill lazy fork nologin"}
rc=0
# mpv/ffmpeg already running before the test (the user's own) are never flagged or killed
PRE=" $(pgrep -x 'mpv|ffmpeg' | tr '\n' ' ')"
pass() { echo "PASS $1 $2"; }
fail() { echo "FAIL $1 $2"; rc=1; }

# run <case> <args...>  -> exit status (137 = killed by timeout = hang)
run() { local c=$1; shift; timeout -s KILL 40 "$@" >"$L/$c.log" 2>&1; }
mpvhw() { local c=$1 f=$2; shift 2
  run "$c" mpv --no-config --vo=null --ao=null -v --hwdec=mediacodec-copy "$@" "$D/$f"; }
hw_used() { grep -q "Using hardware decoding (mediacodec-copy)" "$L/$1.log"; }

hwcase() { local c=$1 f=$2; shift 2
  mpvhw "$c" "$f" --frames=200 "$@"; local s=$?
  if [ $s = 137 ]; then fail "$c" hang
  elif [ $s != 0 ]; then fail "$c" "exit $s"
  elif ! hw_used "$c"; then fail "$c" "software decode"
  else return 0; fi
  return 1
}

for c in $CASES; do case $c in
  caps) # what the Float player needs from libmpv (mpv rev 7)
    miss=""
    mpv --gpu-context=help 2>&1 | grep -qw android || miss="$miss gpu-context:android"
    vos=$(mpv --vo=help 2>&1)
    echo "$vos" | grep -qw mediacodec_embed || miss="$miss vo:mediacodec_embed"
    echo "$vos" | grep -qw gpu-next || miss="$miss vo:gpu-next"
    nm -D --defined-only "$PREFIX/lib/libmpv.so" | grep -qw mpv_render_context_create || miss="$miss mpv_render_context_create"
    [ -z "$miss" ] && pass caps ok || fail caps "missing:$miss" ;;
  h264)   hwcase h264 h264_1080p.mp4 && pass h264 ok ;;
  hevc10) hwcase hevc10 hevc10_2160p.mkv && pass hevc10 ok ;;
  vp9)    hwcase vp9 vp9_1080p.webm && pass vp9 ok ;;
  av1_hdr10)
    if hwcase av1_hdr10 av1_hdr10_2160p.mkv --vf=lavfi=[showinfo]; then
      # every frame 0..N decoded, no gaps, N >= 199 (the filter chain may read a couple past --frames)
      n=$(grep -c "showinfo.* n: *[0-9]" "$L/av1_hdr10.log")
      last=$(grep -o "showinfo.* n: *[0-9]*" "$L/av1_hdr10.log" | tail -1 | grep -o "[0-9]*$")
      { [ "$n" -ge 200 ] && [ "$last" = $((n-1)) ]; } || { fail av1_hdr10 "frames: $n, last n=$last (gap or short)"; continue; }
      # HDR tags must survive. Copy mode gets 8-bit (YUV420Flexible) from Codec2: known limit,
      # reported as a note; the Float player uses zero-copy surface output, which keeps 10-bit.
      if grep -q "bt.2020/pq" "$L/av1_hdr10.log"; then
        grep -q "Decoder format: .* p010" "$L/av1_hdr10.log" && pass av1_hdr10 "ok 10-bit" || pass av1_hdr10 "ok (NOTE: copy mode is 8-bit)"
      else fail av1_hdr10 "HDR tags lost"; fi
    fi ;;
  vvc)
    mpvhw vvc vvc_1080p.mkv --frames=200; s=$?
    if [ $s = 137 ]; then fail vvc hang
    elif [ $s != 0 ]; then fail vvc "exit $s"
    elif hw_used vvc; then fail vvc "claims hardware"
    else pass vvc "software fallback"; fi ;;
  hi10) # H.264 High 10: MediaCodec exists for H.264 but not this profile -> must fall back, not hang
    mpvhw hi10 h264hi10_1080p.mp4 --frames=100; s=$?
    if [ $s = 137 ]; then fail hi10 hang; elif [ $s != 0 ]; then fail hi10 "exit $s"
    elif hw_used hi10; then pass hi10 "hardware (profile accepted)"; else pass hi10 "software fallback"; fi ;;
  zerocopy|auto) # no Android surface in a CLI: zero-copy / auto must fall back or work, never hang
    [ $c = zerocopy ] && hw=mediacodec || hw=auto
    run $c mpv --no-config --vo=null --ao=null -v --hwdec=$hw --frames=100 "$D/h264_1080p.mp4"; s=$?
    if [ $s = 137 ]; then fail $c hang; elif [ $s != 0 ]; then fail $c "exit $s"; else pass $c "exit 0"; fi ;;
  seekmid) # loop a 1 s section 3 times -> seeks (codec flush) while hardware decoding is running
    hwcase seekmid h264_1080p.mp4 --start=1 --end=2 --loop-file=3 && {
      k=$(grep -c "Run command: seek\|seek.*reason\|\[cplayer\] .*[Ss]eek" "$L/seekmid.log")
      pass seekmid "ok (seek log lines: $k)"; } ;;
  nologin) # no profile.d (plain `ssh host cmd`, RUN_COMMAND, Termux:Boot): only termux-exec is preloaded
    run nologin env LD_PRELOAD="$PREFIX/lib/libtermux-exec-ld-preload.so" mpv --no-config --vo=null --ao=null -v --hwdec=mediacodec-copy --frames=100 "$D/h264_1080p.mp4"; s=$?
    if [ $s = 137 ]; then fail nologin hang; elif [ $s != 0 ]; then fail nologin "exit $s"
    elif hw_used nologin; then pass nologin ok; else fail nologin "software decode"; fi ;;
  seek)   hwcase seek h264_1080p.mp4 --start=50% --frames=60 && pass seek ok ;;
  kill)
    mpv --no-config --vo=null --ao=null -v --hwdec=mediacodec-copy "$D/av1_hdr10_2160p.mkv" >"$L/kill.log" 2>&1 &
    p=$!; sleep 3; kill -TERM $p 2>/dev/null
    for i in 1 2 3 4 5; do kill -0 $p 2>/dev/null || break; sleep 1; done
    if kill -0 $p 2>/dev/null; then kill -KILL $p; fail kill "alive 5 s after SIGTERM"
    elif ! hw_used kill; then fail kill "was not hardware decoding"; else pass kill ok; fi
    wait $p 2>/dev/null ;;
  lazy) # termux-binder-pool must be preloaded, yet a program that never uses MediaCodec gets no binder threads
    bash -c 'sleep 3' & p=$!; sleep 1
    if ! tr '\0' '\n' < /proc/$p/environ | grep -q '^LD_PRELOAD=.*libtermux-binder-pool.so'; then fail lazy "termux-binder-pool not in LD_PRELOAD"
    else n=$(cat /proc/$p/task/*/comm | grep -c binder); [ "$n" = 0 ] && pass lazy "0 binder threads" || fail lazy "$n binder threads in plain bash"; fi
    wait $p ;;
  fork) # mpv as a child of another shell (how scripts launch it)
    run fork bash -c "mpv --no-config --vo=null --ao=null -v --hwdec=mediacodec-copy --frames=50 '$D/h264_1080p.mp4' & wait"; s=$?
    if [ $s = 137 ]; then fail fork hang; elif [ $s != 0 ]; then fail fork "exit $s"
    elif hw_used fork; then pass fork ok; else fail fork "software decode"; fi ;;
  *) fail "$c" "unknown case" ;;
esac; done

if [ $FF = 1 ]; then
  run ff_dec ffmpeg -nostdin -hide_banner -c:v h264_mediacodec -i "$D/h264_1080p.mp4" -f null -; s=$?
  [ $s = 0 ] && pass ff_dec ok || { [ $s = 137 ] && fail ff_dec hang || fail ff_dec "exit $s"; }
  run ff_enc ffmpeg -nostdin -hide_banner -i "$D/h264_1080p.mp4" -pix_fmt nv12 -c:v h264_mediacodec -f null -; s=$?
  [ $s = 0 ] && pass ff_enc ok || { [ $s = 137 ] && fail ff_enc hang || fail ff_enc "exit $s"; }
fi

sleep 1
# match by process name: termux-exec rewrites argv so the cmdline starts with the full path
new=""; for q in $(pgrep -x 'mpv|ffmpeg'); do case "$PRE " in *" $q "*) ;; *) new="$new $q";; esac; done
if [ -n "$new" ]; then fail orphans "pids:$new"; kill -KILL $new; else pass orphans none; fi
echo "logs: $L"
exit $rc
