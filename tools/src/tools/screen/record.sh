# The device half of `bb screen record`. Piped over ssh on every call, never installed.
# Records the display losslessly and plays the plan against the first frame's clock.
#
# In, from the header the host puts in front of this file:
#   DISPLAY XAUTHORITY FPS DUR SIZE STILL_TIMEOUT MOUSE RELEASE, and plan() printing
#   one `<µs from the first frame> <step index> <xdotool arguments>` line per input.
# Out: a tar of recording.mkv, inputs.log and notes.log on stdout.

d=$(mktemp -d /dev/shm/ujima-record.XXXXXX) || exit 1
ff=

# notes go into the tar, away from what ssh itself prints; a failed run prints them
exec 3>&2 2>"$d/notes.log"

finish() {
  rc=$?
  [ -n "$RELEASE" ] && xdotool $RELEASE </dev/null
  [ -n "$ff" ] && kill "$ff" 2>/dev/null
  [ $rc -ne 0 ] && cat "$d/notes.log" >&3
  rm -rf "$d"
}
trap finish EXIT

grab() { maim -f bmp "$d/$1" </dev/null || { echo "cannot grab $DISPLAY" >&2; exit 2; }; }

# a defined start: the screen has stopped changing, or STILL_TIMEOUT passed
grab a
t0=${EPOCHREALTIME/[.,]/}
same=0
state=moving
while :; do
  sleep 0.25
  grab b
  if cmp -s "$d/a" "$d/b"; then same=$((same + 1)); else same=0; fi
  mv "$d/b" "$d/a"
  ms=$(( (${EPOCHREALTIME/[.,]/} - t0) / 1000 ))
  if [ $same -ge 2 ]; then state=still; break; fi
  if [ $ms -ge $((STILL_TIMEOUT * 1000)) ]; then break; fi
done
echo "start $state $ms" >&2
# a 24-bit bmp is a 54-byte header and the pixels: all zero bytes = nothing drawn
[ "$(tail -c +55 "$d/a" | tr -d '\0' | wc -c)" -eq 0 ] && echo blank >&2
rm -f "$d/a"

# -t is an input option: after -i, with -copyts, it stops the recording after two frames
# showinfo logs each frame's wall-clock stamp; setpts then makes the file start at zero
ffmpeg -nostdin -hide_banner -nostats -loglevel info -use_wallclock_as_timestamps 1 \
  -f x11grab -draw_mouse "$MOUSE" -framerate "$FPS" -video_size "$SIZE" -t "$DUR" -i "$DISPLAY" \
  -copyts -vf showinfo,setpts=PTS-STARTPTS -c:v libx264rgb -qp 0 -preset ultrafast -y "$d/recording.mkv" \
  </dev/null >/dev/null 2>"$d/ff.log" &
ff=$!

# time zero is the first frame's own stamp
tries=0
until f0=$(grep -m1 -o 'pts_time:[0-9.]*' "$d/ff.log" 2>/dev/null); do
  if ! kill -0 "$ff" 2>/dev/null || [ $tries -gt 1000 ]; then
    echo "the recorder gave no frame:" >&2
    tail -n 5 "$d/ff.log" >&2
    exit 3
  fi
  tries=$((tries + 1))
  sleep 0.005
done
f0=${f0#pts_time:}
frac=${f0#*.}000000
f0us=$(( ${f0%.*} * 1000000 + 10#${frac:0:6} ))

: > "$d/inputs.log"
while read -r at idx xdo; do
  rem=$(( f0us + at - ${EPOCHREALTIME/[.,]/} ))
  if [ $rem -gt 0 ]; then
    printf -v nap '%d.%06d' $((rem / 1000000)) $((rem % 1000000))
    sleep "$nap"
  fi
  a=${EPOCHREALTIME/[.,]/}
  xdotool $xdo </dev/null || echo "xdotool failed on step $idx" >&2
  b=${EPOCHREALTIME/[.,]/}
  echo "$idx $((a - f0us)) $((b - f0us))" >> "$d/inputs.log"
done < <(plan)

wait "$ff"
rc=$?
ff=
if [ $rc -ne 0 ]; then
  echo "the recorder failed:" >&2
  tail -n 5 "$d/ff.log" >&2
  exit 3
fi

tar -C "$d" -cf - recording.mkv inputs.log notes.log
