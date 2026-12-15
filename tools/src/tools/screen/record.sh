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

# The screen is read from the kernel, not through X: a grab through X keeps the X server
# busy, and everything that draws or moves the pointer then waits behind it.
sudo -n true 2>/dev/null || { echo "reading the screen needs sudo without a password on the device" >&2; exit 2; }
card=$(ls /sys/class/drm | sed -n 's/^\(card[0-9]*\)-.*/\1/p' | head -n 1)
[ -n "$card" ] || { echo "no display card under /sys/class/drm" >&2; exit 2; }
kms=(-device "/dev/dri/$card" -f kmsgrab)

# The pointer is a plane of its own, so the screen's plane never shows it. Its picture is
# taken here, and drawn into the video afterwards at each place the plan moved it to.
if [ "$MOUSE" = 1 ]; then
  # <plane id> <x> <y> of the one lit plane that is smaller than the screen
  read -r plane px py < <(sudo cat "/sys/kernel/debug/dri/${card#card}/state" | awk -v full="$SIZE" '
    /^plane\[/ { id = $1; gsub(/[^0-9]/, "", id) }
    /fb=/      { lit = ($1 != "fb=0") }
    /crtc-pos=/ && lit { split($1, a, /[=+]/); if (a[2] != full) print id, a[3], a[4] }' | tail -n 1)
  [ -n "$plane" ] || { echo "the pointer is not on the screen" >&2; exit 2; }
  eval "$(xdotool getmouselocation --shell </dev/null)"
  # the plane sits up and left of the pointer by the picture's hot spot
  hx=$((X - px)) hy=$((Y - py))
  sudo ffmpeg -nostdin -hide_banner -loglevel error "${kms[@]}" -plane_id "$plane" -i - \
    -vf hwdownload,format=bgra -frames:v 1 -y "$d/pointer.png" </dev/null \
    || { echo "cannot read the pointer's picture" >&2; exit 2; }
  # where the picture is drawn, as a sum over the moves so far: x0 + dx*gte(t,when) + ...
  xs=("$px") ys=("$py") lx=$px ly=$py
fi

# ffmpeg refuses an expression nested deeper than 100, so the terms are added in pairs
sum() {
  local -a a=("$@") b
  local i
  while [ ${#a[@]} -gt 1 ]; do
    b=()
    for ((i = 0; i + 1 < ${#a[@]}; i += 2)); do b+=("(${a[i]}+${a[i + 1]})"); done
    [ $((${#a[@]} % 2)) -eq 1 ] && b+=("${a[-1]}")
    a=("${b[@]}")
  done
  echo "${a[0]}"
}

# No stream probing: it holds the first third of a second back, then encodes it in a burst.
# -t is an input option: after -i, with -copyts, it stops the recording after two frames
# showinfo logs each frame's wall-clock stamp; setpts then makes the file start at zero
# checksum=0: the checksum is a whole core's work at 1080p, and only the host reads one
sudo ffmpeg -nostdin -hide_banner -nostats -loglevel info -use_wallclock_as_timestamps 1 \
  -fpsprobesize 0 -analyzeduration 0 "${kms[@]}" -framerate "$FPS" -t "$DUR" -i - \
  -copyts -vf "hwdownload,format=bgr0,showinfo=checksum=0,setpts=PTS-STARTPTS" \
  -c:v libx264rgb -qp 0 -preset ultrafast -y "$d/recording.mkv" \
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
  if [ "$MOUSE" = 1 ] && [ "${xdo%% *}" = mousemove ]; then
    read -r _ mx my _ <<< "$xdo"
    printf -v when '%d.%06d' $(((b - f0us) / 1000000)) $(((b - f0us) % 1000000))
    xs+=("$((mx - hx - lx))*gte(t,$when)") ys+=("$((my - hy - ly))*gte(t,$when)")
    lx=$((mx - hx)) ly=$((my - hy))
  fi
done < <(plan)

wait "$ff"
rc=$?
ff=
if [ $rc -ne 0 ]; then
  echo "the recorder failed:" >&2
  tail -n 5 "$d/ff.log" >&2
  exit 3
fi

if [ "$MOUSE" = 1 ]; then
  echo "[0:v][1:v]overlay=x='$(sum "${xs[@]}")':y='$(sum "${ys[@]}")':format=rgb" > "$d/draw"
  # passthrough keeps every frame and its stamp; rgb keeps the other pixels as recorded
  ffmpeg -nostdin -hide_banner -loglevel error -i "$d/recording.mkv" -i "$d/pointer.png" \
    -/filter_complex "$d/draw" -fps_mode passthrough -c:v libx264rgb -qp 0 -preset ultrafast -y "$d/shown.mkv" </dev/null \
    || { echo "cannot draw the pointer into the recording" >&2; exit 3; }
  mv "$d/shown.mkv" "$d/recording.mkv"
fi

tar -C "$d" -cf - recording.mkv inputs.log notes.log
