# Changelog

All notable changes to Ujima, newest first.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).
A release's version is its **git tag** (`vX.Y.Z`) — tags are the only source of
version truth; branch names and build labels may disagree.

## [Unreleased]

### Changed

- The launcher names the app under the pointer in place of the machine name, and once the
  pointer rests on it shows up to three pictures of it in turn. Every app in the grid but Web
  ships with pictures; an app declares them in app.edn as `:previews`, files in its dir.
  A dock tile under the pointer no longer changes the launcher's header.

### Fixed

- Reading what each slot holds no longer writes to the slots. An open "New version" or Update
  page did that once a minute, and could break an update installed from outside the Console.
- An image is built with the same apt package versions every time, not the ones the archives
  hold that day. Images built since 11 December had a newer Mesa on which Godot did not start.
- The progress of an install no longer jumps to the end of a stage when a step inside that
  stage finishes.
- A failed install shows the reason of the step that failed. The Console showed "Child task
  failed" followed by a dump of the error.
- A Console action sent to several computers reports each of them when sending to one fails.
  The others stayed "pending" forever.

## [0.6.1] - 2026-12-03

The pack, the file an update is installed from, changes format, and an install now checks
what it wrote. Machines on 0.6.0 or earlier cannot read the new format.

### Changed

- The pack format: a head with the manifest, then each image compressed in slices. An install
  checks each slice against its checksum as it writes it. Packs made by 0.6.0 or earlier are
  refused, and those versions refuse the new ones.
- An install reads each partition back after writing it and fails if it does not hold what was
  written.
- A pack is about 3 GB, was 4.5 GB: it no longer carries the free blocks of its images.

### Fixed

- Installing an update reads the pack once, not three times.

## [0.6.0] - 2026-11-28

Sharing files across the circle: a folder is shared from Files, the folders nearby
computers share open as places, and an item can be taken from one place and put down
in another. Underneath: machines find each other by a signed heartbeat, the bars and
the lock join the launcher in one native shell, apps run under memory caps with
compressed swap behind them, and boot shows an animation.

### Added

- A folder in This Computer, a stick or Temporary can be shared with the circle, read-only or
  writable, under its own name, for the session; served over SMB, away while its stick is out.
- The shares of nearby computers are places too: one opens on request, and is gone when its
  computer leaves the network.
- Files lists them on a Nearby tab, a card per computer, all one size (up to three folders, or
  two and a count of the rest): a row opens that folder, the card opens the computer's full
  list, and Back from a folder returns to whichever it was opened from.
- A nearby folder slow to open holds the window, with Cancel; folders that can't be opened are
  reported once per computer, with Try again. A view-only share opens with New folder, Rename
  and Delete off.
- Files shares a folder from its Share button and lists this computer's shares on a Shared from
  here tab; a shared folder that is renamed or moved stays shared, and a deleted one stops.
- Files: an item can be taken and put down in another folder or place, as a copy or a move; one
  taken from a place that can't be changed (a view-only share, a read-only stick) is offered as
  a copy only.
- Files: a copy or move that takes more than a second shows a bar on every screen with Cancel;
  it is written under a hidden name until it is whole, and closing Files in the middle of one
  asks first.
- Files: a right-click menu on an item and on the folder offers the toolbar's actions.
- Every mounted place has one fixed path by its id, `/ujima/run/places/<kind>/<id>`, for as long
  as it is mounted.
- The launcher names the app under the pointer and shows its one-line description under the machine
  name, for launcher and dock tiles alike; an app declares it in app.edn as `:description`.
- A boot animation: from early boot the UjimaOS mark builds itself, then a glint orbits its ring
  until the desktop is ready and the mark fades into it. Shutdown and reboot show the mark too.
- Compressed swap in RAM, half the machine's RAM in size (zram, lz4): under memory pressure idle
  app memory is compressed instead of program code being evicted and re-read from the card.
- Each app runs under a memory cap, half of RAM plus a quarter in swap: an app that outgrows it is
  closed on its own, the desktop and the other apps are untouched. A browser-based app (Web,
  TurboWarp) is capped and closed whole, with the process the browser keeps outside its scope.
- When the machine starts thrashing, the app holding the most memory is closed, the one on screen
  spared unless it is alone, and a second app only if the first kill did not help. The kernel's
  own killer never acts on a gradual pile-up.
