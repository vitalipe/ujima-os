(ns tools.cmd.screen
  "Host-side commands that look at and drive the SCREEN of a running ujima dev device over ssh,
   the way a user would: shot -> click/type/key -> shot, and record for what happens in between.

     shot <ip>           pull a one-frame PNG of :0 to the host (a quick look / for Claude to verify),
                         once the screen has stopped changing; --now takes it at once.
     click <ip> x y      synthetic pointer click at (x,y) on :0 (xdotool).
     type <ip> <text>    type a literal string on :0 (xdotool).
     key <ip> <chord>    send a key/chord on :0 — e.g. ctrl+f, Return, super+2 (xdotool).
     record <ip> <command>...
                         record :0 while a list of timed inputs plays: a video and a report of
                         what changed and when (tools.screen.record).
     compare <dir> <dir> <box>
                         two recordings of the same commands, input by input (tools.screen.compare).
     frames <dir> [<dir>] <from>-<to> <box>
                         consecutive frames of a recording as one picture (tools.screen.frames).

   Screenshot pixels map 1:1 to xdotool coords. The device tools (maim, xdotool, ffmpeg) are baked
   DEV-ONLY by the dev stage. `bb dev vnc` is the interactive mirror, for a person."
  (:require [clojure.string :as str]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [tools.cmd.dev :as dev]
            [tools.screen.record :as record]
            [tools.screen.compare :as compare]
            [tools.screen.frames :as frames]))


;; frames this far apart, and this many in a row unchanged, make a screen still
(def ^:private still-gap-s 0.25)
(def ^:private still-frames 2)


(defn- frame-cmd
  "A shell script for the device that writes one PNG frame to stdout and a report to stderr.

   With STILL?, it grabs raw frames until STILL-FRAMES in a row match the one before (or
   TIMEOUT-S passes) and writes that frame, reporting `still <ms>` or `moving <ms>`.
   It reports `blank` for a frame with nothing in it: X draws nothing when no display is
   connected. The frames live in /tmp and are removed on exit."
  [display xauth still? timeout-s]
  (str "export DISPLAY=" display " XAUTHORITY=" xauth "; "
       "d=$(mktemp -d /tmp/ujima-shot.XXXXXX) || exit 1; "
       "trap 'rm -rf \"$d\"' EXIT; "
       (if-not still?
         "maim \"$d/p.png\" || exit 2; "
         ;; frames are compared raw: a PNG of a real screen takes ~0.4 s to encode on a Pi
         (str "grab() { maim -f bmp \"$d/$1\" || exit 2; }; "
              "grab a; start=$(date +%s%N); same=0; state=moving; "
              "while :; do"
              " sleep " still-gap-s "; grab b;"
              " if cmp -s \"$d/a\" \"$d/b\"; then same=$((same+1)); else same=0; fi;"
              " mv \"$d/b\" \"$d/a\";"
              " ms=$(( ($(date +%s%N)-start)/1000000 ));"
              " if [ $same -ge " still-frames " ]; then"
              ;; the PNG is that frame only if the screen is the same before and after it
              "  maim \"$d/p.png\" || exit 2; grab b;"
              "  if cmp -s \"$d/a\" \"$d/b\"; then state=still; break; fi;"
              "  same=0; mv \"$d/b\" \"$d/a\";"
              " fi;"
              " if [ $ms -ge " (* 1000 timeout-s) " ]; then break; fi; "
              "done; "
              "[ $state = still ] || maim \"$d/p.png\" || exit 2; "
              "echo \"$state $ms\" >&2; "))
       ;; a 24-bit bmp is a 54-byte header and the pixels: all zero bytes = nothing drawn
       "[ \"$(maim -f bmp | tail -c +55 | tr -d '\\0' | wc -c)\" -eq 0 ] && echo blank >&2; "
       "cat \"$d/p.png\""))


