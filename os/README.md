# os/

The system definition — how a machine is assembled around the product.

- `pipeline/<name>/` — the build scripts: each a `script.clj` plus the static device files
  it stages, grouped per concern.
- `build/` — the machinery the scripts call, plus vendored bb + qemu under `vendor/`.
- `apps/<id>/` — third-party software packaged for ujima: `app.edn` (runtime spec,
  ships to the device) + `install.edn` (build recipe, doesn't) + `rootfs/` first-run
  defaults. Adding an app = one dir.

## How a script runs

A script never runs on the host. The build loop-mounts the image, mounts its boot partition
at `/boot/firmware` (where a running device has it), binds `/dev`, `/proc`, `/sys` and this
repo read-only at `/ujima-src`, then chroots and runs `pipeline.<name>.script/run!` with the
vendored aarch64 babashka under qemu, in place from that bind. `project` in a script is the
bind's path.

```
bb os script <img> <name>      one script, in the image's chroot
bb dev script <ip> <name>      the same script on a running device
```

Because a script sees the same paths either way, `runtime` and `desktop` are also the live
deploy paths (`bb dev push <ip> runtime|desktop`).

## The pipeline

```
stage: the base, made once per snapshot and recipe set, cached in out/cache/

  Raspberry Pi OS image ─┐
                         ├─▶ [ aptmask ] ─▶ [ install ] ─▶ cached base
  package snapshot ──────┘   apt reads      system packages,
                             only the       built-in apps,
                             snapshot       bb

os apply: every build, on a copy of the cached base

  copy of the base, snapshot unpacked, aptmask again
      │
      ▼
  [ boot ] ─▶ [ base ] ─▶ [ runtime ] ─▶ [ desktop ] ─▶ [ ujimaify ] ─┬─▶ [ aptdone ] ─▶ [ cleanup ]   release
  cmdline,    login user, ujimad,        desktop tree,  session       │   mask off,      lists, logs,
  initramfs,  autologin,  ujimactl       native parts   services      │   package files  machine
  splash      hostname                   compiled                     │   deleted        identity
                                                                      │
                                                                      └─▶ [ dev ] ─▶ [ aptdone ]       --dev
                                                                          ssh, VNC,
                                                                          build tools
```

`bb stage rpi` makes the first half, `bb os apply <img> [--dev]` runs the second, and
`bb build rpi pack` is both, then the pack.

### Stage: the cached base

1. Download the pinned Raspberry Pi OS image (URL + sha256 in `tools/src/tools/cmd/stage.clj`).
2. Grow its root to 10G. That is the A/B root slot's size, so it is also the cap.
3. Unpack the package snapshot into it and run `aptmask`.
4. Run `install`: every apt package, each app's `install.edn` (apt names, fetched payloads,
   pinned `.deb`s), the runtime's babashka and its pinned libraries.

The result is cached as `out/cache/<vendor-image>-<key>.img`. The key hashes the vendor
image's checksum, the snapshot's lists and what `install` reads (its script, the app recipes,
`build/deps-pin.edn`, the vendored bb), so a changed recipe or snapshot makes a new base. No
command deletes an old one. Making a base installs about 650 packages under emulation,
roughly half an hour.

### Apply: the script chain

Every build copies the base to `out/ujima-<branch>-<commit>[-dirty].img`, unpacks the
snapshot and runs `aptmask` again (so the copy has the current ones even when the base is
older), writes the image's identity to `/ujima/image.edn`, then runs:

| Script | What it does |
|---|---|
| `boot` | The boot partition: the overlayroot kernel command line, the prebuilt initramfs for the image's kernel, the splash. First, because a missing initramfs for that kernel fails in seconds. |
| `base` | Stock Raspberry Pi OS becomes the ujima base: no first-boot machinery, no cloud-init, the login user with console autologin. |
| `runtime` | The `runtime/` tree and its config into `/ujima/runtime`, plus `ujimad` and `ujimactl`. |
| `desktop` | The `desktop/` tree, theme, fonts. Compiles the Files app, the shell and the GTK chooser module in the chroot: installs their build tools, builds, purges the tools again. |
| `ujimaify` | The boot services that start the session, the persistent journal, the `/ujima` layout; stamps the build. |
| `aptdone` | The last apt step of every build: lifts the mask and deletes the downloaded package files. |
| `cleanup` | Release only. Deletes the apt lists, empties the logs, blanks the machine id and ssh host keys so each card gets its own on first boot. |
| `dev` | Dev only, before `aptdone`. ssh, the VNC and input relay, the dev kit in `/ujima/dev`, and the build tools again, so a dev device can compile the desktop itself. Keeps the apt lists. |

The chain takes roughly a quarter of an hour. apt installs happen in three scripts only:
`install`, `desktop` and `dev`.

## Packages

Every build installs its apt packages from the package snapshot,
`out/cache/rpi/packages-snapshot.tar`: the apt lists and every package file. While a build
runs, `apt-get` is masked inside the image: `update` and `clean` are refused, and an install
that needs a file the snapshot lacks stops and names the file. A build never reads the apt
archives, so the same commit gives the same packages on any machine and any day.

```
bb stage rpi apt pull              the snapshot of the nearest `rpi-os-apt-*` tag behind this checkout
bb stage rpi apt build             a dev build that may download: adds what the scripts now install beyond the snapshot
bb stage rpi apt build --fresh     the same with new lists from the archives: every package moves
bb stage rpi apt publish           the snapshot made here onto GitHub, on a new tag at this (pushed) commit
```

A snapshot is published as `packages-snapshot.tar` on a git tag `rpi-os-apt-<n>`, put on the
commit that changed the packages. Nothing about it lives in the repo's files: the tag is the
link between a commit and its snapshot. `bb stage rpi` pulls the one of the nearest such tag
behind the checkout; a snapshot made or extended on this machine is never replaced by a
build, and with neither a build stops.

`apt build` is a whole dev build, because a snapshot is whatever the scripts download. It
runs `aptopen` (downloads allowed) in `aptmask`'s place, or with `--fresh` `aptfresh` (new
lists), and saves the snapshot just before `aptdone`. It leaves the dev image it was
recorded from.

To add a package:

1. Edit the recipe: `apps/<id>/install.edn`, or the script that installs it.
2. `sudo bb stage rpi apt build`, then try the dev image it leaves.
3. Commit and push.
4. `bb stage rpi apt publish`.

Until step 4, a build of that commit on another machine stops at the install and names the
missing file. If the archives have dropped a file the snapshot's lists name, step 2 fails
and only `--fresh` goes forward.