- The desktop itself (X, i3, ujimad, the shell, the file-dialog portal) keeps its memory under
  pressure: apps are pushed into swap, the desktop stays responsive.

### Changed

- Files: New folder, Rename and Delete no longer hold the window while they run; one that
  takes more than a second says so in its dialog.
- Machines find each other by a signed heartbeat each broadcasts every two seconds: a machine that
  joins is on every other's roster within seconds, one that goes quiet reads off within seven, and
  the Console reads its own machine's roster. A machine can be removed from the roster; it
  returns when heard again.
- The machine query answers each node from a half-second cache, so a room of consoles polling
  one machine costs it one render per node, not one per request; the clock it serves stays live.
- The launcher, top bar, dock and lock screen are one Qt user service, `ujima-shell`: back within
  a second of a crash, restarted when hung, and a crash no longer ends the session.
- The bars are i3 docks: a fullscreen app covers them, and solo and lock hand their space over.
- The file-dialog portal is restarted when it hangs, not only when it exits.
- A new desktop background.
- Boot shows no kernel or service text; Esc during boot still shows it.
- The kernel's memory cgroup controller and pressure-stall accounting are on (the Pi firmware
  default leaves both off).
- Under machine-wide memory pressure the kernel's OOM killer takes an app, never the session:
  X, i3, ujimad, the shell and the portal are shielded.
- ujimad holds about 50 MB less memory, and 90 MB less at startup: its heap is capped instead of
  growing with the machine's RAM.
- TurboWarp is 1.17.1, and no longer checks for or offers updates.

### Fixed

- Files: a stick mounted read-only (NTFS) opens as view only, with New folder, Rename and Delete
  off; before, they were offered and failed.
- The Save dialog does not save onto a stick mounted read-only (NTFS): Save is off there and the
  dialog says why; before, the app was handed a path it could not write.
- Files: saving a name that already exists shows the error instead of closing the dialog.
- Files: a click outside a dialog only closes it, instead of also pressing what is under it.
- Files: a file or folder name with markup in it (`<h1>…`) is shown as written, not drawn as
  formatted text.
- Files: a long name with no spaces in it stays inside dialogs, messages and the name field
  instead of running out of them; a dialog cuts a name over 64 characters in the middle.
- The Open/Save dialog cuts a long name in its trail, name field and "replace it?" question
  instead of letting it run out of them.
- Write, Calc and Impress show a white page with black text; under the desktop's dark theme the
  page was dark grey.
- A web app (Excalidraw, the Console, the trial-boot page) no longer downloads Chromium's
  components into its profile: a closed one keeps about 10 MB of RAM instead of about 130 MB.
- A session rebuilt after ujimad crashes gets a working file-dialog portal, instead of one
  restarting every 2 s behind the previous session's.

### Removed

- The Console's Rescan and its subnet sweep are gone, and with them the machine's mDNS advert
  and `avahi-utils`: the heartbeat is the one way machines find each other.
- eww: its bars and lock are the shell's now; its binary and `libdbusmenu-gtk3-4` leave the image.
- xdotool leaves release images; dev images keep it for the desktop relay.

## [0.5.2] - 2026-09-17

Updating from a stick: the Console installs a pack from a labeled drive into the
other slot, and the machine try-boots it behind a keep-or-go-back screen.

### Added

- The Console's Update page installs a pack registered on a stick (`ujima/install.json`)
  into the other slot, or reverts to it, with live progress and an optional no-trial restart.
- A trial boot opens the New version app first, to keep the new version or go back.
- The machine API lists each place's root and token types (`query/machine/places`).
- `ujimactl upgrade activate` switches slots with no trial; `upgrade install --events`
  streams progress as EDN.

### Fixed

- The lock screen no longer flashes over the first app opened in a session.
- Godot closes on the first ask, instead of needing a second close to force it.
- Reading a pack's manifest no longer scans the whole pack (~50 s on a Pi).

## [0.5.0] - 2026-09-13

Files and places: a USB drive becomes a place the moment it is plugged in, the
Files app is a native window over those places, home is the Places screen, and
every toolkit's file dialog opens on ujima's own picker or that screen.
Underneath: a machine upgrades itself into its other slot through `ujimactl`,
each slot carries its own settings, machines announce themselves to the
Console, and the launcher and lock screen leave the browser engine behind.

### Added

