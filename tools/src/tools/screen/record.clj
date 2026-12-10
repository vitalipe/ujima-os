(ns tools.screen.record
  "`bb screen record`: record a device's screen while a fixed list of input commands plays, then
   say what changed and when. Commands run in order and each blocks for its duration; time
   zero is the first recorded frame.

   The host does the thinking: it turns the list into timed xdotool lines and reads the
   result. The device half is record.sh, piped over ssh on every call."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [babashka.fs :as fs]
            [babashka.process :as p]))


(def usage
  (str "Usage: screen record <ip> [--out tmp/screen/recording] [--fps 60] [--pointer] [--timeout 10] <command>...\n"
       "\n"
       "Commands play in order; each takes [seconds] and blocks that long (default 0):\n"
       "  wait <seconds>\n"
       "  mouse-move <x,y> [seconds]              a glide when it has a duration, else a jump\n"
       "  mouse-click left|middle|right [seconds]  in place; held that long\n"
       "  key <key> [seconds]                      down and up; held that long\n"
       "  key-down <key> [seconds]                 stays down until key-up or the end\n"
       "  key-up <key> [seconds]\n"
       "\n"
       "Prints the report and writes recording.mkv and report.edn, the report as data, into --out."))


(defn- fail! [msg]
  (throw (ex-info msg {:type :lib.cli/user-error})))

(defn- fmt [f & args]
  (String/format java.util.Locale/ROOT f (to-array args)))

(defn- sh-quote [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))


;; ---------------------------------------------------------------------------
;; the command list
;; ---------------------------------------------------------------------------

(def ^:private buttons {"left" 1 "middle" 2 "right" 3})

