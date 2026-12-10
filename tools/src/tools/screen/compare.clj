(ns tools.screen.compare
  "`bb screen compare`: two recordings of the same commands, input by input, inside one box
   of the screen. For each input it sets the two side by side: when the box first reacted,
   when it came to rest, how many frames changed and by how much, and whether the picture
   it came to rest on is the same in both."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [tools.screen.record :as record]))


(def usage
  (str "Usage: screen compare <recording-dir> <recording-dir> <x,y,w,h>\n"
       "\n"
       "Only what is inside the box counts: give the part of the screen the inputs are meant\n"
       "to change. The whole of a 1024x768 screen is 0,0,1024,768."))

(defn- fail! [msg]
  (throw (ex-info msg {:type :lib.cli/user-error})))

(defn- fmt [f & args]
  (String/format java.util.Locale/ROOT f (to-array args)))


;; Two recordings of the same thing never match to the frame. Measured on a Pi 5 over
;; repeated runs: amounts within 12%, frame counts within 3, times within 50 ms.
(def ^:private amount-tolerance 0.15)
(def ^:private frames-tolerance 4)

(defn- part
  "`x,y,w,h` -> [x y w h], which must fit a screen of SIZE."
  [s [sw sh]]
  (let [[x y w h :as box] (some->> (re-matches #"(\d+),(\d+),(\d+),(\d+)" (str s)) rest (mapv parse-long))]
    (when-not box
      (fail! (str "the box is x,y,w,h, got " s)))
    (when-not (and (pos? w) (pos? h) (<= (+ x w) sw) (<= (+ y h) sh))
      (fail! (str "the box " s " does not fit the " sw "x" sh " screen")))
    box))

(defn- load-report [dir]
  (let [file  (fs/path dir "report.edn")
        video (fs/path dir "recording.mkv")]
    (when-not (and (fs/exists? file) (fs/exists? video))
      (fail! (str dir " is not a recording: it needs report.edn and recording.mkv")))
    (assoc (edn/read-string (slurp (str file)))
           :dir   (str dir)
           :video (str (fs/absolutize video)))))

(defn- inputs
  "Each input of a recording with what the box did until the next one: :first and :last
   changed frame (seconds after the input), how many :frames changed, their :amounts and
   :sum, :still, the index of the last frame before the next input, and :stall, the
   longest gap between frames when the device stalled."
  [{:keys [steps video size fps]} box]
  (let [{:keys [frames changes]} (record/read-recording video size box)
        times   (mapv :t frames)
        changes (into {} (filter (comp :box val)) changes)
        acts    (filterv :input? steps)
        ends    (conj (mapv :from (rest acts)) ##Inf)]
    (mapv (fn [{:keys [from] :as step} end]
            (let [in     (filterv #(and (<= from (times %)) (< (times %) end)) (range (count times)))
                  moved  (filterv changes in)
                  still  (or (peek in) (dec (count times)))
                  gap    (apply max 0.0 (map #(- (times %) (times (dec %))) (filter pos? in)))]
              (assoc step
                     :still   still
                     :stall   (when (> gap (/ 3.0 fps)) gap)
                     :frames  (count moved)
                     :first   (some-> (first moved) times (- from))
                     :last    (some-> (peek moved) times (- from))
                     :amounts (when (seq moved)
                                (mapv #(:amount (changes %) 0) (range (first moved) (inc (peek moved)))))
                     :sum     (reduce + (map #(:amount (changes %)) moved)))))
          acts
          ends)))

(defn- still-pairs
  "The frames to set side by side, as [[index-in-a index-in-b] ...] rising in both, and for
   each input which pair is its own. Inputs that fall inside one frame share a pair."
  [a b]
  (reduce (fn [{:keys [pairs] :as acc} [x y]]
            (let [[px py] (peek pairs)]
              (if (and px (or (<= (:still x) px) (<= (:still y) py)))
                (update acc :of conj (dec (count pairs)))
                (-> acc
                    (update :pairs conj [(:still x) (:still y)])
                    (update :of conj (count pairs))))))
          {:pairs [] :of []}
          (map vector a b)))

(defn- still-boxes
  "Where each pair of frames differs inside the box, as [x1 y1 x2 y2] on the screen, nil
   when they are the same picture there."
  [a b pairs [bx by bw bh]]
  (let [dir  (fs/create-temp-dir {:prefix "ujima-compare-"})
        pick (fn [indexes]
               (str "select='" (str/join "+" (map #(str "eq(n," % ")") indexes)) "',setpts=N,"
                    "crop=" bw ":" bh ":" bx ":" by))]
    (try
      (p/shell {:dir (str dir) :out :string :err :string}
               "ffmpeg" "-hide_banner" "-nostats" "-loglevel" "error"
               "-i" (:video a) "-i" (:video b)
               "-filter_complex"
               (str "[0:v]" (pick (map first pairs)) "[a];"
                    "[1:v]" (pick (map second pairs)) "[b];"
                    "[a][b]blend=all_mode=difference,"
                    "colorchannelmixer=rr=1:rg=1:rb=1:gr=1:gg=1:gb=1:br=1:bg=1:bb=1,"
                    ;; signalstats: a frame with no box has no metadata, and prints nothing
                    "format=gray,bbox=min_val=0,signalstats,metadata=mode=print:file=stills.txt")
               "-f" "null" "-")
      (let [blocks (->> (str/split (slurp (str (fs/path dir "stills.txt"))) #"(?m)^frame:")
                        (remove str/blank?))]
        (when (not= (count blocks) (count pairs))
          (throw (ex-info "could not set the still frames side by side" {:wanted (count pairs) :got (count blocks)})))
        (mapv (fn [block]
                (let [box (mapv #(some-> (re-find (re-pattern (str "bbox\\." %1 "=(\\d+)")) block) second parse-long (+ %2))
                                ["x1" "y1" "x2" "y2"] [bx by bx by])]
                  (when (every? some? box) box)))
              blocks))
      (finally
        (fs/delete-tree dir)))))

(defn- differs
  "Why two runs of one input are not the same, as words; empty when they are."
  [x y box frame-s]
  (let [far? (fn [k] (and (k x) (k y)
                          (> (abs (- (k x) (k y))) (* frames-tolerance frame-s))))]
    (cond-> []
      box                                           (conj "picture")
      (not= (zero? (:frames x)) (zero? (:frames y))) (conj "reaction")
      (far? :first)                                 (conj "first")
      (far? :last)                                  (conj "rest")
      (let [top (max (:sum x) (:sum y))]
        (and (pos? top) (pos? (:frames x)) (pos? (:frames y))
             (> (abs (- (:sum x) (:sum y))) (* amount-tolerance top))))
      (conj "amount"))))

(defn- ms [s]
  (if s (str (Math/round (* 1000.0 s))) "-"))

(defn- wrap-numbers [numbers indent]
  (->> (partition-all 20 numbers)
       (map #(str/join " " %))
       (str/join (str "\n" indent))))

(defn compare!
  [{:keys [a b box]}]
  (when-not (fs/which "ffmpeg")
    (fail! "ffmpeg not found on the host"))
  (let [ra (load-report a)
        rb (load-report b)]
    (when (not= (map :text (:steps ra)) (map :text (:steps rb)))
      (fail! (str "these recordings played different commands:\n  "
                  (str/join " " (map :text (:steps ra))) "\n  "
                  (str/join " " (map :text (:steps rb))))))
    (when (not= (:size ra) (:size rb))
      (fail! (str "these recordings are of different screens: " (:size ra) " and " (:size rb))))
    (let [[bx by bw bh :as box] (part box (:size ra))
          reading (future (inputs ra box))
          ys      (inputs rb box)
          xs      @reading
          {:keys [pairs of]} (still-pairs xs ys)
          boxes   (still-boxes ra rb pairs box)
          frame-s (/ 1.0 (:fps ra))
          rows    (mapv (fn [x y pair]
                          (let [differ (boxes pair)]
                            {:x x :y y :box differ :why (differs x y differ frame-s)}))
                        xs ys of)
          odd     (filterv #(seq (:why %)) rows)
          curves  (filterv #(some #{"amount" "first" "rest" "reaction"} (:why %)) odd)
          width   (apply max 7 (map #(count (:text (:x %))) rows))
          line    (str "  %6s  %-" width "s  %9s  %9s  %7s  %13s  %s")]
      (println (str "A " (:dir ra)))
      (println (str "B " (:dir rb)))
      (println (fmt "inside %d,%d %dx%d" bx by bw bh))
      (println)
      (println (fmt line "at" "input" "first ms" "rest ms" "frames" "amount" "picture at rest"))
      (doseq [{:keys [x y box why]} rows]
        (println
          (str/trimr
            (fmt line
                 (fmt "%.2f" (:start x))
                 (:text x)
                 (str (ms (:first x)) "/" (ms (:first y)))
                 (str (ms (:last x)) "/" (ms (:last y)))
                 (str (:frames x) "/" (:frames y))
                 (str (:sum x) "/" (:sum y))
                 (str (if-let [[x1 y1 x2 y2] box]
                        (fmt "DIFFERS at %d,%d %dx%d" x1 y1 (inc (- x2 x1)) (inc (- y2 y1)))
                        "same")
                      (when (seq (remove #{"picture"} why))
                        (str "   <- " (str/join ", " (remove #{"picture"} why))))
                      (when (:stall x) (str "   (A stalled " (ms (:stall x)) " ms)"))
                      (when (:stall y) (str "   (B stalled " (ms (:stall y)) " ms)")))))))
      (doseq [{:keys [x y]} curves]
        (println)
        (println (fmt "  %.2f  %s" (:start x) (:text x)))
        (println (str "    A amount " (wrap-numbers (:amounts x) "             ")))
        (println (str "    B amount " (wrap-numbers (:amounts y) "             "))))
      (println)
      (when (seq odd)
        (fail! (str (count odd) " of " (count rows) " inputs differ")))
      (println (str "the same: all " (count rows) " inputs"))
      {:inputs (count rows) :differ 0})))