- A USB drive mounts read-write when plugged in — vfat, exFAT and ext4, checked
  and repaired first when dirty; NTFS and everything else mounts read-only.
- A drive labeled `UJIMAOS1` is an ujima drive: people's files live in its
  `files/` folder with ujima's cargo beside them; any other drive browses whole,
  and only labeled ujima drives are ever read for tokens.
- The desktop serves a places stream: the machine's own storage, the Temporary
  scratch place, and every mounted drive with the tokens it carries (circle
  admin, a registered pack). A machine partition that failed to mount is
  reported as such instead of pretending all is well.
- The Files app is a native window of ujima's own (was pcmanfm): a Places home —
  Temporary first, then This Computer and each drive, its card wearing the
  drive's label and its tokens as chips — and a folder grid with new folder,
  rename and delete.
- Opening a file from Files launches the app that owns its type: Web views
  images, video, audio, PDF, markdown, text and saved pages; ONLYOFFICE takes
  documents and csv; Geany code; Thonny Python; GIMP its own xcf; TurboWarp
  Scratch projects. Only a file on a mounted place opens — nothing else on the
  disk.
- The user's home is the Places screen: one entry per place, named as its card
  (Temporary, This Computer, USB Stick — numbered only when more than one is
  plugged in), kept in step as drives come and go. Every GTK file dialog opens
  there, with the crumb trail collapsed behind home.
- Chromium, Electron, Qt and Godot file dialogs open the ujima file picker over
  the asking app — the Files app in pick mode: a rail of places led by
  Temporary, open with a type filter, save with a replace check, folder picking.
  It fills the band between the bars and the app stays visible behind it;
  Godot's dialogs start in its project, shown as a place of its own.
- `ujimactl` — the runtime's one-shot CLI on every machine: settings export and
  seed, and the upgrade verbs (info, install, migrate, boot, commit).
- A machine upgrades itself through it: a pack installs into the inactive slot,
  its settings are carried across (what the new version does not accept is
  named, never silently dropped), the slot try-boots and is committed once the
  machine is back — one that never boots is never committed. `bb dev upgrade
  <ip> <pack>` and `bb dev boot <ip>` drive it from a host over ssh.
- Installing a pack streams real progress — validate, boot image, root image,
  verify, record — instead of going dark for the whole write.
- Every control in the bar names itself on hover — the apps, the close button, the
  keyboard layout, the speaker, and the date behind the clock.
- The keyboard layout opens on hover to show the other installed layouts, each one a
  direct pick rather than something to cycle to; the row closes as soon as you pick.

### Changed

- A stick's ujima cargo lives in one visible `ujima/` folder: the circle admin
  token is `ujima/circle.json` (was `.ujima-admin-token` at the root, which no
  longer counts), and `ujima/install.json` registers a pack by path.
- The session place lives at `~/Temporary` (was `~/files`).
- GTK file dialogs lose their left panel: no Recent, Trash, Other Locations or
  bookmarks — the crumb trail and the folder view remain. Apps' default folder
  is Temporary (documents, downloads, pictures; Inkscape and Geany first runs).
- The launcher is a native window drawn the way the Files app is, not a web page in
  an embedded browser: the same home screen, at a fraction of the memory, and the
  browser engine that carried it leaves the image.
- Locking no longer starts a program of its own: the lock screen is part of the desktop
  shell, comes up at once over the wallpaper, and leaves what was open untouched behind it.
- A dialog is a card over its app: rounded, lifted by a soft shadow, the app dimmed
  behind it while it has the focus — in every toolkit, with room inside GTK ones.
  Page-sized dialogs (file choosers) stay flat; menus get a lighter lift.
- The disk carries each slot's settings on that slot's own partition and the journal on
  a partition of its own: a corrupt settings filesystem now halts only its slot instead
  of both, a failed slot's logs stay readable from the one that boots, and user files
  filling the disk can no longer squeeze the journal out. Settings and logs stop on the
  first filesystem error rather than writing on; the machine id moved to the control
  partition. Disks installed with the old layout must be re-installed.
- The runtime lives at `/ujima/runtime` (was `/ujima/ujimad`): ujimad, `ujimactl`
  and the Console app run from it; the daemon keeps its name and
  `/usr/local/bin/ujimad`.
- The machine API's liveness node is `query/machine/health` (was `monitor`):
  uptime and warning messages.
