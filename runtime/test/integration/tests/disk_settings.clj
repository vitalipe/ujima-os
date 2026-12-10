(ns integration.tests.disk-settings
  "`bb disk autoboot slot <A|B> settings`, run as a dev types it, on a loop image whose
   slot A carries this checkout's runtime (fixtures/runtime-pack!)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]

            [integration.fixtures :as fixtures]
            [integration.tests.ab-disk :refer [test! fail! assert= run-tests!]]

            [lib.io :refer [slurp-text]]
            [lib.shell :refer [sh? require-root!]]
            [ujima.linux.disk.loop :as loopback]
            [ujima.device.ab.autoboot.partitions :as partitions]))


(def essid [:network :wifi :essid])


(defn- settings
  "-> {:ok? :out :err} of `bb disk autoboot slot SLOT settings IMG args…`."
  [img slot & args]
  (apply sh? "bb" "disk" "autoboot" "slot" slot "settings" (str img) args))


(defn- read-slot!
  "A read's EDN, failing the test when the command fails."
  [img slot & args]
  (let [{:keys [ok? out err]} (apply settings img slot (concat args ["--format" "edn"]))]
    (when-not ok?
      (fail! "Expected the read to succeed" {:slot slot :args args :err err :out out}))
    (edn/read-string out)))


(defn- read! [img & args]
  (apply read-slot! img "A" args))


(defn- write! [img name value scope]
  (let [{:keys [ok? out err]} (settings img "A" name value "--scope" scope)]
    (when-not ok?
      (fail! "Expected the set to succeed" {:name name :value value :err err :out out}))
    true))


(defn- assert-refused!
  "The command must fail and say why with SAYS."
  [message says {:keys [ok? out err]}]
  (when (or ok? (not (str/includes? (str err out) says)))
    (fail! message {:expected-in-output says :ok? ok? :err err :out out}))
  true)


(defn- superblock
  "The primary ext4 superblock of a slot partition. Any read-write mount rewrites it."
  [img slot part]
  (loopback/with-loopback-device [dev img]
    (let [blk (get-in (partitions/device->partitions-by-name dev) [slot part])
          buf (byte-array 1024)]
      (with-open [f (java.io.RandomAccessFile. (str blk) "r")]
        (.seek f 1024)
        (.readFully f buf))
      (vec buf))))