(def ^:private commands #{"wait" "mouse-move" "mouse-click" "key" "key-down" "key-up"})

(defn- seconds [s]
  (when (and s (re-matches #"\d+(\.\d+)?|\.\d+" s))
    (parse-double s)))

(defn- point [s]
  (when-let [[_ x y] (re-matches #"(\d+),(\d+)" s)]
    [(parse-long x) (parse-long y)]))

(defn- check-arg! [cmd arg]
  (case cmd
    "wait"        (when-not (seconds arg) (fail! (str "wait needs seconds, got " arg)))
    "mouse-move"  (when-not (point arg) (fail! (str "mouse-move needs <x,y>, got " arg)))
    "mouse-click" (when-not (buttons arg) (fail! (str "mouse-click needs left, middle or right, got " arg)))
    (when-not (re-matches #"[A-Za-z0-9_]+(\+[A-Za-z0-9_]+)*" arg)
      (fail! (str cmd " needs a key such as w, ctrl or ctrl+f, got " arg)))))

(defn parse-steps
  "The command words of a recording -> [{:cmd :arg :dur :text}]."
  [tokens]
  (loop [[cmd arg & more] (map str tokens)
         steps            []]
    (cond
      (nil? cmd)
      steps

      (str/starts-with? cmd "--")
      (fail! (str "options go before the commands: " cmd))

      (not (commands cmd))
      (fail! (str "no command " cmd " — one of " (str/join ", " (sort commands))))

      (nil? arg)
      (fail! (str cmd " needs an argument"))

      :else
      (let [wait?  (= cmd "wait")
            held   (when-not wait? (first more))
            dur    (seconds (if wait? arg held))
            timed? (and dur (not wait?))]
        (check-arg! cmd arg)
        (recur (if timed? (rest more) more)
               (conj steps {:cmd  cmd
                            :arg  arg
                            :dur  (or dur 0.0)
                            :text (str/join " " (cond-> [cmd arg] timed? (conj held)))}))))))


;; ---------------------------------------------------------------------------
;; the plan: timed xdotool lines
;; ---------------------------------------------------------------------------

;; a real mouse reports about every 8 ms
(def ^:private glide-step-s 0.008)

(defn- glide
  "[[seconds-into-the-step xdotool-arguments] ...] moving the pointer in a straight line.
   Each position is its own line, so the device starts every one on its clock: chained in
   one xdotool call they ran about 10% long while the recorder was busy."
  [[x0 y0] [x1 y1] dur]
  (let [n (max 1 (Math/round (/ dur glide-step-s)))]
    (for [i (range 1 (inc n))]
      [(* dur (/ i (double n)))
       (fmt "mousemove %d %d"
            (Math/round (+ x0 (* (- x1 x0) (/ i (double n)))))
            (Math/round (+ y0 (* (- y1 y0) (/ i (double n))))))])))

(defn- xdo
  "The xdotool lines of one step as [[seconds-into-the-step arguments] ...], nil for a wait.
   --delay 0: xdotool otherwise sleeps 12 ms after every key event."
  [{:keys [cmd arg dur]} pointer]
  (let [held? (pos? dur)]
    (case cmd
      "wait"        nil
      "mouse-move"  (if held?
                      (glide pointer (point arg) dur)
                      [[0 (str "mousemove " (str/replace arg "," " "))]])
      "mouse-click" [[0 (if held?
                          (fmt "mousedown %d sleep %.3f mouseup %d" (buttons arg) dur (buttons arg))
                          (str "click " (buttons arg)))]]
      "key"         [[0 (if held?
                          (fmt "keydown --delay 0 %s sleep %.3f keyup --delay 0 %s" arg dur arg)
                          (str "key --delay 0 " arg))]]
      "key-down"    [[0 (str "keydown --delay 0 " arg)]]
      "key-up"      [[0 (str "keyup --delay 0 " arg)]])))

(defn- release
  "What a step may leave held, as xdotool arguments."
  [{:keys [cmd arg dur]}]
  (case cmd
    "key-down"    (str "keyup " arg)
    "key"         (when (pos? dur) (str "keyup " arg))
    "mouse-click" (when (pos? dur) (str "mouseup " (buttons arg)))
    nil))

(defn plan
  "STEPS and where the pointer is -> each step with its planned :start and :end (seconds
   from the first frame) and its :xdo lines, plus the recording's :total and what to :release."
  [steps pointer]
  (loop [[step & more] steps
         t             0.0
         pointer       pointer
         out           []]
    (if-not step
      {:steps   out
       :total   t
       :release (str/join " " (distinct (keep release steps)))}
      (recur more
             (+ t (:dur step))
             (if (= "mouse-move" (:cmd step)) (point (:arg step)) pointer)
             (conj out (assoc step
                              :idx   (count out)
                              :start t
                              :end   (+ t (:dur step))
                              :xdo   (xdo step pointer)))))))

(defn- device-script
  [{:keys [display xauth fps timeout pointer]} {:keys [steps total release]} size]
  (str "export DISPLAY=" (sh-quote display) " XAUTHORITY=" (sh-quote xauth) "\n"
       "FPS=" fps " DUR=" (fmt "%.3f" total) " SIZE=" size
       " STILL_TIMEOUT=" timeout " MOUSE=" (if pointer 1 0) "\n"
       "RELEASE=" (sh-quote release) "\n"
       "plan() { cat <<'UJIMA_PLAN'\n"
       (apply str (for [{:keys [idx start xdo]} steps
                        [offset line]           xdo]
                    (str (Math/round (* (+ start offset) 1e6)) " " idx " " line "\n")))
       "UJIMA_PLAN\n"
       "}\n"
       (slurp (io/resource "tools/screen/record.sh"))))


;; ---------------------------------------------------------------------------
;; reading the result
;; ---------------------------------------------------------------------------

(defn- read-inputs
  "inputs.log -> {step-index [start end]} in seconds from the first frame."
  [file]
  (reduce (fn [inputs line]
            (let [[idx a b] (map parse-long (str/split line #" "))]
              ;; a glide logs one line per position
              (update inputs idx (fn [[a0 b0]]
                                   [(min (/ a 1e6) (or a0 ##Inf)) (max (/ b 1e6) (or b0 0.0))]))))
          {}
          (remove str/blank? (str/split-lines (slurp (str file))))))

(defn read-recording
  "One ffmpeg pass over the video -> {:frames [{:t seconds :ck checksum}] :changes
   {frame-index {:box [x1 y1 x2 y2] :amount}}}: when each frame was taken, and where and how
   much it differs from the one before. The amount is the difference summed over the frame,
   in pixels' worth of a full black-to-white change. PART, [x y w h], reads only that part
   of the screen.

   Both come from the video itself, not the recorder's log: a device that stalls delivers
   frames in a burst, and the file keeps only one per millisecond."
  [video size part]
  (let [[px py w h] (or part (into [0 0] size))
        dir         (fs/create-temp-dir {:prefix "ujima-record-"})]
    (try
      (let [{:keys [err]}
            (p/shell {:dir (str dir) :out :string :err :string}
                     "ffmpeg" "-hide_banner" "-nostats" "-i" (str (fs/absolutize video))
                     ;; the three channels are summed before the grey step: its luma weights
                     ;; would round a one-level change in one channel down to nothing
                     "-vf" (str (when part (str "crop=" w ":" h ":" px ":" py ","))
                                "showinfo,tblend=all_mode=difference,"
                                "colorchannelmixer=rr=1:rg=1:rb=1:gr=1:gg=1:gb=1:br=1:bg=1:bb=1,"
                                "format=gray,bbox=min_val=0,signalstats,"
                                "metadata=mode=print:file=changes.txt")
                     "-f" "null" "-")
            stamps (re-seq #"Parsed_showinfo.*? pts_time:([0-9.]+) .*? checksum:([0-9A-F]+)" err)
            t0     (some-> (first stamps) second parse-double)]
        {:frames  (mapv (fn [[_ t ck]] {:t (- (parse-double t) t0) :ck ck}) stamps)
         :changes (->> (str/split (slurp (str (fs/path dir "changes.txt"))) #"(?m)^frame:")
                       (remove str/blank?)
                       (map (fn [block]
                              (let [n   (parse-long (re-find #"^\d+" block))
                                    k   (fn [key] (some-> (re-find (re-pattern (str key "=([0-9.]+)")) block) second))
                                    box (mapv #(some-> (k (str "bbox\\." %1)) parse-long (+ %2))
                                              ["x1" "y1" "x2" "y2"] [px py px py])]
                                ;; the pass compares each frame with the next, so its frame n is video frame n+1
                                [(inc n) {:box    (when (every? some? box) box)
                                          :amount (Math/round (/ (* (parse-double (k "YAVG")) w h) 255.0))}])))
                       (into {}))})
      (finally
        (fs/delete-tree dir)))))


(defn load-report
  "A saved recording: its report.edn with the :dir and the :video path."
  [dir]
  (let [file  (fs/path dir "report.edn")
        video (fs/path dir "recording.mkv")]
    (when-not (and (fs/exists? file) (fs/exists? video))
      (fail! (str dir " is not a recording: it needs report.edn and recording.mkv")))
    (assoc (edn/read-string (slurp (str file)))
           :dir   (str dir)
           :video (str (fs/absolutize video)))))

(defn part
  "`x,y,w,h` -> [x y w h], which must fit a screen of SIZE."
  [s [sw sh]]
  (let [[x y w h :as box] (some->> (re-matches #"(\d+),(\d+),(\d+),(\d+)" (str s)) rest (mapv parse-long))]
    (when-not box
      (fail! (str "the box is x,y,w,h, got " s)))
    (when-not (and (pos? w) (pos? h) (<= (+ x w) sw) (<= (+ y h) sh))
      (fail! (str "the box " s " does not fit the " sw "x" sh " screen")))
    box))


;; ---------------------------------------------------------------------------
;; the report
;; ---------------------------------------------------------------------------

;; a change this long after an input still counts as its reaction
(def ^:private reaction-s 0.25)

;; this many unchanged frames end a span of change
(def ^:private quiet-frames 4)

(defn- changed-frames [frames]
  (filterv #(not= (:ck (frames %)) (:ck (frames (dec %)))) (range 1 (count frames))))

(defn- spans
  "Runs of changed frame indexes, a run ending after QUIET-FRAMES unchanged ones."
  [changed]
  (reduce (fn [runs i]
            (if (and (seq runs) (<= (- i (peek (peek runs))) quiet-frames))
              (conj (pop runs) (conj (peek runs) i))
              (conj runs [i])))
          []
          changed))

(defn- timed-steps
  "Each planned step with the :from and :to it really ran, in seconds."
  [steps inputs]
  (let [acted (mapv (fn [{:keys [idx cmd dur xdo] :as step}]
                      (if-let [[a b] (and xdo (inputs idx))]
                        (let [from      (- a (ffirst xdo))
                              next-from (some #(first (inputs (:idx %))) (subvec steps (inc idx)))]
                          (assoc step
                                 :from from
                                 ;; key-down and key-up return at once and then block for their time,
                                 ;; less whatever a late start left of it
                                 :to   (if (#{"key-down" "key-up"} cmd)
                                         (cond-> (max b (+ from dur))
                                           next-from (min (max b next-from)))
                                         b)))
                        step))
                    steps)]
    (mapv (fn [{:keys [idx from start end] :as step}]
            (if from
              step
              ;; a wait starts late when the input before it ran long
              (let [from (max start (or (some :to (rseq (subvec acted 0 idx))) start))]
                (assoc step :from from :to (max from end)))))
          acted)))

(defn analyse
  "Everything the report says, as data."
  [{:keys [steps]} frames inputs changes fps]
  (let [changed (changed-frames frames)
        t       #(:t (frames %))
        end     (:t (peek frames))
        steps   (timed-steps steps inputs)
        acts    (filter :xdo steps)
        runs    (for [run (spans changed)]
                  {:from    (t (first run))
                   :to      (t (peek run))
                   :changed (count run)
                   :box     (when-let [boxes (seq (keep #(:box (changes %)) run))]
                              [(apply min (map #(% 0) boxes)) (apply min (map #(% 1) boxes))
                               (apply max (map #(% 2) boxes)) (apply max (map #(% 3) boxes))])
                   :amounts (when (seq changes)
                              (mapv #(:amount (changes %) 0) (range (first run) (inc (peek run)))))})]
    {:steps  steps
     :runs   runs
     :frames (count frames)
     :end    end
     :gap    (apply max 0.0 (map #(- (t %) (t (dec %))) (range 1 (count frames))))
     :same-end? (= (:ck (first frames)) (:ck (peek frames)))
     :flags
     (sort-by first
              (concat
                (for [{:keys [from to text]} acts
                      :when (and (> (- end from) 0.1)
                                 (not-any? #(< from (t %) (+ to reaction-s)) changed))]
                  [from (str text ": nothing changed within " (Math/round (* 1000 reaction-s)) " ms")])
                (for [{:keys [from]} runs
                      :when (not-any? #(<= (:from %) from (+ (:to %) reaction-s)) acts)]
                  [from (str "a change that began more than " (Math/round (* 1000 reaction-s))
                             " ms after any input")])
                (for [i changed
                      :when (and (< (inc i) (count frames))
                                 (= (:ck (frames (inc i))) (:ck (frames (dec i)))))]
                  [(t i) "flash: one frame differs from both its neighbours"])
                (for [i (range 1 (count frames))
                      :let [gap (- (t i) (t (dec i)))]
                      :when (> gap (/ 3.0 fps))]
                  [(t (dec i)) (str "no frame for " (Math/round (* 1000 gap)) " ms: the device stalled")])))}))

(defn- report-data
  "The report as data, for report.edn; a box is [x y w h]."
  [{:keys [steps runs frames end gap same-end? flags]} {:keys [fps size bytes state blank? said]}]
  (let [ms #(/ (Math/round (* 1000.0 %)) 1000.0)]
    (array-map
      :fps         fps
      :size        size
      :frames      frames
      :seconds     (ms end)
      :longest-gap (ms gap)
      :bytes       bytes
      :start       (keyword (or state "unknown"))
      :blank?      blank?
      :said        (vec (distinct said))
      :steps       (mapv (fn [{:keys [text start from to xdo]}]
                           {:text text :start (ms start) :from (ms from) :to (ms to) :input? (some? xdo)})
                         steps)
      :changes     (mapv (fn [{:keys [from to changed box amounts]}]
                           {:from    (ms from)
                            :to      (ms to)
                            :frames  changed
                            :box     (when-let [[x1 y1 x2 y2] box]
                                       [x1 y1 (inc (- x2 x1)) (inc (- y2 y1))])
                            :amounts amounts})
                         runs)
      :flags       (mapv (fn [[t text]] {:at (ms t) :text text}) flags)
      :same-end?   same-end?)))

(defn- edn-text
  "DATA as EDN a person can read too: a key a line, and a step, change or flag a line."
  [data]
  (str "{"
       (str/join "\n "
                 (for [[k v] data]
                   (if (and (vector? v) (map? (first v)))
                     (str k "\n [" (str/join "\n  " (map pr-str v)) "]")
                     (str k " " (pr-str v)))))
       "}\n"))

(defn- wrap-numbers [numbers indent]
  (->> (partition-all 20 numbers)
       (map #(str/join " " %))
       (str/join (str "\n" indent))))

(defn report-text
  [{:keys [steps runs frames end gap same-end? flags]} {:keys [fps size bytes state blank? said agree?]}]
  (let [row    (fn [from to text] (fmt "  %6.3f–%-6.3f  %s" from to text))
        indent (apply str (repeat 17 " "))
        rows   (sort-by first
                        (concat
                          (for [{:keys [from to text start xdo]} steps
                                :let [late (Math/round (* 1000 (- from start)))]]
                            [from (row from to (str "> " text (when (and xdo (> late 10))
                                                               (str "   (" late " ms late)"))))])
                          (for [{:keys [from to changed box amounts]} runs]
                            [from (str (row from to
                                            (str changed " frame" (when (not= 1 changed) "s") " changed"
                                                 (when-let [[x1 y1 x2 y2] box]
                                                   (fmt ", area %d,%d %dx%d" x1 y1 (inc (- x2 x1)) (inc (- y2 y1))))))
                                       (when amounts
                                         (str "\n" indent "amount " (wrap-numbers amounts (str indent "       ")))))])))]
    (str/join
      "\n"
      (concat
        [(fmt "%d frames in %.2f s (%d fps asked, longest gap %d ms), %s, %.1f MB"
              frames end fps (Math/round (* 1000 gap)) (str/join "x" size) (/ bytes 1048576.0))
         (if (= "still" state)
           "the screen was still before the first frame"
           "the screen was STILL CHANGING when the recording started")]
        (when blank? ["the screen is BLANK — is a display connected and awake?"])
        (for [line (distinct said)]
          (str "the device said: " line))
        (when-not agree?
          ["area and amount may be OFF: they disagree with the checksums on which frames changed"])
        [""]
        (map second rows)
        [""
         (if (empty? flags) "flags: none" "flags:")]
        (for [[t text] flags]
          (fmt "  %6.3f  %s" t text))
        [(str "ends as it began: " (if same-end? "yes" "no"))]))))


;; ---------------------------------------------------------------------------
;; the command
;; ---------------------------------------------------------------------------

(defn- ssh [{:keys [password ssh-opts host]} opts & cmd]
  @(apply p/process opts "sshpass" "-p" password "ssh" (concat ssh-opts [host] cmd)))

(defn- probe!
  "What the device has to say before a recording: its screen size and where the pointer is."
  [transport {:keys [ip display xauth]}]
  (let [{:keys [out err exit]}
        (ssh transport {:out :string :err :string}
             (str "export DISPLAY=" (sh-quote display) " XAUTHORITY=" (sh-quote xauth) "; "
                  "for c in ffmpeg xdotool maim; do command -v $c >/dev/null || echo \"missing $c\"; done; "
                  "xdotool getdisplaygeometry; xdotool getmouselocation"))
        missing (map second (re-seq #"missing (\S+)" out))
        [_ w h] (re-find #"(?m)^(\d+) (\d+)$" out)
        [_ x y] (re-find #"x:(\d+) y:(\d+)" out)]
    (when (seq missing)
      (fail! (str (str/join ", " missing) " missing on " ip
                  " — on the device: sudo apt-get install -y " (str/join " " missing))))
    (when-not (and w x)
      (throw (ex-info (str "cannot reach the desktop on " ip " " display) {:exit exit :error (str/trim err)})))
    {:size [(parse-long w) (parse-long h)] :pointer [(parse-long x) (parse-long y)]}))

(defn record!
  [transport {:keys [ip out fps extra-args] :as opts}]
  (let [steps (parse-steps extra-args)]
    (when (empty? steps)
      (fail! usage))
    (when-not (pos? (reduce + (map :dur steps)))
      (fail! "a recording needs a duration: give a command seconds, or end with a wait"))
    (doseq [cmd ["sshpass" "ffmpeg" "tar"]]
      (when-not (fs/which cmd)
        (fail! (str cmd " not found on the host"))))
    (let [{:keys [size pointer]} (probe! transport opts)
          planned (plan steps pointer)
          out     (fs/path out)
          tmp     (fs/create-temp-dir {:prefix "ujima-record-"})
          tarf    (fs/file tmp "recording.tar")]
      (try
        (let [{:keys [exit err]} (ssh transport
                                      {:in (device-script opts planned (str/join "x" size))
                                       :out :write :out-file tarf :err :string}
                                      "bash -s")
              _     (when-not (zero? exit)
                      (throw (ex-info (str "the recording failed on " ip) {:exit exit :error (str/trim (str err))})))
              _     (p/shell {:out :string :err :string} "tar" "-xf" (str tarf) "-C" (str tmp))
              notes (str/split-lines (slurp (str (fs/path tmp "notes.log"))))]
          (fs/create-dirs out)
          (fs/move (fs/path tmp "recording.mkv") (fs/path out "recording.mkv") {:replace-existing true})
          (let [video   (fs/path out "recording.mkv")
                {:keys [frames changes]} (read-recording video size nil)
                report  (analyse planned frames (read-inputs (fs/path tmp "inputs.log")) changes fps)
                about   {:fps    fps
                         :size   size
                         :bytes  (fs/size video)
                         :state  (some->> notes (keep #(re-matches #"start (still|moving) \d+" %)) first second)
                         :blank? (boolean (some #{"blank"} notes))
                         :said   (remove #(or (str/blank? %) (re-matches #"start \S+ \d+|blank" %)) notes)
                         :agree? (= (set (changed-frames frames))
                                    (set (for [[n {:keys [box]}] changes :when box] n)))}
                text    (report-text report about)]
            (spit (str (fs/path out "report.edn")) (edn-text (report-data report about)))
            (println (str "recording " video))
            (println text)
            {:ip ip :out (str out)}))
        (finally
          (fs/delete-tree tmp))))))