- The Console finds machines two ways: one that announces itself on the network appears
  in about a second, and the subnet sweep still runs behind it — so a class fills in
  promptly even where an access point throttles the sweep.
- The Console rescans the circle each time its home screen opens, so a machine that was
  still coming up during the first sweep appears on its own instead of waiting for Rescan.
- ONLYOFFICE opens in a ujima theme — the desktop's charcoal and the office category
  colour around a light document editor.
- ONLYOFFICE draws no window buttons of its own — a document closes from ujima's bar,
  like every other app.
- The Web app's browser frame and tab strip follow the desktop's charcoal instead of
  Chromium's own grey.
- Volume lives in the bar itself: hovering the speaker slides a slider out beside it,
  and either the speaker or the number mutes. The separate volume panel is gone.
- Moving the volume unmutes when you let go of the slider, so a machine you muted stays
  silent while you set the level.
- The close button in the top pane is a red ✕ you can see, not a faint grey mark.
- The speaker icon shows roughly how loud the machine is, and the layout code sits
  beside a keyboard icon instead of standing alone.
- The bar's text is a step larger.
- The bar shows the keyboard layouts as a fixed cycle with the current one last, so
  the leftmost is always the one super+space switches to next.
- Anything an activity has pinned wears a padlock in the bar and cannot be changed there,
  sound and the keyboard layout alike: the volume track greys out, the layout picker will
  not open, and when sound is pinned off the volume panel stays shut too.

### Fixed

- A machine answers to its own name on the network. Every machine used to announce
  itself as `ujimaos`, so two of them on one network fought over the name and which one
  you reached depended on boot order; each now announces `ujima-<serial>` from the moment
  it starts.
- A settings write is forced to disk before it is renamed into place: a power cut
  mid-write leaves the old settings or the new, never a torn file.

### Removed

- The "Home" → "Temporary" relabel of the GTK dialog sidebar — the sidebar is gone.
- The Wikipedia and Kolibri tiles — a link to a site is a per-site thing, not
  something the image ships for everyone.

## [0.4.0] - 2026-08-25

Fleet control: a USB admin token opens the Console — the Circle app runs every
machine in the circle, the Setup app configures one — over subnet discovery and
an HMAC-signed device API. Underneath: one `/ujima` root, a persistent machine
identity, and a clock that never runs backwards.

### Added

- Ujima Circle App: a fleet control panel for teachers — every machine in the
  circle, what each one is running, and sound, apps and power over a selection.
- Ujima Setup App: per-machine setup over the same circle — name, clock
  (timezone + wall time), keyboard layouts and sound output, plus a machine's
  identity, address, uptime, storage and warnings.
- A usb stick carrying an admin token opens the Console: removable partitions
  are mounted read-only under `/ujima/run/storage/<uuid>` and scanned for it,
  and the token has to be this machine's own circle key or the stick is
  ignored. The Console pins beside Files in the dock while the token is in —
  closing its window leaves the icon, a tap reopens it — and pulling the stick
  closes the Console after a few seconds.
- The Console finds its circle by sweeping the local subnet, and keeps sweeping
  every 45 seconds while open, so a machine that boots later just appears: one
  that answers and holds the same admin token joins the list, one that stops
  answering stays on it marked off. Rescan always answers with a sweep that
  started no earlier than the press; machines that belong to another circle are
  counted, never listed.
- Lock the screen from the Circle app: a machine shows a full-screen Locked
  page (no switching, no closing) until a teacher unlocks it or the circle
  token releases it; unlocking returns to whatever was open, and a locked
  machine refuses the hold verbs — only unlocking leaves a lock.
- Hold a machine to one app filling the screen — no switching, closing or
  keyboard chords, automatic relaunch if it exits, the app's own dialogs
  (Open/Save) still usable. `desktop/focus` takes it (with no app named,
  whatever that machine has open right now), `desktop/release` or inserting
  the circle token lets go. The Circle app holds a class from one panel —
  Focus, Release and Close (closing a held app releases the hold first) —
  with held machines showing which app they are held in.
- Every machine mints a persistent identity at first boot: a generated system
  id on the settings partition, surviving A/B installs and board swaps; the
  machine API reports it as `id` (null until a first boot stamps it).
- The machine API reports the deployed version: `query/machine/image` answers
  the stamp written at build/deploy (git tag, plus commit id past a tag,
  `-dirty` for uncommitted trees); images from before the stamp answer null.
