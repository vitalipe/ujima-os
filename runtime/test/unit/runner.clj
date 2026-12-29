(ns runner
  (:require [clojure.test :as test]
            [lib.observe-test]
            [lib.task.observable-test]
            [lib.task.flow-test]
            [lib.task.task-test]
            [lib.task.probe-test]
            [lib.cli-test]

            [lib.shell-test]
            [lib.shell.command-test]

            [ujima.sudo-test]

            [lib.edn-test]
            [lib.io-test]
            [lib.hmac-test]
            [lib.http.signature-test]
            [lib.http.routes-test]
            [lib.http.auth-test]

            [schema.ujima.app-test]
            [schema.ujima.storage-test]
            [ujima.control.registry-test]
            [ujima.linux.converge-test]
            [ujima.device-test]
            [ujima.control-test]
            [ujima.migration.export-test]
            [ujima.migration.import-test]
            [ujima.control.commands-test]
            [ujima.control.queries-test]
            [ujima.circle-test]
            [ujima.circle.beat-test]
            [ujima.circle.peers-test]
            [ujima.circle.self-test]
            [ujima.circle.api-test]

            [ujima.linux.audio-test]
            [ujima.linux.i3-test]
            [ujima.linux.net-test]
            [ujima.linux.net.wifi-test]
            [ujima.linux.smb-test]
            [ujima.desktop.places.links-test]
            [ujima.linux.systemd-test]
            [ujima.linux.memory-test]
            [ujima.linux.disk.block-test]
            [ujima.linux.disk.mount-test]
            [lib.http-test]
            [ujima.desktop.http-test]
            [ujima.desktop.http.streams-test]
            [ujima.desktop.places-test]
            [ujima.desktop.app.catalog-test]
            [ujima.desktop.app.catalog.loader-test]
            [ujima.desktop.app.act-test]
            [ujima.desktop.guard-test]
            [ujima.desktop.app-test]
            [ujima.storage-test]
            [ujima.pack-test]
            [ujima.events.audio-test]
            [ujima.events.token-test]))


(def test-namespaces
  '[lib.observe-test
    lib.task.observable-test
    lib.task.task-test
    lib.task.flow-test
    lib.task.probe-test
    lib.cli-test

    lib.shell-test
    lib.shell.command-test

    ujima.sudo-test

    lib.edn-test
    lib.io-test
    lib.hmac-test
    lib.http.signature-test
    lib.http.routes-test
    lib.http.auth-test

    schema.ujima.app-test
    schema.ujima.storage-test
    ujima.control.registry-test
    ujima.linux.converge-test
    ujima.device-test
    ujima.control-test
    ujima.migration.export-test
    ujima.migration.import-test
    ujima.control.commands-test
    ujima.control.queries-test
    ujima.circle-test
    ujima.circle.beat-test
    ujima.circle.peers-test
    ujima.circle.self-test
    ujima.circle.api-test

    ujima.linux.audio-test
    ujima.linux.i3-test
    ujima.linux.net-test
    ujima.linux.net.wifi-test
    ujima.linux.smb-test
    ujima.desktop.places.links-test
    ujima.linux.systemd-test
    ujima.linux.memory-test
    ujima.linux.disk.block-test
    ujima.linux.disk.mount-test
    lib.http-test
    ujima.desktop.http-test
    ujima.desktop.http.streams-test
    ujima.desktop.places-test
    ujima.desktop.app.catalog-test
    ujima.desktop.app.catalog.loader-test
    ujima.desktop.app.act-test
    ujima.desktop.guard-test
    ujima.desktop.app-test
    ujima.storage-test
    ujima.pack-test
    ujima.events.audio-test
    ujima.events.token-test])


(defn -main [& _]
  (let [{:keys [fail error]} (apply test/run-tests test-namespaces)]
    (when (pos? (+ fail error))
      (System/exit 1))))
