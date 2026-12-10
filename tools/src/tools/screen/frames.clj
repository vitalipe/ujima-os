(ns tools.screen.frames
  "`bb screen frames`: consecutive frames of a saved recording, cut to one box and laid out
   as one picture, each stamped with its time. Given two recordings it makes two columns:
   the same moments side by side."
  (:require [clojure.string :as str]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [tools.screen.record :as record]))


(def usage
  (str "Usage: screen frames <recording-dir> [<recording-dir>] <from>-<to> <x,y,w,h> [--out tmp/screen/frames.png]\n"
       "\n"
       "Times are seconds into the recording, as the report prints them. A second recording\n"
       "adds a column: for each frame of the first, the frame of the second nearest in time."))

(defn- fail! [msg]
  (throw (ex-info msg {:type :lib.cli/user-error})))

(defn- fmt [f & args]
  (String/format java.util.Locale/ROOT f (to-array args)))


;; past this many frames in the range, every 2nd, 3rd... is taken
(def ^:private most-rows 24)

;; the height of the band a frame's time is written in, and the gap between frames
(def ^:private band 16)
(def ^:private gap 2)

(defn- span
  "`<from>-<to>` -> [from to] in seconds."
  [s]
  (let [[from to] (some->> (re-matches #"(\d+(?:\.\d+)?)-(\d+(?:\.\d+)?)" (str s)) rest (mapv parse-double))]
    (when-not (and from (< from to))
      (fail! (str "the time range is <from>-<to> in seconds, got " s)))
    [from to]))

(defn- frame-times
  "When each frame of VIDEO was taken, in seconds."
  [video]
  (let [{:keys [err]} (p/shell {:out :string :err :string}
                               "ffmpeg" "-hide_banner" "-nostats" "-i" video "-vf" "showinfo" "-f" "null" "-")
        times (mapv #(parse-double (second %)) (re-seq #"Parsed_showinfo.*? pts_time:([0-9.]+) " err))]
    (mapv #(- % (first times)) times)))

(defn- nearest [times t]
  (apply min-key #(abs (- (times %) t)) (range (count times))))

;; the picture is kept inside this, so that it can be read whole
(def ^:private most-w 1600)
(def ^:private most-h 2400)

(defn- layout
  "How to lay N frames of each of RECS recordings out: {:zoom :w :h :at}, :at giving a
   frame's corner from its recording and its place in time. A wide box runs down the
   picture, the recordings beside each other, so a sideways shift shows; any other box runs
   across it and wraps, the recordings above each other."
  [[_ _ w h] recs n]
  (let [cell (fn [z] [(+ (* w z) gap) (+ (* h z) band gap)])
        down (fn [z]
               (let [[cw ch] (cell z)]
                 {:zoom z :w (* recs cw) :h (* n ch)
                  :at (fn [rec k] [(* rec cw) (* k ch)])}))
        wrap (fn [z]
               (let [[cw ch] (cell z)
                     per     (max 1 (quot most-w cw))
                     strip   (+ (* recs ch) (if (> recs 1) 8 0))]
                 {:zoom z :w (* (min n per) cw) :h (* (long (Math/ceil (/ n (double per)))) strip)
                  :at (fn [rec k] [(* (mod k per) cw) (+ (* (quot k per) strip) (* rec ch))])}))
        fits (fn [{:keys [w h]}] (and (<= w most-w) (<= h most-h)))
        make (if (>= w (* 2 h)) [down wrap] [wrap])]
    (or (first (for [z [4 3 2 1] f make :let [l (f z)] :when (fits l)] l))
        (wrap 1))))

(defn- cut!
  "Writes the frames INDEXES of VIDEO, cut to the box and enlarged, into DIR -> {index file}."
  [video indexes [x y w h] zoom dir name]
  (let [indexes (sort (distinct indexes))]
    (p/shell {:out :string :err :string}
             "ffmpeg" "-hide_banner" "-loglevel" "error" "-i" video
             "-vf" (str "select='" (str/join "+" (map #(str "eq(n," % ")") indexes)) "',"
                        "crop=" w ":" h ":" x ":" y ","
                        "scale=iw*" zoom ":ih*" zoom ":flags=neighbor")
             ;; one file per chosen frame, whatever its time stamp
             "-vsync" "0" (str (fs/path dir (str name "%03d.png"))))
    (zipmap indexes (map #(str (fs/path dir (fmt "%s%03d.png" name %))) (rest (range))))))

(defn- lay-out!
  "One picture of the CELLS, each {:file :label :at [x y]}."
  [cells out]
  (let [n      (count cells)
        label  (fn [i {:keys [label]}]
                 (str "[" i ":v]pad=iw:ih+" band ":0:" band ":color=0x12161c,"
                      "drawtext=text='" label "':x=4:y=2:fontsize=12:fontcolor=yellow[c" i "]"))
        graph  (str (str/join ";" (map-indexed label cells))
                    (when (> n 1)
                      (str ";" (apply str (map #(str "[c" % "]") (range n)))
                           "xstack=inputs=" n
                           ":layout=" (str/join "|" (map (fn [{[x y] :at}] (str x "_" y)) cells))
                           ":fill=white[out]")))]
    (apply p/shell {:out :string :err :string}
           (concat ["ffmpeg" "-hide_banner" "-loglevel" "error" "-y"]
                   (mapcat (fn [{:keys [file]}] ["-i" file]) cells)
                   ["-filter_complex" graph "-map" (if (> n 1) "[out]" "[c0]")
                    "-frames:v" "1" "-update" "1" (str out)]))))

(defn frames!
  [{:keys [a b c d out]}]
  (when-not (fs/which "ffmpeg")
    (fail! "ffmpeg not found on the host"))
  (when-not (and a b c)
    (fail! usage))
  (let [[dirs when-s box-s] (if d [[a b] c d] [[a] b c])
        [from to] (span when-s)
        recs      (mapv record/load-report dirs)
        box       (last (mapv #(record/part box-s (:size %)) recs))
        times     (mapv #(frame-times (:video %)) recs)
        in        (filterv #(<= from ((first times) %) to) (range (count (first times))))
        _         (when (empty? in)
                    (fail! (fmt "no frames between %.3f and %.3f s: %s runs %.3f s"
                                from to (:dir (first recs)) (peek (first times)))))
        step      (long (Math/ceil (/ (count in) (double most-rows))))
        rows      (vec (take-nth step in))
        ;; per recording, the frame to show in each row
        picks     (into [rows]
                        (for [other (rest times)]
                          (mapv #(nearest other ((first times) %)) rows)))
        {z :zoom at :at} (layout box (count recs) (count rows))
        [_ _ w h] box
        out       (fs/path out)
        tmp       (fs/create-temp-dir {:prefix "ujima-frames-"})]
    (try
      (let [cells (vec (for [[col rec ts pick] (map vector (range) recs times picks)
                             :let [files (cut! (:video rec) pick box z tmp (str "c" col "-"))]
                             [k i] (map-indexed vector pick)]
                         {:file  (files i)
                          :label (str (when (second recs) (str (nth "AB" col) " ")) (fmt "%.3f" (ts i)))
                          :at    (at col k)}))]
        (when-let [dir (fs/parent out)]
          (fs/create-dirs dir))
        (lay-out! cells out))
      (finally
        (fs/delete-tree tmp)))
    (println (str "frames " out))
    (println (fmt "%d frame%s, %.3f–%.3f s, inside %d,%d %dx%d%s"
                  (count rows) (if (= 1 (count rows)) "" "s") ((first times) (first rows)) ((first times) (peek rows))
                  (box 0) (box 1) w h (if (> z 1) (str ", enlarged " z "x") "")))
    (when (> step 1)
      (println (fmt "every %d%s frame: %d are in the range" step (case (int step) 2 "nd" 3 "rd" "th") (count in))))
    (when (second recs)
      (println (str "A " (:dir (first recs))))
      (println (str "B " (:dir (second recs)))))
    {:out (str out) :frames (count rows)}))
