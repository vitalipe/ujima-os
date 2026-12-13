# UjimaOS

UjimaOS is a local-first operating environment for shared public computers.

It is designed for places like classrooms, libraries, community centers, labs, shelters, and offline-first learning spaces where computers are used by many people and maintained by only a few technical users.

UjimaOS is built around a peer-to-peer model. Each machine can run the local Ujima service, discover nearby Ujima machines on the same network, and participate in a local “Ujima Circle” without requiring a central cloud server.

The goal is to make a group of shared computers feel like one manageable local system.

Core ideas:

- **Local-first operation** — devices should keep working even without internet access.
- **Peer-to-peer coordination** — machines discover and communicate with each other on the local network.
- **Zero-config networking** — nearby Ujima machines should be discoverable without manual IP setup.
- **Remote admin without a central server** — an authorized local admin can control machines through a local web interface.
- **Shared-computer management** — designed for public or semi-public computers used by many people.
- **A/B system updates** — support safer system updates with rollback-friendly image/version switching.
- **Low-maintenance deployment** — reduce the need for manual Linux administration on each machine.


This mono repo contains the code and tooling needed to build, install, and run UjimaOS.


## Layout

The split is by type of work — product source, system definition, host tooling:

- **`runtime/`** — the ujima core codebase: shared `lib/` + the `ujima/` runtime. Runs on the device as ujimad; tools and the os build link it on the host.
- **`desktop/`** — the desktop product: the shell, its programs, and the panel apps.
- **`os/`** — the system definition: `pipeline/` (the build stages, each with the static files it stages), `build/` (the machinery that runs them), `apps/` (third-party software packaged for ujima).
- **`tools/`** — the host CLI behind the `bb` tasks: pipeline orchestration, image/pack/disk work, and the dev loops — a live device over ssh, a simulated circle on the LAN.


## CLI

```
bb build rpi pack [<out.pack>] [--dev]                          build the artifact: stage -> os apply -> pack
bb build rpi disk <img|blockdev> [settings.edn] [--dev] [--wipe] the same, then provision: layout -> slot A -> seed -> activate

bb stage rpi                                          both: the package snapshot (pulled when needed), then the image
bb stage rpi image                                    stage an OS image: the pinned base + the package snapshot
bb stage rpi apt pull                                 get the package snapshot of the nearest `rpi-os-apt-*` tag behind this checkout
bb stage rpi apt publish                              put the snapshot made here on GitHub, on a new `rpi-os-apt-<n>` tag at this commit (which must be pushed)
bb stage rpi apt build [--fresh]                      extend the snapshot with what the scripts now install (a whole dev build); --fresh: a new one from today's archives

bb os apply <img> [--dev]                             run the whole script chain into a staged image
bb os script <img> <name>                             run pipeline script <name> inside the image's chroot
bb os chroot <img>                                    interactive root shell inside the image

bb pack <img|blockdev> <out.pack>                     pack an OS image into a .pack
bb pack validate <pack>
bb pack split <pack> [--cap <bytes>]                  cut a pack into <pack>.01, .02 … — `cat` joins them
bb pack meta <pack> [--format human|edn|json]

bb disk autoboot empty <img|blockdev> [--wipe]                             write an empty A/B layout
bb disk autoboot from-pack <pack> <img|blockdev> [settings.edn] [--wipe]   the installer: layout -> slot A -> seed -> activate
bb disk autoboot slot <A|B> from-pack <pack> <img|blockdev> [settings.edn] install a pack into a slot
bb disk autoboot slot <A|B> from-image <img> <img|blockdev> [settings.edn] install an OS image into a slot (packs to a temp file)
bb disk autoboot slot <A|B> activate <img|blockdev>                        set the boot slot
bb disk autoboot slot <A|B> settings <img|blockdev> [<name> [<value>]]     a slot's settings: all | get | set (--scope circle|device)
bb disk info <img|blockdev>                                                slots, install metadata, boot selection

bb dev push <ip> runtime                              deploy the daemon + restart the session
bb dev push <ip> desktop                              deploy desktop/, compile its native pieces on the device, restart the session
bb dev script <ip> <name>                             run pipeline script <name> live on the device
bb dev vnc <ip>                                       interactive VNC mirror of the device's display
bb dev reboot <ip>                                    reboot and return once a new boot answers
bb dev state <ip> [<path>]                            the device's own machine tree, one fact per line
bb dev wait <ip> <path> <value> [--timeout 120]       until a fact `state` prints holds that value

bb screen shot <ip> [--now] [--timeout 10]            one-frame PNG of the device's display, once it is still
bb screen click <ip> <x> <y>                          synthetic input on the device
bb screen type <ip> <text>
bb screen key <ip> <chord>
bb screen record <ip> [--out <dir>] <command>...      record the display while timed inputs play: a video and a report
bb screen compare <dir> <dir> <x,y,w,h>               two recordings of the same commands, input by input, inside one box
bb screen frames <dir> [<dir>] <from>-<to> <x,y,w,h>  consecutive frames of a recording as one picture; two recordings side by side

bb circle sim up --range <a.b.c.x-y>                  fake a circle of machines on real LAN addresses (needs root)
bb circle sim down                                    stop the sim and release its addresses
bb circle console up <self-ip>                        the Console panels on :1338, sweeping that machine's subnet

bb loopback attach <img> [--readonly]                 loop-device utility
bb loopback detach <img|loopdev>
bb loopback list

bb pin <schema|deps|initramfs>                        pull world-truth into the repo as a committed pin

bb repl                                               dev REPL
bb kondo lint                                         clj-kondo over the code; rules in .clj-kondo/
bb kondo refs <ns/name>                               where a var is used: file:line and the calling function
bb test:unit                                          unit tests
bb test:integration <test|all>                        integration suite (loopback, needs root)
```

