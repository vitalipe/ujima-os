(ns tools.cmd.disk
  "The full-disk column, one subtree per boot scheme (autoboot today): every verb
   takes a disk TARGET — an .img file (loopback-attached) or a real block
   device, the same object either way. `autoboot from-pack` is the installer:
   layout -> slot A -> activate, rendered as one task."
  (:require
    [clojure.string :as str]
    [clojure.pprint :refer [pprint]]
    [babashka.fs :as fs]
    [clojure.edn :as edn]
    [lib.cli :as cli]
    [lib.edn :refer [edn->json]]
    [lib.io :refer [slurp-edn slurp-text]]
    [lib.shell :refer [$! $? sh? require-root!]]
    [lib.task.flow :refer [flow <step! <join!]]
    [ujima.linux.disk :refer [block-device? carries-data? device->signatures]]
    [ujima.linux.disk.loop :as loopback]
    [ujima.linux.disk.mount :as mount]
    [ujima.pack :as ujima-pack]
    [ujima.device.ab :as ab]
    [ujima.device.ab.autoboot :as ab-auto]
    [ujima.device.ab.autoboot.bootfiles :as bootfiles]
    [ujima.device.ab.autoboot.partitions :as partitions]
    [tools.cmd.pack :as pack]))


;; 28 GiB fits a real 32 GB card; the storage partition fills the actual medium.
(def ^:private image-bytes 30064771072)


(defn- with-disk*
  "Run f on the disk's block device: a real device passes through, an .img file is
   loopback-attached for the extent of f."
  [target f]
  (if (block-device? target)
    (f target)
    (loopback/with-loopback-device [dev target]
      (f dev))))


(defn- ->slot [s]
  (or (get {"a" :a "b" :b} (str/lower-case (str s)))
      (throw (ex-info "slot must be A or B" {:actual s}))))


;; this file IS the autoboot subtree, so verbs construct its record directly;
;; A/B operations still gate on the disk's actual layout.
(defn- ->disk [dev]
  (ab-auto/->disk {:device dev}))


(defn- prepare-media!
  "An .img target is (re)created sparse; a block device carrying data refuses
   without `wipe`. `partx -d` because `wipefs` leaves the kernel's nodes behind."
  [target wipe]
  (if (block-device? target)
    (when (carries-data? target)
      (when-not wipe
        (throw (ex-info "device carries data — pass --wipe to destroy it"
                        {:target     target
                         :signatures (device->signatures target)})))
      ($! wipefs -a [target])
      ($? partx -d [target])
      ($! partprobe [target])
      ($! udevadm settle))
    (do (fs/delete-if-exists target)
        ($! truncate -s (str image-bytes) (str target)))))


;; ── seeding ─────────────────────────────────────────────────────────────────

;; the same vendored qemu the image build injects — binfmt resolves it at this
;; fixed path INSIDE the chroot
(def ^:private qemu-src    "os/build/vendor/qemu-aarch64-static")
(def ^:private qemu-chroot "/usr/bin/qemu-aarch64-static")


(defn- read-edn [s]
  (try (edn/read-string (str/trim (str s))) (catch Throwable _ nil)))


