(ns pipeline.install.script
  "Runs INSIDE the target chroot (aarch64 bb under qemu) as root.
   Installs runtime packages and the runtime babashka.

   `project` is the read-only repo bind inside the chroot (default /ujima-src)."
  (:refer-clojure :exclude [run!])
  (:require [lib.shell :refer [$! with-console-out]]
            [build.apps :as apps]
            [build.deps :as deps]))


(defn run! [{:keys [project]}]
  (with-console-out
    ;; base packages ujimad needs at runtime
    ($! apt-get update)
    ($! apt-get install -y --no-install-recommends
        "ca-certificates"
        "util-linux-extra"   ; hwclock — clock! persists a set clock to the RTC; Debian split it out of util-linux
        "exfatprogs")        ; fsck.exfat — storage auto-repairs exFAT before its rw mounts; big sticks ship exFAT from the factory

    ;; ESCAPE HATCH — the one static file this script writes, deliberately NOT a concern
    ;; file: it must exist BEFORE the overlayroot install below (its postinst trigger runs
    ;; update-initramfs, which SEGFAULTS under qemu), i.e. inside the packages layer. A
    ;; constant 2-liner, so it can't go stale in the vendor cache — which is keyed by the
    ;; package payload set alone, the reason install carries NO other config: content
    ;; written here wouldn't ship until an unrelated package change invalidated the cache.
    ;; We bake a prebuilt, kernel-matched initramfs instead (the boot stage); `=no` also fits the
    ;; immutable model (the initramfs is fixed; a kernel bump is a rebuild, not in-place regen).
    (spit "/etc/initramfs-tools/update-initramfs.conf" "update_initramfs=no\nbackup_initramfs=no\n")

    ;; overlayroot: the read-only-root tmpfs overlay mechanism (lower=ro-root + upper=tmpfs at boot,
    ;; via the initramfs hook baked above). Installed into every image (the cached vendor base);
    ;; activated via the `overlayroot=tmpfs:recurse=0` cmdline token (autoboot.bootfiles/cmdline!),
    ;; and toggled off on dev with the dev-kit lock-fs.
    ($! apt-get install -y --no-install-recommends "overlayroot")

    ;; the boot splash: plymouthd + its script plugin (the theme is the boot stage's). Its postinst
    ;; trigger is the same update-initramfs no-op as above; the producer bakes it into the pin.
    ($! apt-get install -y --no-install-recommends "plymouth")

    ;; minimal desktop runtime (cached in the vendor base): i3 + core X + the legacy setuid Xorg.wrap
    ;; (so the systemd session — a non-console user — can open the VT). libgtk-3-0: the GTK apps, the
    ;; Nordic theme and the chooser module (desktop/chooser) that loads into them.
    ($! apt-get install -y --no-install-recommends
        "i3" "xserver-xorg-core" "xserver-xorg-input-libinput" "xinit"
        "xserver-xorg-legacy"
        "libgtk-3-0"
        "qt6-gtk-platformtheme" "qt5-gtk-platformtheme"  ; Qt/KDE apps (Marble, Stellarium) follow the GTK Nordic theme — the base under the portal theme (ujima.service, the ujimaify stage)
        "qt6-xdgdesktopportal-platformtheme" "qt5-xdgdesktopportal-platformtheme"  ; QFileDialog -> org.freedesktop.portal.FileChooser = the ujima picker
        "mesa-vulkan-drivers"  ; v3dv Vulkan driver for the Pi 5 V3D — Godot's Vulkan Mobile renderer
        "librsvg2-common"   ; gdk-pixbuf SVG loader (app icons in file dialogs etc.; librsvg2-2 is just the lib)
        "picom"             ; xrender compositor — transparency for floating dialogs + the transparent shell
        "x11-xserver-utils" ; xrandr — output/mode inspection + forcing; a display converge needs
                            ; it at RUNTIME on release images, so it is core, not dev-only
        "feh"               ; sets the desktop background (wall.png) on the X root — i3 `exec feh --bg-fill`
        "libfile-mimeinfo-perl" ; `mimetype` — what xdg-mime (hence xdg-open, no DE here) uses to type a file by the
                                ; shared mime database; without it the fallback `file --mime-type` calls .py/.md plain text
                                ; and .sb3 a zip, and the mimeapps routing lands everything in the Web viewer
        ;; the Qt Quick runtime: the shell (desktop/shell, a user unit the session binds) and the
        ;; Files app + its --pick dialog paint with it; the SVG image format draws the
        ;; app icons. Core, not an app recipe — the shell's home must not hang off a catalog app.
        "libqt6quick6" "libqt6qml6" "libqt6svg6" "qt6-svg-plugins"
        "qml6-module-qtquick" "qml6-module-qtquick-window" "qml6-module-qtqml-workerscript"
        ;; python3-gi: the desktop stage rasterizes wall.svg through GdkPixbuf, and bin/ujima-portal
        ;; owns the portal name over Gio (its typelib rides python3-gi) — those two, nothing wider
        "python3-gi" "gir1.2-gdkpixbuf-2.0"
        ;; bwrap: opt-in mount isolation for shell-bearing apps (mask the /ujima + /mnt partitions,
        ;; no_new_privs kills sudo inside). Pinned ahead of the wiring — live deploy can't add packages.
        "bubblewrap")

    ;; (the X wrapper + vc4 confs these packages need live in os/base/x11 — base stages
    ;; them, keeping this script packages-only so the vendor cache can't trap config edits)

    ;; audio: per-user PipeWire + WirePlumber (ships wpctl — ujima.linux.audio drives it).
    ;; pipewire-pulse serves the PulseAudio socket (chromium's audio path via libpulse),
    ;; pipewire-alsa routes plain ALSA apps. The user units are preset-enabled at install
    ;; time and start with the session's `systemd --user` (ujima.service logs in via PAM).
    ;; The session is seatless, so /dev/snd access needs the ujima user in `audio` (base).
    ($! apt-get install -y --no-install-recommends
        "pipewire" "pipewire-pulse" "pipewire-alsa" "wireplumber")

    ;; file sharing: smbd serves this machine's shared folders to the circle; the client side
    ;; (cifs-utils, the cifs module) rides the raspios base. The policy-rc.d keeps the postinst's
    ;; init script from starting a default smbd inside the chroot; base disables the unit, and
    ;; ujimad starts it when there is something to share.
    (spit "/usr/sbin/policy-rc.d" "#!/bin/sh\nexit 101\n")
    ($! chmod "0755" "/usr/sbin/policy-rc.d")
    (try ($! apt-get install -y --no-install-recommends "samba")
         (finally ($! rm -f "/usr/sbin/policy-rc.d")))

    ;; classroom apps the launcher opens: install recipes live in each app's os/apps/<id>/install.edn —
    ;; scanned by build.apps. Runs HERE so the app packages — libreoffice,
    ;; chromium, inkscape, the fetched TurboWarp, … — bake into the cached vendor base instead of
    ;; re-downloading every build. `apt-get update` above already primed the lists.
    (apps/install! project)

    ;; runtime babashka: the same vendored aarch64 binary we are running under,
    ;; copied + made executable in one shot
    ($! install -m "0755"
                (str project "/os/build/vendor/bb-aarch64")
                "/usr/local/bin/bb")

    ;; bb runtime libs (malli, …): sha-verified downloads into /ujima/m2 per the
    ;; committed manifest (bb pin deps) — plain HTTP, no resolver (that needs a JVM
    ;; the image never carries). Like the packages above, a manifest change ships
    ;; only after the vendor cache is rebuilt.
    (deps/install! {:project project})))