The same OS script runs in the build chroot (`bb os script x.img desktop`) and on a
live device (`bb dev script <ip> desktop`).


## Building

The target hardware is the Raspberry Pi 5 (including the Pi 500).

Host requirements: Linux, [babashka](https://babashka.org), root for
loopback/chroot work, `binfmt_misc` with qemu-aarch64 registered (e.g.
`apt install qemu-user-static`), `zstd`, and ~25 GB free disk. The dev loop
additionally wants `sshpass` and `rsync`.

```
sudo bb build rpi pack          # release artifact
sudo bb build rpi pack --dev    # dev artifact (`bb dev` and `bb screen` commands require it)
```

Dev images are wide open by design — ssh with the default `ujima/ujima` login and
the VNC/input relay baked in. release images ship none of it.

Every build installs its apt packages from the package snapshot,
`out/cache/rpi/packages-snapshot.tar`: the apt lists and every package file. A snapshot is
published on a git tag `rpi-os-apt-<n>`, put on the commit that changed the packages; a
build pulls the one of the nearest such tag behind the checkout. A snapshot made or
extended on this machine is never replaced by a build; with neither, a build stops. A build
never reads the apt archives; `bb stage rpi apt build` is the only command that does. It runs
a dev build that may download: plain, it keeps the snapshot's lists and adds only the files
the scripts now need beyond it; with `--fresh` it reads new lists, so every package moves.

The first build fetches the pinned raspios base once and bakes the packages into it (the
install stage), cached in `out/cache/` under a name made of the snapshot's lists and what
the install stage reads, so a changed recipe makes a new base. **no command ever deletes
an old one.** Every later build starts from the cache:
copy → content scripts in the chroot → pack.

Outputs land in `out/` as `ujima-<branch>-<commit>[-dirty][-dev].*`:

```
….img         the OS image (2 partitions — what the chroot scripts mutate)
….pack        the shipping/install artifact (raw partitions + metadata, zstd)
```

`build rpi disk` runs that same pipeline and then provisions the target: A/B
layout, the freshly built image installed into slot A, slot A activated. The
target is an SD card (≥ 32 GB; the storage partition fills whatever the card
offers) or a loopback .img for dev:

```
sudo bb build rpi disk /dev/mmcblk0 --wipe    # a bootable card, one command
sudo bb build rpi disk out/u-disk.img         # the same onto a sparse 28 GiB disk image
sudo bb disk autoboot from-pack out/ujima-….pack /dev/mmcblk0 --wipe   # skip the build, use an existing pack
```

The granular verbs compose to the same result when you need only part of the
pipeline.

### Build an OS image

```
sudo bb stage rpi                              # snapshot (pulled when needed) + base (cached) -> out/ujima-<branch>-<sha>.img
sudo bb os apply out/ujima-….img --dev         # the script chain; or one at a time: bb os script <img> base
```

The image boots on its own — `dd` it to a card for a system with no A/B and no
settings/storage partitions, so those paths land in the overlay's tmpfs and reset
every boot.

### Create an empty disk

```
sudo bb disk autoboot empty out/u-disk.img   # or a real device: /dev/mmcblk0 (--wipe if used)
```

An empty A/B harness: control, boot A/B, root A/B, settings A/B, logs, storage.

### Apply to a slot

```
sudo bb pack out/ujima-….img out/u.pack                  # the distributable
sudo bb disk autoboot slot A from-pack out/u.pack out/u-disk.img
sudo bb disk autoboot slot A activate out/u-disk.img
sudo bb disk info out/u-disk.img                           # what's in each slot
```

### Read and set a slot's settings

```
sudo bb disk autoboot slot A settings /dev/mmcblk0                                           # everything somebody set
sudo bb disk autoboot slot A settings /dev/mmcblk0 network/wifi/essid                        # one setting
sudo bb disk autoboot slot A settings /dev/mmcblk0 network/wifi/psk '"12345678"' --scope device
sudo bb disk autoboot slot A settings /dev/mmcblk0 network/wifi/essid "My Wifi" --scope device
```

The slot's own runtime reads and validates, so this works on any slot from v0.5.0 on; the host
needs `qemu-user-static`. A read shows each setting's value, the scope it comes from and what
each scope holds; a setting nobody set has no value to show, only "the default applies".
Secrets print in clear. A value is text unless all of it reads as EDN (`:off`, `true`, `42`),
so quote text made of digits.

Install re-points only `root=` in the pack's cmdline; everything else on that line
is the image's. `bb disk slot A from-image <img> <disk>` skips the pack — **dev
only**, shipped installs go through a pack.

For the live iteration loop against a running dev device, `bb dev push <ip> runtime`
deploys the runtime and restarts the session, and `bb dev push <ip> desktop` does the
same for the desktop: it runs the desktop script, which compiles the shell, the Files
app and the chooser on the device with the toolchain a dev image keeps.
`bb dev script <ip> <name>` runs any OS script in place. Live deploys **never install
packages**, so anything that needs a new package is an image rebuild (the failure mode
is a quiet "won't open": the spawn throws on the missing binary).


## Disk layout

**The A/B harness** — the card layout, owned by the installer: a control partition,
boot + root + settings **slot triples**, and two partitions that belong to no
slot — **logs** and **storage**. An update installs a pack into the inactive slot
and activates it; the Pi's tryboot mechanism falls back to the previous slot if the
new one fails to boot. Each install writes that slot's fstab, so a slot always
mounts its own boot partition and its OWN settings partition at `/ujima/settings` —
mounting the slot's settings partition IS slot selection. Per-slot settings keep the
fault domains honest: settings is a required mount (a corrupt one halts boot), and
splitting it means it halts only its slot — the fallback slot boots on its own copy.
Logs are deliberately shared, so when a slot dies its journal stays readable from
the other one.

The autoboot disk — the layout `bb disk autoboot` writes and requires:
```
p1   control     64 MiB  fat32  UJCTL    autoboot.txt (boot slot selection, tryboot) + system-disk-id
p2   boot A     512 MiB  fat32           slot A kernel + firmware
p3   boot B     512 MiB  fat32           slot B kernel + firmware
p4   extended                            container for the logical partitions
p5   root A      10 GiB  ext4            slot A rootfs
p6   root B      10 GiB  ext4            slot B rootfs
p7   settings A 512 MiB  ext4   UJCFG-A  slot A settings              (persists)
p8   settings B 512 MiB  ext4   UJCFG-B  slot B settings              (persists)
p9   logs         1 GiB  ext4   UJLOG    the journal, shared          (persists)
p10  storage      rest   ext4   UJSTORE  files, extra apps            (persists)
```

The MBR disk id is fixed (`00c0ffee`), so every partition has a stable
`PARTUUID=00c0ffee-0N`; fstab and the kernel's `root=` address partitions by it,
never by device path.

**UjimaOS** — inside a slot, the root filesystem is **read-only** under a tmpfs
overlay: everything written to `/` resets on reboot. What persists — across reboots
*and* A/B updates — lives on the harness's persistent partitions: settings, logs,
and storage. On a running device:

```
/ujima/runtime     the deployed core (runtime/)
/ujima/m2          the bb libraries it runs on
/ujima/desktop     the desktop layer (desktop/, mirrored)
/ujima/apps        the app catalog scan root
/ujima/image.edn   the build stamp (version, base)  (per-slot)
/ujima/install.edn the install record (manifest)    (per-slot)
/ujima/settings    the slot's settings partition    (persists)
/ujima/logs        the journal, shared across slots (persists)
/ujima/storage     shared storage — files, apps     (persists)
/ujima/run         ephemeral runtime state          (resets)
/ujima/dev         the dev kit                      (dev images only)
```


## Development

### A running device

A `--dev` image ships the dev kit, so a device on the network can be watched and
driven from here without reflashing it: mirror its screen, pull a single frame,
send synthetic input, or deploy the daemon and restart its session in place.

```
bb dev vnc <ip>                               # interactive VNC mirror of the screen
bb screen shot <ip>                           # one frame -> tmp/screen/ujima-screen.png, once the screen is still
bb screen click <ip> 640 400                  # synthetic input on :0
bb screen record <ip> wait 0.3  mouse-move 731,463 0.2  wait 1    # glide onto a tile, recorded -> tmp/screen/recording/
bb screen compare tmp/before tmp/after 261,175,583,322   # what the same inputs did differently there; exits 1 if anything
bb screen frames tmp/before tmp/after 0.8-1.1 660,709,364,50   # those 0.3 s frame by frame, both recordings -> tmp/screen/frames.png
bb dev push <ip> runtime                       # deploy the daemon, restart the session
bb dev push <ip> desktop                       # deploy the desktop (shell, Files, apps); back when a new shell is up
bb dev reboot <ip>                            # reboot, back when a NEW boot answers
bb dev state <ip>                             # what the device says about itself (HTTP, no ssh)
bb dev wait <ip> desktop/running/id files     # until a fact `state` prints holds that value
```

### Circle

Two terminals give you a circle sim and a Console driving it. The sim claims real addresses on
the LAN and answers on them exactly as a machine does, so the Console finds them by
sweeping — its argument is the machine it administers, and that machine's subnet is
the one swept, so pointing it at a real device instead makes the fakes that device's
circle. Both default `--token` to the baked circle key, and the sim needs root to
claim addresses; ctrl-c releases them, as does `bb circle sim down` from anywhere.

```
bb circle sim up --range 192.168.1.200-229    # 30 fake machines
bb circle console up 192.168.1.200            # the panels on :1338, sweeping that /24
```

### Pins

World-truth the build cannot resolve for itself is committed as a pin, and the
consumer verifies it. `deps` is re-pinned when the bb dependency set changes — a
library added or bumped; `schema` and `initramfs` only when the base image does,
capturing its tz/xkb catalogs and its kernel-matched initramfs. Two have to come
from somewhere other than this host — schema from a mounted image rootfs,
initramfs from a dev Pi with its overlay off.

```
bb pin deps                                   # deps.edn -> os/build/deps-pin.edn
bb pin schema <rootfs>                        # tz/xkb catalogs from a mounted image rootfs
bb pin initramfs <ip>                         # on a dev Pi, overlay off first
```
