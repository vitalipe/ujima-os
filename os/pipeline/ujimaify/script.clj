(ns pipeline.ujimaify.script
  "Runs INSIDE the target chroot as root. Stages and enables the boot services that turn the
   staged runtime + desktop into a bootable session (the session unit, its stop path and
   xinitrc, the persistent journal, the /ujima layout), then stamps the build. File contents
   live in os/pipeline/ujimaify/<concern>/. fstab is written per slot at install time
   (ujima.device.ab/install-into-slot!), not here."
  (:refer-clojure :exclude [run!])
  (:require [lib.shell :refer [$! with-console-out]]
            [build.files :as files]))


(defn run! [{:keys [project]}]
  (with-console-out
    ;; the desktop session: the supervising unit (PAMName/teardown story lives in the
    ;; file), its stop path, the xinitrc startx runs, and the session target with its user units
    (files/install! project "ujimaify/session/ujima.service" "/etc/systemd/system/ujima.service")
    (files/install! project "ujimaify/session/ujima-session-stop" "/usr/local/bin/ujima-session-stop")
    (files/install! project "ujimaify/session/ujima-splash" "/usr/local/bin/ujima-splash")
    (files/install! project "ujimaify/session/xinitrc" "/etc/X11/xinit/xinitrc")
    (files/install! project "ujimaify/session/ujima-shell.service" "/etc/systemd/user/ujima-shell.service")
    (files/install! project "ujimaify/session/ujima-portal.service" "/etc/systemd/user/ujima-portal.service")
    (files/install! project "ujimaify/session/ujima-session.target" "/etc/systemd/user/ujima-session.target")
    (files/install! project "ujimaify/session/user-manager.conf" "/etc/systemd/system/user@.service.d/ujima.conf")
    ;; the session tier stays resident: MemoryMin on every ancestor down to the session scope
    (files/install! project "ujimaify/session/memory-user-slice.conf" "/etc/systemd/system/user.slice.d/ujima.conf")
    (files/install! project "ujimaify/session/memory-user-slice.conf" "/etc/systemd/system/user-.slice.d/ujima.conf")
    (files/install! project "ujimaify/session/memory-session-scope.conf" "/etc/systemd/system/session-.scope.d/ujima.conf")
    (files/install! project "ujimaify/session/memory-app-slice.conf" "/etc/systemd/user/app.slice.d/ujima.conf")
    ($! systemctl enable "ujima")
    (files/install! project "ujimaify/session/plymouth-quit.conf"
                    "/etc/systemd/system/plymouth-quit.service.d/ujima.conf")

    ;; persistent capped journal on storage + the /ujima runtime dirs
    (files/install! project "ujimaify/journal/ujima.conf" "/etc/systemd/journald.conf.d/ujima.conf")
    (files/install! project "ujimaify/layout/ujima-layout.conf" "/etc/tmpfiles.d/ujima-layout.conf")

    ;; swap = zram only, lz4, swappiness for RAM-backed swap (the why lives in the files)
    (files/install! project "ujimaify/swap/rpi-swap.conf" "/etc/rpi/swap.conf.d/ujima.conf")
    (files/install! project "ujimaify/swap/zram-generator.conf" "/etc/systemd/zram-generator.conf.d/30-ujima.conf")
    (files/install! project "ujimaify/swap/sysctl.conf" "/etc/sysctl.d/30-ujima-swap.conf")

    ;; overlayfs rejects `mount -o remount` via the modern mount API ("No changes allowed in
    ;; reconfigure"), so systemd-remount-fs — which remounts / rw early in boot — fails under the
    ;; overlay root. The overlay already gives us a writable / (the tmpfs upper), so the service is
    ;; redundant: mask it. Pairs with the boot stage's cmdline: without one of `overlayroot=tmpfs` or
    ;; `rw` there, / mounts read-only and nothing ever remounts it.
    ($! ln -sf "/dev/null" "/etc/systemd/system/systemd-remount-fs.service")))