(defn shot!
  "Pull a single PNG frame of the device's live :0 desktop to the host — the still that lets you (or
   Claude) eyeball a desktop change without opening the interactive viewer. maim writes the PNG on
   the device; ssh (no PTY) forwards it 8-bit-clean straight into the host file.

   It waits for the screen to stop changing first, so a capture right after a click shows the
   result, not the transition; `now` takes the frame at once. A screen that never settles
   (a video, a spinner) is captured anyway when TIMEOUT seconds pass, and says so."
  [{:keys [ip out display xauth now timeout] :as opts}]
  (dev/require-host-cmd! "sshpass" "install it (e.g. apt install sshpass)")
  (let [{:keys [password ssh-opts host] :as transport} (dev/ssh-transport opts)
        outf (or out "tmp/screen/ujima-screen.png")]   ;; tmp/ is gitignored — no repo-root droppings
    (some-> (fs/parent outf) fs/create-dirs)   ;; nil parent = bare filename in cwd
    (when-not (:ok? (dev/remote-sh? transport "command -v maim >/dev/null"))
      (throw (ex-info (str "maim missing on " ip " — run `bb dev script " ip " dev` to bake it (or reflash a dev image that ships it)")
                      {:ip ip :cmd "maim"})))
    (let [remote-cmd (frame-cmd display xauth (not now) timeout)
          {:keys [exit err]} @(apply p/process {:out :write :out-file (fs/file outf) :err :string}
                                     "sshpass" "-p" password "ssh" (concat ssh-opts [host remote-cmd]))
          report             (str/split-lines (str err))
          blank?             (boolean (some #{"blank"} report))
          [state ms]         (some->> report
                                      (keep #(re-matches #"(still|moving) (\d+)" %))
                                      (last)
                                      (rest))]
      (when-not (zero? exit)
        (throw (ex-info (str "remote maim exited " exit " — is the desktop session up on " display "?")
                        {:ip ip :exit exit :error (str/trim (str err))})))
      (when (or (not (fs/exists? outf)) (zero? (fs/size outf)))
        (throw (ex-info "screenshot produced no data" {:ip ip :out (str outf)})))
      (println (str "saved " outf
                    (case state
                      "still"  (format " — still after %.1f s" (/ (parse-long ms) 1000.0))
                      "moving" (format " — still changing after %.1f s" (/ (parse-long ms) 1000.0))
                      "")))
      (when blank?
        (binding [*out* *err*]
          (println "the frame is blank — is a display connected and awake?")))
      {:ip ip :out (str outf) :still? (= "still" state) :blank? blank?})))


(defn- sh-quote
  "POSIX single-quote escaping, so an arbitrary string (spaces, quotes, $) survives the remote
   shell as one literal argument."
  [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn- xdo!
  "Run `xdotool <xargs>` on the device's :0 over ssh, with a loud preflight that xdotool is present.
   `xargs` is everything after `xdotool`, already assembled + quoted."
  [{:keys [ip display xauth] :as opts} xargs]
  (dev/require-host-cmd! "sshpass" "install it (e.g. apt install sshpass)")
  (let [transport (dev/ssh-transport opts)]
    (when-not (:ok? (dev/remote-sh? transport "command -v xdotool >/dev/null"))
      (throw (ex-info (str "xdotool missing on " ip " — run `bb dev script " ip " dev` to bake it (or reflash a dev image that ships it)")
                      {:ip ip :cmd "xdotool"})))
    (dev/remote-exec! transport
                  (str "DISPLAY=" display " XAUTHORITY=" xauth " xdotool " xargs))))

(defn click!
  "Move the pointer to (x,y) on the device's :0 and click — synthetic input via xdotool. (x,y) are
   screenshot pixels (1:1 with xdotool coords); --count 2 double-clicks."
  [{:keys [x y button count] :as opts}]
  (xdo! opts (str "mousemove " x " " y " click --repeat " count " " button))
  (println (str "clicked button " button (when (not= count "1") (str " x" count)) " at " x "," y))
  {:x x :y y :button button :count count})

(defn type!
  "Type a literal string on the device's :0 via xdotool (single-quote-escaped for the remote shell,
   so spaces/quotes are safe)."
  [{:keys [text delay] :as opts}]
  (xdo! opts (str "type --clearmodifiers --delay " delay " -- " (sh-quote text)))
  (println (str "typed " (clojure.core/count text) " chars"))
  {:typed (clojure.core/count text)})

(defn key!
  "Send a key or chord on the device's :0 via xdotool — e.g. `ctrl+f`, `Return`, `super+2`."
  [{:keys [chord] :as opts}]
  (xdo! opts (str "key --clearmodifiers " (sh-quote chord)))
  (println (str "key " chord))
  {:key chord})


(defn record! [opts]
  (record/record! (dev/ssh-transport opts) opts))


;; ── the CLI ─────────────────────────────────────────────────────────────────

(def cli
  {"screen"
   {"shot"
    {:usage "Usage: screen shot <ip> [--now] [--timeout 10] [--out tmp/screen/ujima-screen.png] [--display :0] [--xauth /home/ujima/.Xauthority] [--user ujima] [--password ujima] [--port 22]"
     :target shot!
     :args [:ip]
     :spec {:ip       {:desc "Target RPI host or IP" :require true :coerce :string}
            :out      {:desc "Host PNG output path" :default "tmp/screen/ujima-screen.png"}
            :now      {:desc "Take the frame at once, without waiting for a still screen" :coerce :boolean}
            :timeout  {:desc "Seconds to wait for a still screen before capturing anyway" :default 10 :coerce :long}
            :display  {:desc "X display to grab" :default ":0"}
            :xauth    {:desc "Xauthority path on the device" :default "/home/ujima/.Xauthority"}
            :user     {:desc "SSH user"     :default "ujima" :coerce :string}
            :password {:desc "SSH password" :default "ujima" :coerce :string}
            :port     {:desc "SSH port"     :default "22"    :coerce :string}}}

    "click"
    {:usage "Usage: screen click <ip> <x> <y> [--button 1] [--count 1] [--display :0] [--xauth /home/ujima/.Xauthority] [--user ujima] [--password ujima] [--port 22]"
     :target click!
     :args [:ip :x :y]
     :spec {:ip       {:desc "Target RPI host or IP" :require true :coerce :string}
            :x        {:desc "X coordinate on :0 (screenshot px = xdotool coord)" :require true :coerce :string}
            :y        {:desc "Y coordinate on :0" :require true :coerce :string}
            :button   {:desc "Mouse button (1=left 2=mid 3=right)" :default "1" :coerce :string}
            :count    {:desc "Click count (2 = double-click)" :default "1" :coerce :string}
            :display  {:desc "X display" :default ":0"}
            :xauth    {:desc "Xauthority path on the device" :default "/home/ujima/.Xauthority"}
            :user     {:desc "SSH user"     :default "ujima" :coerce :string}
            :password {:desc "SSH password" :default "ujima" :coerce :string}
            :port     {:desc "SSH port"     :default "22"    :coerce :string}}}

    "type"
    {:usage "Usage: screen type <ip> <text> [--delay 40] [--display :0] [--xauth /home/ujima/.Xauthority] [--user ujima] [--password ujima] [--port 22]"
     :target type!
     :args [:ip :text]
     ;; :coerce :string or babashka.cli parses digit-only args as numbers — `screen type <ip> 42`
     ;; then dies in the arg handling instead of typing "42"
     :spec {:ip       {:desc "Target RPI host or IP" :require true :coerce :string}
            :text     {:desc "Literal text to type on :0" :require true :coerce :string}
            :delay    {:desc "ms between keystrokes" :default "40" :coerce :string}
            :display  {:desc "X display" :default ":0"}
            :xauth    {:desc "Xauthority path on the device" :default "/home/ujima/.Xauthority"}
            :user     {:desc "SSH user"     :default "ujima" :coerce :string}
            :password {:desc "SSH password" :default "ujima" :coerce :string}
            :port     {:desc "SSH port"     :default "22"    :coerce :string}}}

    "key"
    {:usage "Usage: screen key <ip> <chord> [--display :0] [--xauth /home/ujima/.Xauthority] [--user ujima] [--password ujima] [--port 22]"
     :target key!
     :args [:ip :chord]
     :spec {:ip       {:desc "Target RPI host or IP" :require true :coerce :string}
            :chord    {:desc "Key or chord, e.g. ctrl+f, Return, super+2" :require true :coerce :string}
            :display  {:desc "X display" :default ":0"}
            :xauth    {:desc "Xauthority path on the device" :default "/home/ujima/.Xauthority"}
            :user     {:desc "SSH user"     :default "ujima" :coerce :string}
            :password {:desc "SSH password" :default "ujima" :coerce :string}
            :port     {:desc "SSH port"     :default "22"    :coerce :string}}}

    "record"
    {:usage record/usage
     :target record!
     :args [:ip]
     :allow-extra-args? true
     :spec {:ip       {:desc "Target RPI host or IP" :require true :coerce :string}
            :out      {:desc "Host folder for recording.mkv and report.edn" :default "tmp/screen/recording"}
            :fps      {:desc "Frames per second to record" :default 60 :coerce :long}
            :pointer  {:desc "Draw the pointer into the video, as it looked at the start: its movement then counts as change" :coerce :boolean}
            :timeout  {:desc "Seconds to wait for a still screen before starting anyway" :default 10 :coerce :long}
            :display  {:desc "X display to record" :default ":0"}
            :xauth    {:desc "Xauthority path on the device" :default "/home/ujima/.Xauthority"}
            :user     {:desc "SSH user"     :default "ujima" :coerce :string}
            :password {:desc "SSH password" :default "ujima" :coerce :string}
            :port     {:desc "SSH port"     :default "22"    :coerce :string}}}

    "compare"
    {:usage compare/usage
     :target compare/compare!
     :args [:a :b :box]
     :spec {:a   {:desc "A recording's folder, the one to compare against" :require true :coerce :string}
            :b   {:desc "Another recording of the same commands" :require true :coerce :string}
            :box {:desc "The part of the screen to compare, as x,y,w,h" :require true :coerce :string}}}

    "frames"
    {:usage frames/usage
     :target frames/frames!
     ;; one recording: dir, range, box; two: dir, dir, range, box
     :args [:a :b :c :d]
     :spec {:a   {:desc "A recording's folder" :coerce :string}
            :b   {:desc "A second recording's folder, or the time range as <from>-<to>" :coerce :string}
            :c   {:desc "The time range, or the box as x,y,w,h" :coerce :string}
            :d   {:desc "The box, when two recordings are given" :coerce :string}
            :out {:desc "Host PNG output path" :default "tmp/screen/frames.png"}}}}})