- The clock never boots backwards: a heartbeat records witnessed time on the
  settings partition and boot lifts a lagging clock to it — wall time stays
  monotonic across power loss on battery-less boards.
- `hwclock` ships (`util-linux-extra`): a set clock persists to the Pi's RTC,
  surviving reboots while the board has power.
- The device API on :1337 can answer in edn: `?format=edn` on any data route
  (JSON stays the default; files and streams are unaffected).
- Wifi is a setting: `[:network :wifi :essid]` (default `ujima-default-circle`)
  + `:psk` (nil = open network) name the network to join and `:mode` (`:peer` |
  `:off`) drives the radio — circle-wide, with a per-device override; seeded at
  install like any setting, re-asserted at every boot.
- A wired link with no DHCP answer falls back to a zeroconf (169.254/16)
  address, so a circle on a bare switch stays addressable.
- The OS image boots as-is — `dd` it to a card for a system without A/B, where
  settings and storage are not persistent.
- The image bakes ujima's bb libraries into `/ujima/m2` (pinned, sha-verified
  at build); like packages, they never change on a live deploy.
- Desktop windows fade in on open and out on close (~130ms), as do the shell's
  popovers and the bars hiding for a fullscreen app.

### Changed

- Everything on-device lives under one root — `/ujima`: code at
  `/ujima/ujimad`, desktop at `/ujima/desktop`, apps at `/ujima/apps` (was
  `/opt/ujima`); the desktop helpers and `/usr/games` ride the session `PATH`.
- The storage partition mounts directly at `/ujima/storage` (was
  `/mnt/storage`): the Files area is `/ujima/storage/files`, extra apps
  `/ujima/storage/apps`.