(defn- leftovers []
  ;; not fs/glob: its walk of /tmp gives up on the first folder it may not read
  {:folders (->> (fs/list-dir "/tmp")
                 (map str)
                 (filter #(str/includes? % "/ujima-slot-"))
                 (sort)
                 (vec))
   :mounts  (filterv #(str/includes? % "ujima-slot-") (str/split-lines (slurp-text "/proc/mounts")))})


(defn test-install! [img pack-file]
  (let [{:keys [ok? out err]} (sh? "bb" "disk" "autoboot" "from-pack" (str pack-file) (str img))]
    (when-not ok?
      (fail! "Expected the install to succeed" {:err err :out out}))
    true))


(defn test-fresh-slot! [img]
  (assert= "A fresh slot holds no settings" [] (read! img))
  (assert= "A known setting nobody set comes from the default"
           {:setting essid :via :default :scopes {}}
           (read! img "network/wifi/essid")))


(defn test-read-leaves-the-slot-alone! [img]
  (let [before [(superblock img :a :root) (superblock img :a :config)]]
    (read! img)
    (read! img "network/wifi/essid")
    (assert= "A read must write neither the slot's root nor its settings partition"
             before
             [(superblock img :a :root) (superblock img :a :config)])))


(defn test-unknown-name! [img]
  (assert-refused! "An unknown setting name must be refused" "knows no setting"
                   (settings img "A" "network/wifi/esid")))


(defn test-set-needs-scope! [img]
  (assert-refused! "A set without --scope must be refused" "--scope circle|device"
                   (settings img "A" "network/wifi/essid" "Lab Wifi"))
  (assert-refused! "--scope on a read must be refused" "--scope goes with a value"
                   (settings img "A" "network/wifi/essid" "--scope" "device"))
  (assert= "A refused set writes nothing" [] (read! img)))


(defn test-set! [img]
  (write! img "network/wifi/essid" "Lab Wifi" "device")
  (assert= "A set lands in its scope"
           {:setting essid :effective "Lab Wifi" :via :device :scopes {:device "Lab Wifi"}}
           (read! img "network/wifi/essid")))


(defn test-device-over-circle! [img]
  (write! img "network/wifi/essid" "Circle Wifi" "circle")
  (assert= "The device scope wins and the circle value still shows"
           {:setting   essid
            :effective "Lab Wifi"
            :via       :device
            :scopes    {:circle "Circle Wifi" :device "Lab Wifi"}}
           (read! img "network/wifi/essid")))


(defn test-values! [img]
  (write! img "network/wifi/mode" ":off" "circle")
  (assert= "A value that reads as EDN is that value"
           :off
           (:effective (read! img "network/wifi/mode")))

  (assert-refused! "Bare digits are a number, which a text setting refuses" "refuses"
                   (settings img "A" "network/wifi/psk" "12345678" "--scope" "device"))
  (write! img "network/wifi/psk" "\"12345678\"" "device")
  (assert= "Quoted digits are text"
           "12345678"
           (:effective (read! img "network/wifi/psk"))))


(defn test-slot-validates! [img]
  (assert-refused! "The slot must refuse a value outside the setting's shape" "refuses"
                   (settings img "A" "network/wifi/mode" ":of" "--scope" "circle"))
  (assert-refused! "The slot must refuse a scope the setting does not allow" "refuses"
                   (settings img "A" "circle/name" "Lab" "--scope" "device"))
  (assert= "A refused set leaves the earlier value"
           :off
           (:effective (read! img "network/wifi/mode"))))


(defn test-list! [img]
  (assert= "All lists one record per setting somebody set, by name"
           [[:network :wifi :essid] [:network :wifi :mode] [:network :wifi :psk]]
           (mapv :setting (read! img)))

  (let [{:keys [ok? out]} (settings img "A" "network/wifi/essid" "--format" "json")]
    (when-not (and ok? (str/includes? out "\"setting\":\"network/wifi/essid\"")
                   (str/includes? out "\"via\":\"device\""))
      (fail! "JSON names the setting by its path and its scope" {:out out}))
    true))


(defn test-root-never-written! [img root-before]
  (assert= "No read or set may write the slot's root"
           root-before
           (superblock img :a :root)))


(defn test-empty-slot! [img]
  (assert-refused! "A slot with no install must be refused" "nothing installed there"
                   (settings img "B")))


(def seed
  [{:scope :circle :setting [:circle :name] :value "Lab"}
   {:scope :device :setting [:system :name] :value "pc-1"}])


(defn test-install-seeds! [img pack-file seed-file]
  (spit (str seed-file) (pr-str seed))
  (let [{:keys [ok? out err]} (sh? "bb" "disk" "autoboot" "slot" "B" "from-pack"
                                   (str pack-file) (str img) (str seed-file))]
    (when-not ok?
      (fail! "Expected the seeded install to succeed" {:err err :out out})))

  (assert= "An install's settings file lands in the slot it installs"
           [{:setting [:circle :name] :effective "Lab"  :via :circle :scopes {:circle "Lab"}}
            {:setting [:system :name] :effective "pc-1" :via :device :scopes {:device "pc-1"}}]
           (read-slot! img "B"))

  (let [{:keys [ok? out]} (settings img "B")]
    (when-not (and ok? (str/includes? out "this disk boots slot A, not B"))
      (fail! "A slot the disk does not boot must say so" {:out out}))
    true))


(defn test-nothing-left-behind! [before]
  (assert= "No work folder or mount may outlive a command" before (leftovers)))


(defn run! [{tmp :tmp}]
  (let [img         (fs/path tmp "test-disk.img")
        pack-file   (fixtures/runtime-pack! (fs/path tmp "fixture.pack"))
        root-before (atom nil)
        left-before (leftovers)]

    (require-root!)

    (run-tests!
      [["0. install the runtime fixture into slot A"
        #(test-install! img pack-file)]

       ["1. a fresh slot"
        #(do (reset! root-before (superblock img :a :root))
             (test-fresh-slot! img))]

       ["2. a read leaves the slot alone"
        #(test-read-leaves-the-slot-alone! img)]

       ["3. an unknown name"
        #(test-unknown-name! img)]

       ["4. a set needs a scope"
        #(test-set-needs-scope! img)]

       ["5. set"
        #(test-set! img)]

       ["6. device over circle"
        #(test-device-over-circle! img)]

       ["7. values"
        #(test-values! img)]

       ["8. the slot validates"
        #(test-slot-validates! img)]

       ["9. all + json"
        #(test-list! img)]

       ["10. the slot's root was never written"
        #(test-root-never-written! img @root-before)]

       ["11. a slot with no install"
        #(test-empty-slot! img)]

       ["12. an install seeds slot B"
        #(test-install-seeds! img pack-file (fs/path tmp "seed.edn"))]

       ["13. nothing left behind"
        #(test-nothing-left-behind! left-before)]])))