(defn- ujimactl-chroot!
  "Run the slot's own ujimactl in ROOT-MNT with IN on its stdin; -> its stdout.

   The unwind is best-effort, then loud: one busy bind cannot strand the rest, and a
   mount left pointing into the image is an error, not a log line."
  [root-mnt args in]
  (let [binds  ["/dev" "/proc" "/sys"]
        result (try
                 (doseq [b binds] ($! mount --bind [b] (str root-mnt b)))
                 ($! cp [qemu-src] (str root-mnt qemu-chroot))
                 (let [{:keys [ok? out err]} (apply sh? (if in {:in in} {})
                                                    :chroot (str root-mnt) "/usr/local/bin/ujimactl"
                                                    args)]
                   (when-not ok?
                     (throw (ex-info "the slot's ujimactl failed"
                                     {:args (vec (remove nil? args)) :error (str err out)})))
                   {:value (str out)})
                 (catch Throwable e {:thrown e}))

        debris (let [{:keys [ok? err]} ($? rm -f (str root-mnt qemu-chroot))]
                 (when-not ok? {:path (str root-mnt qemu-chroot) :error (str/trim (str err))}))
        stuck  (->> (map #(str root-mnt %) (reverse binds))
                    (filter mount/mount-point?)
                    (keep (fn [m]
                            (let [{:keys [ok? err]} ($? umount [m])]
                              (when-not ok? {:mount m :error (str/trim (str err))}))))
                    (vec))]

    (binding [*out* *err*]
      (when debris
        (println (str "left in the image: " (:path debris) " — " (:error debris))))
      (doseq [{:keys [mount error]} stuck]
        (println (str "stuck mount: " mount " — " error))))

    (when-let [e (:thrown result)]
      (throw e))
    (when (seq stuck)
      (throw (ex-info "the chroot unwind left mounts pointing into the image"
                      {:stuck stuck})))
    (:value result)))


(defn- seed-chroot!
  "Pipe ENTRIES into the slot's own seed and read its report back. Nothing is written
   into the slot to do it, so a seed file's secrets never land in the image."
  [root-mnt entries dry-run]
  (let [out    (ujimactl-chroot! root-mnt ["migration" "seed" (when dry-run "--dry-run")]
                                 (pr-str entries))
        report (read-edn out)]
    (when-not (map? report)
      (throw (ex-info "the slot's seed answered with no report" {:out out})))
    report))


(defn- seed-slot!
  "Seed the slot through its OWN runtime: mount the slot root, mount this slot's own
   UJCFG partition at /ujima/settings, chroot (aarch64 under qemu), seed.

   Dry-runs first and refuses on ANY drop. A seed file is hand-written, so a setting the
   image will not take is a typo — unlike an upgrade's entries, which come off a machine's
   own export where a drop just means the registry moved."
  [dev slot seed-file]
  (let [entries (slurp-edn seed-file)
        parts   (partitions/device->partitions-by-name dev)
        {:keys [root] cfg-blk :config} (get parts slot)]
    (mount/with-mounted-ext4 [root-mnt root]
      (let [settings (str root-mnt "/ujima/settings")]
        (try
          ($! mount -t ext4 [cfg-blk] [settings])

          (let [{:keys [dropped]} (seed-chroot! root-mnt entries true)]
            (when (seq dropped)
              (throw (ex-info "the image refuses settings in this seed file"
                              {:refused (mapv (juxt :error :entry) dropped)}))))

          (let [{:keys [applied]} (seed-chroot! root-mnt entries false)]
            (println (str "seeded " applied " settings -> slot " (name slot))))

          (finally
            (when (mount/mount-point? settings)
              ($! umount [settings]))))))))


(defn- require-seed-file!
  "Fail-fast syntactic gate; the pack's own runtime is the semantic authority."
  [seed-file]
  (let [entries (slurp-edn seed-file ::unreadable)]
    (when (or (= ::unreadable entries)
              (not (sequential? entries))
              (empty? entries))
      (throw (ex-info "settings file unreadable or not a non-empty vector of entries"
                      {:settings seed-file})))))


;; ── a slot's settings ───────────────────────────────────────────────────────

(defn- mounts-under
  "Mount points below DIR, deepest first. Throws when the table cannot be read: an
   empty answer would let the caller delete a folder that still has mounts in it."
  [dir]
  (let [table (slurp-text "/proc/mounts" nil)]
    (when-not table
      (throw (ex-info "cannot read /proc/mounts" {:dir dir})))
    (->> (str/split-lines table)
         (map #(second (str/split % #" ")))
         (filter #(str/starts-with? % (str dir "/")))
         (sort-by count >))))


(defn- with-work-dir*
  "Run f on a fresh folder in /tmp to mount under. Every mount under it is undone after,
   deepest first, and the folder is deleted only when none is left."
  [f]
  (let [work   (str (fs/create-temp-dir {:dir "/tmp" :prefix "ujima-slot-"}))
        result (try {:value (f work)} (catch Throwable e {:thrown e}))]
    (doseq [m (mounts-under work)]
      ($? umount [m]))
    (let [stuck (vec (mounts-under work))]
      (if (seq stuck)
        (binding [*out* *err*]
          (println (str "still mounted under " work " — unmount by hand before deleting it:"))
          (doseq [m stuck] (println " " m)))
        ($! rm -rf --one-file-system [work]))
      (when-let [e (:thrown result)]
        (throw e))
      (when (seq stuck)
        (throw (ex-info "the unwind left mounts behind" {:stuck stuck})))
      (:value result))))


(defn- with-slot-runtime*
  "Run f on a root where the slot's own ujimactl can run and the slot's root is never
   written: an overlay in /tmp over the root mounted read-only. With `write` the slot's
   settings partition is mounted there read-write, else its files are copied in."
  [dev slot write f]
  (let [{:keys [root config]} (get (partitions/device->partitions-by-name dev) slot)]
    (with-work-dir*
      (fn [work]
        (let [[lower upper scratch merged cfg]
              (mapv #(str (fs/create-dir (fs/path work %))) ["lower" "upper" "work" "root" "cfg"])
              settings (str merged "/ujima/settings")]
          (try
            (mount/mount! "ext4" root lower ["ro"])
            (catch Exception e
              (cli/user-error! (str "slot " (str/upper-case (name slot))
                                    "'s root does not mount — nothing installed there? "
                                    (ex-message e))
                               {})))
          ($! mount -t overlay overlay
              -o (str "lowerdir=" lower ",upperdir=" upper ",workdir=" scratch)
              [merged])
          (when-not (fs/exists? (str merged "/usr/local/bin/ujimactl") {:nofollow-links true})
            (cli/user-error! (str "slot " (str/upper-case (name slot)) " holds no UjimaOS install") {}))
          (if write
            (mount/mount! "ext4" config settings)
            (do (mount/mount! "ext4" config cfg ["ro"])
                ($! cp -a (str cfg "/.") [settings])
                ($! umount [cfg])))
          (f merged))))))


(defn- boot-slot [dev]
  (let [{:keys [control]} (partitions/device->partitions-by-name dev)]
    (with-work-dir*
      (fn [work]
        (let [ctl (str (fs/create-dir (fs/path work "ctl")))]
          (mount/mount! "vfat" control ctl ["ro"])
          (ab-auto/idx->slot (:boot (bootfiles/autoboot ctl))))))))


(defn- require-unmounted!
  [dev slot]
  (let [{:keys [control] {:keys [root config]} slot} (partitions/device->partitions-by-name dev)
        mounts (vec (mapcat mount/device->mount-points [control root config]))]
    (when (seq mounts)
      (cli/user-error! (str "unmount first: " (str/join ", " mounts)) {}))))


(defn- ->setting-path
  "`network/wifi/essid` -> [:network :wifi :essid], the spelling /api uses."
  [s]
  (let [parts (remove str/blank? (str/split (str s) #"/"))]
    (when (empty? parts)
      (cli/user-error! "a setting name looks like network/wifi/essid" {}))
    (mapv keyword parts)))


(defn- setting-name [path]
  (str/join "/" (map name path)))


(defn- ->value
  "Text unless ALL of it reads as one EDN value that is not a bare word."
  [s]
  (let [forms (read-edn (str "[" s "]"))]
    (if (and (= 1 (count forms)) (not (symbol? (first forms))))
      (first forms)
      s)))


;; a card is not running, so only the persisted scopes hold values; the last one
;; holding a value wins, as control.registry/effective-scope decides on the machine
(def ^:private scope-order [:circle :device])


(defn- ->records
  "Seed entries -> one record per setting, in the shape /api gives a setting. An export
   carries no defaults, so only a setting somebody set has a record."
  [entries]
  (->> (group-by :setting entries)
       (map (fn [[setting held]]
              (let [scopes (into {} (map (juxt :scope :value)) held)
                    via    (last (filter #(contains? scopes %) scope-order))]
                {:setting setting :effective (get scopes via) :via via :scopes scopes})))
       (sort-by #(setting-name (:setting %)))
       (vec)))


(defn- held-scopes [scopes]
  (filter #(contains? scopes %) scope-order))


(defn- print-record!
  [{:keys [setting effective via scopes]} label]
  (if (= :default via)
    (println (str (setting-name setting) " is not set — " label "'s default applies"))
    (do (println (str (setting-name setting) " = " (pr-str effective) "   (from " (name via) ")"))
        (doseq [scope (held-scopes scopes)]
          (println (format "  %-7s %s" (name scope) (pr-str (get scopes scope))))))))


(defn- print-records!
  [records label]
  (let [width (apply max 0 (map #(count (setting-name (:setting %))) records))]
    (when (empty? records)
      (println (str "nothing is set — " label "'s defaults apply")))
    (doseq [{:keys [setting effective via scopes]} records]
      (let [under (remove #{via} (held-scopes scopes))]
        (println (str (format (str "%-" width "s  %s   (from %s") (setting-name setting)
                              (pr-str effective) (name via))
                      (when (seq under)
                        (str ", over "
                             (str/join ", " (map #(str (name %) " " (pr-str (get scopes %))) under))))
                      ")"))))))


(defn- print-settings!
  "FOUND is one record (a get) or a vector of them (all)."
  [found fmt label]
  (case fmt
    "edn"   (pprint found)
    "json"  (let [named #(update % :setting setting-name)]
              (println (edn->json (if (map? found) (named found) (mapv named found)))))
    "human" (if (map? found)
              (print-record! found label)
              (print-records! found label))))


(defn- known-setting?
  "The slot's seed names an unknown setting before it looks at the value."
  [root-mnt path]
  (let [{:keys [dropped]} (seed-chroot! root-mnt [{:scope :device :setting path :value nil}] true)]
    (not-any? #(str/starts-with? (str (:error %)) "unknown setting") dropped)))


(defn- slot-settings
  "What somebody set in the slot, read through the slot's own export: every record, or
   PATH's own — `:via :default` when no scope holds it."
  [dev slot path]
  (with-slot-runtime* dev slot false
    (fn [root-mnt]
      (let [entries (read-edn (ujimactl-chroot! root-mnt ["migration" "export"] nil))
            _       (when-not (vector? entries)
                      (throw (ex-info "the slot's export answered with no settings" {})))
            records (->records entries)
            found   (first (filter #(= path (:setting %)) records))]
        (cond
          (nil? path) records
          found       found

          (known-setting? root-mnt path)
          {:setting path :via :default :scopes {}}

          :unknown
          (cli/user-error! (str "slot " (str/upper-case (name slot)) " knows no setting "
                                (setting-name path))
                           {}))))))


(defn- set-slot-setting!
  "One entry through the slot's own seed, which validates it; only the slot's settings
   partition is written."
  [dev slot {:keys [setting value] :as entry}]
  (with-slot-runtime* dev slot true
    (fn [root-mnt]
      (when-let [{:keys [error]} (first (:dropped (seed-chroot! root-mnt [entry] true)))]
        (cli/user-error! (str "slot " (str/upper-case (name slot)) " refuses "
                              (setting-name setting) " = " (pr-str value) " — " error)
                         {}))
      (seed-chroot! root-mnt [entry] false))))


(defn- settings!
  "`slot <A|B> settings <target> [<name> [<value>]]`: all | get | set."
  [dev slot {setting :name fmt :format :keys [value scope]}]
  (when (and scope (nil? value))
    (cli/user-error! "--scope goes with a value to set" {}))
  (partitions/require-ab-partition-layout! dev)
  (require-unmounted! dev slot)
  (let [path  (some-> setting ->setting-path)
        scope (some-> scope keyword)
        label (str "slot " (str/upper-case (name slot)))
        boot  (boot-slot dev)
        note  (when-not (= boot slot)
                (str "note: this disk boots slot " (some-> boot name str/upper-case)
                     ", not " (str/upper-case (name slot))))]
    (cond
      (nil? value)
      (do (print-settings! (slot-settings dev slot path) fmt label)
          (when (and note (= "human" fmt))
            (println note)))

      (nil? scope)
      (do (print-settings! (slot-settings dev slot path) "human" label)
          (cli/user-error! "a set needs --scope circle|device" {}))

      :set
      (let [value (->value value)]
        (set-slot-setting! dev slot {:scope scope :setting path :value value})
        (println (str label ": " (name scope) " " (setting-name path) " = " (pr-str value)))
        (when note (println note))))))


(defn empty!
  "Write an empty autoboot A/B layout onto blank media."
  [{:keys [target wipe]}]
  (require-root!)
  (prepare-media! target wipe)
  (with-disk* target
    (fn [dev] (cli/run-and-display! (ab/write-ujima-layout! (->disk dev)))))
  (println "created autoboot A/B layout ->" target))


(defn from-pack!
  "The installer: layout -> slot A -> seed (when given) -> activate, as a cold
   flow the CLI wrapper runs + renders."
  [{:keys [pack target settings wipe]}]
  (require-root!)
  (flow :install
    (<step! 5 :preflight
      (progress! 0 "validating pack")
      (ujima-pack/check-head! pack)
      (when settings
        (require-seed-file! settings)))

    (<step! 10 :media
      (progress! 0 "preparing target media")
      (prepare-media! target wipe))

    (with-disk* target
      (fn [dev]
        (let [disk (->disk dev)]
          (<join! 20 (ab/write-ujima-layout! disk))

          (<join! 90 (ab/install-into-slot! disk pack :a))

          (when settings
            (<step! 97 :seed
              (progress! 0 "seeding settings (slot A chroot)")
              (seed-slot! dev :a settings)))

          (<step! 100 :activate
            (progress! 0 "activating slot A")
            (ab/set-boot-slot! disk :a)))))

    {:pack (str pack) :target (str target) :slot :a :seeded (boolean settings)}))


(defn slot!
  "Dispatch `disk autoboot slot <A|B> <verb> …`:
   from-pack <pack> <target> [settings.edn] | from-image <img> <target> [settings.edn] |
   activate <target> | settings <target> [<name> [<value>]]."
  [{:keys [slot verb a b c scope format]}]
  (require-root!)
  (let [slot     (->slot slot)
        install! (fn [pack target]
                   (when c (require-seed-file! c))
                   (with-disk* target
                     (fn [dev]
                       (cli/run-and-display! (ab/install-into-slot! (->disk dev) pack slot))
                       (when c
                         (println "seeding settings -> slot" (name slot))
                         (seed-slot! dev slot c)))))]
    (case verb
      "from-pack"
      (do (when-not (and a b)
            (throw (ex-info "usage: disk autoboot slot <A|B> from-pack <pack> <img|blockdev> [settings.edn]" {})))
          (install! a b)
          (println "installed" a "-> slot" (name slot) "on" b))

      ;; SLOW by choice: packs to a throwaway file, because unpack! only reads tar members.
      "from-image"
      (do (when-not (and a b)
            (throw (ex-info "usage: disk autoboot slot <A|B> from-image <img> <img|blockdev> [settings.edn]" {})))
          (fs/with-temp-dir [work {:prefix "ujima-from-image-"}]
            (let [tmp-pack (str (fs/path work "image.pack"))]
              (println "packing" a "-> temp pack")
              (pack/make! {:src a :out tmp-pack})
              (install! tmp-pack b)))
          (println "installed" a "-> slot" (name slot) "on" b))

      "activate"
      (do (when (or (nil? a) b c)
            (throw (ex-info "usage: disk autoboot slot <A|B> activate <img|blockdev>" {})))
          (with-disk* a (fn [dev] (ab/set-boot-slot! (->disk dev) slot)))
          (println "boot slot ->" (name slot) "on" a))

      "settings"
      (with-disk* a
        (fn [dev]
          (settings! dev slot {:name b :value c :scope scope :format format})))

      (throw (ex-info (str "unknown slot verb: " verb)
                      {:expected #{"from-pack" "from-image" "activate" "settings"}})))))


(defn info!
  "Print the disk's ujima view: slots + installed metadata + boot selection, nil-ish
   message when the target carries no ujima A/B layout."
  [{:keys [target]}]
  (require-root!)
  (let [info (with-disk* target (fn [dev] (ab/ujima-disk-info (->disk dev))))]
    (if info
      (pprint info)
      (println "not a ujima A/B disk:" target))))


;; ── the CLI ─────────────────────────────────────────────────────────────────

(def cli
  {"disk"
   {"autoboot"
    {"empty"
     {:usage "Usage: disk autoboot empty <img|blockdev> [--wipe]"
      :target empty!
      :args [:target]
      :spec {:target {:desc "Disk target: .img file or block device" :require true}
             :wipe   {:coerce :boolean
                      :desc "Destroy existing partitions on a block device"}}}

     "from-pack"
     {:usage "Usage: disk autoboot from-pack <pack> <img|blockdev> [settings.edn] [--wipe]"
      :target from-pack!
      :args [:pack :target :settings]
      :spec {:pack     {:desc "The .pack artifact" :require true}
             :target   {:desc "Disk target: .img file or block device" :require true}
             :settings {:desc "Settings command file, applied by the slot's own runtime"}
             :wipe     {:coerce :boolean
                        :desc "Destroy existing partitions on a block device"}}}

     "slot"
     {:usage "Usage: disk autoboot slot <A|B> from-pack <pack> <img|blockdev> [settings.edn]\n       disk autoboot slot <A|B> from-image <img> <img|blockdev> [settings.edn]\n       disk autoboot slot <A|B> activate <img|blockdev>\n       disk autoboot slot <A|B> settings <img|blockdev> [<name> [<value> --scope circle|device]] [--format human|edn|json]"
      :target slot!
      :args [:slot :verb :a :b :c]
      :spec {:slot {:desc "Slot: A or B" :require true}
             :verb {:desc "from-pack | from-image | activate | settings" :require true}
             :a    {:desc "from-pack/from-image: the source | activate, settings: the disk target" :require true}
             :b    {:desc "from-pack/from-image: the disk target | settings: a name, e.g. network/wifi/essid"
                    :coerce :string}
             :c    {:desc "from-pack/from-image: optional settings command file | settings: the value to set"
                    :coerce :string}
             :scope  {:desc "settings: the scope a value is set in"
                      :validate #{"circle" "device"}}
             :format {:desc "settings: human, edn or json"
                      :default "human"
                      :validate #{"human" "edn" "json"}}}}}

    "info"
    {:usage "Usage: disk info <img|blockdev>"
     :target info!
     :args [:target]
     :spec {:target {:desc "Disk target: .img file or block device" :require true}}}}})