- An installed system records itself in two files at the slot root — the build
  stamp `/ujima/image.edn` (version, base image) and the install record
  `/ujima/install.edn` (the pack's manifest, installed-at, slot); was
  `metadata.edn` + `install.edn`.
- The in-session daemon is `/usr/local/bin/ujimad` (was `ujima-agent`).
- The USB admin token is the file `.ujima-admin-token` (was
  `.ujima-control-token`).
- The device API on :1337 has one shape: reads under `/api/query/`, writes
  under `/api/commands/`. The old per-subject paths are gone.
- The desktop's own surface — its streams, verbs, app catalog and files — now
  answers on `127.0.0.1:1336` under `/ujima-desktop/`, and is no longer
  reachable from the LAN; `:1337` serves `/api` only. Per-app icons moved from
  `GET /app/icon/<id>` to `GET /ujima-desktop/assets/app-icon/<id>`.
- The device API answers commands and settings reads only to a signed request,
  and signs every response; machine facts under `/api/query/machine/` stay
  open.
- Setting a machine's clock can carry its timezone, so one call moves both; a
  zone the machine does not know is refused and the clock is left untouched.
- Renaming a machine changes only its display name (`system.name`, shown with
  the serial's last 4 digits); the OS hostname is fixed at
  `ujima-<serial-last4>` with `/etc/hosts` kept in step, so a rename can no
  longer break running apps or the machine's network name, and `sudo` no
  longer warns "unable to resolve host".
- Wifi power saving is off on every connection: dozing turned ~10ms LAN round
  trips into 40-100ms medians with seconds-scale outliers, for at most ~0.2W
  on mains-powered machines.

### Fixed

- The home screen's identity line is live: the machine's real name and serial
  tail replace a hardcoded name and a fake Online/"Room to work" status pill;
  a change landing while the home screen is hidden shows as soon as it is
  visible again.
- Stellarium starts windowed instead of taking the whole screen with no way
  out — the top bar's close button is always reachable.

## [0.3.0] - 2026-07-28

First app support: an app is a self-contained directory (`app.edn` + icon +
payload) discovered by a boot-time catalog scan.

### Added

- App kinds — `app.edn` declares `:kind` (`:exec` / `:web-app` / `:link`);
  apps launch with their app dir as cwd.
- Persistent Files — the file manager and every save/open dialog center on
  `/mnt/storage/files` (survives reboots and OS updates); home is "Temporary".
- Multi-root catalog — `/mnt/storage/apps` is scanned alongside the baked
  `/opt/ujima/apps`; an app dropped onto storage joins the launcher.
- Per-app icons — the app dir owns `icon.svg`, served at `GET /app/icon/<id>`.
- Web-app runtime scripts — `ujima-open-web-app` (one chromium kiosk wrapper
  for all web apps) and `ujima-serve-web-app` (serve a vendored SPA, open it,
  reap the server on close).
- App scopes run under no-new-privs — `sudo` can't elevate from inside an app.
- First-run app defaults — Thonny, Geany and GIMP dark (GIMP defers to the
  system Nordic theme); GIMP, Inkscape and LibreOffice first-run
  popups/infobars off.
- Keyboard chords — Alt+F4 closes (double-press force-kills), Alt+Tab /
  Alt+Shift+Tab cycle running apps, Alt+Escape goes home leaving the app
  running.

### Changed

- The catalog is built at boot by scanning per-app `app.edn` files
  (`assets/apps/<id>/` baked to `/opt/ujima/apps/<id>/`); the app id is the
  directory name; a broken app dir is skipped and logged, never killing the
  session.
- Excalidraw launches through `ujima-serve-web-app`.
- The Web browser runs in guest mode — each browsing session is ephemeral, with
  no history or cookies kept; downloads still land in Files.

### Removed

- The generated central `apps.edn` — per-app `app.edn` is the runtime truth;
  `appcatalog.clj` keeps only the install recipes.
- Excalidraw's bespoke `run.sh`.

### Fixed

- `systemctl restart ujima` tears down the whole session, wedged ujimad included,
  and the next start reclaims display `:0` — no orphaned desktop serving old code.

## [0.2.0] - 2026-07-14

The Ujima desktop shell — first tagged release: Raspberry Pi 5 image build,
read-only root, a babashka settings daemon (ujimad), an i3 + eww + WebKitGTK shell, and a
~20-app catalog.

- **Image build** — `bb tools` builds the flashable Pi image end-to-end: Debian
  trixie rootfs, staged install scripts, pinned packages, per-slot settings and
  shared storage under `/ujima`.
- **Read-only OS** — `/` locked via an overlayroot tmpfs overlay (baked
  initramfs, pinned machine-id); journald persists to storage, capped and
  priority-tagged.
- **Settings daemon (ujimad)** — desired-vs-actual converge over path-vector setting
  keys; HTTP `/api` + `/ui` on `:1337`; pure event sources (audio, USB storage)
  feeding stateless policies; reads shell out to nothing.
- **Audio** — PipeWire layer: per-class volumes, machine-wide mute, output
  switching, hotplug converge on `[:audio :active]`.
- **Keyboard** — live layout switching via setxkbmap, control-owned.
- **App layer** — passive projection over i3: workspace = app identity,
  run/switch/close verbs, systemd `--user` scopes for liveness and force-kill,
  second same-app windows cover instead of tile, dialogs float with their app,
  fullscreen apps hide the bars.
- **Shell UI** — WebKitGTK launcher plus eww top bar and dock; charcoal skin,
  lucide icons, vendored Public Sans, colour-coded categories
  (Learn / Office / Create / Web & Files), gradient background.
- **App catalog** — ~20 education/office/creative apps with install recipes
  (`:apt` / `:fetch` / `:deb`): LibreOffice Writer/Calc/Impress, ONLYOFFICE,
  GIMP 3, Godot 4 (Vulkan Mobile + bundled 2D demo), Stellarium, Marble, XaoS,
  Excalidraw (offline PWA), Chromium, Kolibri stub, and more; per-app first-run
  defaults staged from `assets/apps/<id>/rootfs`; Qt apps themed dark.
- **Cold boot** — X-auth race and hostname-converge stall fixed; power-on to
  desktop ~85s → ~20-25s.
- **Dev rig** — live `dev push` / `dev script` deploy to a dev Pi, e2e runner,
  screenshot/drive tooling.

[Unreleased]: https://github.com/vitalipe/ujima-os/compare/v0.6.1...HEAD
[0.6.1]: https://github.com/vitalipe/ujima-os/compare/v0.6.0...v0.6.1
[0.6.0]: https://github.com/vitalipe/ujima-os/compare/v0.5.2...v0.6.0
[0.5.2]: https://github.com/vitalipe/ujima-os/compare/v0.5.0...v0.5.2
[0.5.0]: https://github.com/vitalipe/ujima-os/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/vitalipe/ujima-os/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/vitalipe/ujima-os/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/vitalipe/ujima-os/releases/tag/v0.2.0
