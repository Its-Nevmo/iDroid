<p align="center">
  <img src="assets/idroid-logo.svg" alt="iDroid" width="96" height="96">
</p>

<h1 align="center">iDroid</h1>

<p align="center">
  Run unmodified iOS natively on Android, inside an ordinary app.<br>
  No flashing. No root. No CPU emulation.
</p>

<p align="center">
  <a href="https://idroid.run/">Website</a> ·
  <a href="https://github.com/tiann/iDroid/releases/latest">Download APK</a> ·
  <a href="https://youtube.com/shorts/Af5EwiU-crM">Demo Video</a> ·
  <a href="KNOWN-ISSUES.md">Known Issues</a> ·
  <a href="https://github.com/tiann/iDroid/discussions">Discussions</a>
</p>

---

iDroid runs an unmodified iOS system on Android — up to the Home Screen and apps — natively
on your phone's arm64 CPU, inside an ordinary app, without root or flashing. There is no CPU
emulation and no hypervisor: a small program, `ikernel`, stands in for Apple's XNU kernel.

> **Work in progress.** Expect rough edges and missing features. iDroid contains no Apple
> software: the app downloads the firmware directly from Apple's servers onto your device.

## Demo

<p align="center">
  <a href="https://youtube.com/shorts/Af5EwiU-crM">
    <img src="https://img.youtube.com/vi/Af5EwiU-crM/maxresdefault.jpg" alt="iOS 27.2 running on Android in an ordinary app" width="600">
  </a>
</p>

<p align="center">
  <a href="https://youtube.com/shorts/Af5EwiU-crM">Watch on YouTube Shorts: iOS 27.2 running on Android in an ordinary app</a>
  · Interactive preview at <a href="https://idroid.run/">idroid.run</a>
</p>

## What it can do

- **Ordinary app, no flashing or root.** Your Android system and data stay untouched.
  Switching away keeps iOS running in the background; force-stopping or uninstalling the app
  shuts it down cleanly.
- **Native speed.** iOS code runs directly on your phone's CPU with no instruction
  translation. After initial setup, iOS boots to the Home Screen in under a minute.
- **Hardware-accelerated graphics (up to 120 FPS).** On supported GPUs, Metal runs on your
  phone's GPU via Vulkan at up to your screen's refresh rate; otherwise iOS falls back to
  CPU rendering.
- **Full-screen touch, gestures, keys, and sound.** Displays edge-to-edge around camera
  cutouts, supports iOS edge swipes (Home, Control Center) and Android volume keys, and
  plays iOS audio through your speaker.
- **Internet access.** iOS apps share your Android device's outbound network connection,
  while internal listening services stay confined to loopback.
- **Install `.ipa` apps.** Share an `.ipa` file to iDroid or open it with *"Install in
  iOS"* to install unencrypted builds onto the Home Screen. (App Store downloads are
  encrypted and will not run.)

## How it works

Android phones and iPhones share the arm64 architecture, so iDroid replaces only the kernel:

- **`ikernel` plays XNU.** Every system call iOS makes is intercepted via `seccomp` and
  answered by `ikernel` (BSD calls, Mach IPC, IOKit, and more).
- **Real processes.** Each iOS process runs as a Linux process inside the app's sandbox,
  sharing kernel state through shared memory.
- **Metal on your GPU.** On supported GPUs, Metal is translated to Vulkan through
  [reims-vgpu](https://github.com/steelbrain/reims-vgpu) and `metal2vulkan`, with CPU
  rendering as fallback.
- **Hardware described, not emulated.** The display, touch, volume keys, speaker, and motion
  sensors (accelerometer, gyroscope, magnetometer, with device motion and which way up the
  phone is held, so the screen turns with it) are exposed directly to iOS as its own devices.

For technical details, see [docs/architecture.md](docs/architecture.md) and
[gpu/README.md](gpu/README.md).

## Requirements

The in-app setup guide checks your device automatically. See
[KNOWN-ISSUES.md](KNOWN-ISSUES.md) for current device and GPU compatibility.

| Requirement | Details |
| --- | --- |
| **Processor** | arm64 with LSE atomics |
| **Kernel** | Linux 5.13 or later (5.10 on some devices) |
| **Memory** | 8 GB RAM |
| **Free storage** | 50 GB free (less when using a local IPSW file) |
| **GPU** | Optional — Vulkan hardware rendering on supported GPUs (Qualcomm Adreno); falls back to CPU rendering otherwise |
| **Firmware** | iOS 27.2.1 for iPhone 14, downloaded from Apple's servers during setup (Apple's software, under Apple's license; complying with that license is up to you) |

## Getting started

1. Download the latest `iDroid-*.apk` from
   [Releases](https://github.com/tiann/iDroid/releases/latest), install it, and open it.
2. Follow the first-run setup guide:
   - **Check device:** checks processor, kernel, memory, storage, and GPU.
   - **Allow processes:** lifts Android's child-process ("phantom process") limit
     (Developer options on Android 13+, ADB on Android 12) and allows background running.
   - **Get firmware:** downloads the required firmware (~11 GB, resumable) from Apple's
     servers, or lets you pick a local IPSW file already on your phone.
   - **Prepare:** unpacks and prepares the firmware on the phone (about two minutes).
3. **Boot iOS.** The first boot takes a few minutes at the Apple logo, like setting up a
   newly restored iPhone. Later boots take under a minute and go straight to the Home Screen
   (there is no lock screen, and the side button does not lock).

### Running in Docker

You can also run iDroid on an `arm64` Linux host (Linux 5.13+) or an Apple Silicon Mac
(via OrbStack, Docker Desktop, or Colima) with at least 8 GB of RAM available to Docker
(on macOS, allocate at least 8 GB to the Docker VM) and ~40 GB free disk:

```sh
docker run --rm -it \
  --platform linux/arm64 \
  --security-opt seccomp=unconfined \
  -p 127.0.0.1:8080:8080 \
  -v idroid-data:/data \
  ghcr.io/tiann/idroid:latest
```

The image contains no Apple firmware: on first start, it downloads the required iOS
firmware (~11 GB) from Apple's servers into the `idroid-data` volume and prepares the
rootfs; subsequent runs reuse that volume. Once booted, open http://127.0.0.1:8080 for the
interactive web viewer. See [Dockerfile](Dockerfile) and
[docker-compose.yml](docker-compose.yml) to build locally or mount optional guest
components.

### Troubleshooting & bug reports

Read [KNOWN-ISSUES.md](KNOWN-ISSUES.md) before opening an issue. To share logs for a bug
report, long-press iDroid's icon → **Settings** → **Share logs** right after the problem
(before reopening the app, as each boot overwrites the log) and attach the ZIP to a
[bug report](https://github.com/tiann/iDroid/issues/new/choose).

## Documentation

Want to build iDroid from source, inspect how it works, or contribute?

| Document | Contents |
| --- | --- |
| [docs/building.md](docs/building.md) | Building from source, deploying from a computer, and host-side firmware setup |
| [docs/development.md](docs/development.md) | Running tests, `ikernel` options, remote panel/audio tools, and debugging |
| [docs/architecture.md](docs/architecture.md) | System internals, Android app details, host links, and repository layout |
| [gpu/README.md](gpu/README.md) | Hardware rendering, GPU build, tests, and frame-rate benchmarks |
| [docs/gpu/README.md](docs/gpu/README.md) | GPU engineering notes and driver workarounds |
| [KNOWN-ISSUES.md](KNOWN-ISSUES.md) | Known issues, device requirements, and GPU support status |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Licensing rules, DCO sign-off, and clean-room policy |
```sh
scripts/build.sh            # ikernel                -> build/android/ikernel
scripts/build-audio.sh      # the speaker's driver   -> build/guest-audio
scripts/build-dns.sh        # DNS for Network.framework -> build/guest-dns
scripts/build-location.sh   # Android's location for locationd -> build/guest-location
scripts/build-hostd.sh      # the host bridges' daemon -> build/guest-hostd
scripts/build-installer.sh  # the IPA installer      -> build/guest-installer
scripts/build-apk.sh        # the Android app        -> build/apk/idroid.apk
```

`build-apk.sh` also builds `tools/fwprep` for Android (with Go) and packs what is built of
the rest; without a part it says what the app will lack. With `scripts/gpu-sources.sh` and
`scripts/build-gpu.sh` run before, the app draws with the GPU
([Hardware rendering](#hardware-rendering)).

### From a computer

`scripts/demo.sh` installs the app over adb and opens it; `scripts/demo.sh stop` stops
iOS and the app. Where the app has no root yet, it puts a firmware staged by hand into
the app: the System volume is copied from `/data/local/tmp/idroid/root` (the app is
debuggable, so `run-as` can write its data directory) and a new Data volume is made from
`work/rootfs/private/var`. Every run writes the IOKit registry from
`work/fw/dt/d27ap.dtree` and brings the Data volume's preparation (`fwprep data`) up to
date. It also lifts the child-process limit with `device_config`; that setting is the
device's and stays.
`demo.sh` leaves `files/setup-by-script` beside the root, and the app then boots without
the guide; `files/setup-ignore-space` lets the guide go on without the free storage it
asks for.

Some scripts also read the firmware on the computer, under `work/` (git-ignored):

| Path | What | Used by |
| --- | --- | --- |
| `work/fw/24B156-iPhone14,7/…/dyld_shared_cache_arm64e*` | the shared cache as it is in the IPSW | `scripts/sym.sh`, `scripts/build-gpu.sh` |
| `work/cache/24B156/` | the prepared cache: `build/host/fwprep cache -from CACHE_DIR work/cache/24B156` (`scripts/build-fwprep.sh host` builds it) | `fwprep cache -patch-only` |
| `work/fw/dt/d27ap.dtree` | the phone's device tree | `scripts/boot.sh`, `scripts/demo.sh` |
| `work/rootfs/` | the root file system, unpacked | `scripts/demo.sh` with a staged root |

`fwprep ls`, `fwprep extract` and `fwprep decrypt` read the IPSW's AEA archives and
APFS images on the computer as well; [`ipsw`](https://github.com/blacktop/ipsw) does too.

## Hardware rendering

On a phone whose GPU can do it iOS draws with that GPU: its Metal goes through
[reims-vgpu](https://github.com/steelbrain/reims-vgpu) to Vulkan, and the frames reach
the screen without a copy, at the screen's refresh rate. An app built after
`scripts/gpu-sources.sh` (fetches and patches the sources) and `scripts/build-gpu.sh`
carries the GPU's host and starts it itself; without them, or on a device without such
a GPU, iOS draws on the CPU. What the parts are, how to build, boot, test and measure
is in [gpu/README.md](gpu/README.md).

## The app

`app/` (package `dev.idroid.panel`, plain Java, built without Gradle) shows the panel on
the whole screen, under Android's hidden system bars and around a camera cutout; where
the screen's shape is not the panel's, the panel is as large as fits. There are no
buttons on it: the Android volume keys are the phone's, and with no lock screen the side
button has nothing to do (should iOS turn the panel off, a touch presses it). Swipes from
the screen's edges reach iOS as its own edge swipes (Home, Control Center); Android shows
its bars over the picture for a moment when one starts there.

What iOS plays on its speaker, the app plays (`AudioLink.java`, an `AudioTrack`), while
it is on screen. iOS sets its own volume with the volume keys; Android's media volume
applies on top of it.

While iOS has no picture to show, the panel shows the project's own: an Android robot
with an apple on its belly, iOS inside Android. `BootAnimation.java` animates it (the
robot tips its head open like a lid, the apple hops in), but the animation is switched
off for now (`PanelView.ANIMATE`), because redrawing the screen sixty times a second
takes the processors iOS is booting on. The launcher icon is the same picture;
`tools/gen_logo.py` writes its vectors and `assets/idroid-logo.svg`.

An `.ipa` shared to the app or opened with it from Android ("Install in iOS") is
installed in iOS and shows on the last Home Screen page. `Installer.java` unpacks the
`.app` into an inbox in the root; a daemon inside iOS (`guest/installer`, the launchd job
`dev.idroid.installd`) makes its containers, moves it in and has the app database rebuilt.
Only apps whose code is not encrypted run: an App Store download is encrypted, a build of
one's own is not.

iOS's files show in Android's Files app and in every app's file picker, under iDroid
(`IosFiles.java`, a documents provider, as Twoyi shows its guest's storage): "On My iPhone",
the storage of iOS's Files app, once that app has been opened, and "iOS user folder",
`/private/var/mobile`. Files copied there from Android show in iOS's Files app under On My
iPhone (pull down to refresh), and iOS's files can be opened, shared or saved from Android.

Text copied in Android can be pasted in iOS and the other way round: `ClipLink.java` and
the clipboard bridge in iOS (`guest/clipboard`, the launchd job `dev.idroid.clipboard`) pass
it through two files in `/private/var/idroid/clipboard`. Copied images go both ways too
(PNG or JPEG; an image copied in iOS is pasted in Android from the app's `ClipImages`
provider); "clipboard-images" in `files/guest-off` keeps the clipboard to text. Images are
experimental: not yet tested on a device.

iOS's log: `adb shell run-as dev.idroid.panel cat files/ikernel.log`.

## Development

```sh
scripts/build-guest.sh      # tests/guest -> build/guest (needs the iOS SDK)
scripts/run.sh --log missing /usr/local/bin/foundation   # one guest program under ikernel
scripts/test-guest.sh       # every self-checking test, guest and host side
scripts/test-audio.sh       # boots iOS, plays a tone in it, and listens for it on the audio link
scripts/boot.sh [options]   # boots iOS as adb's shell user, outside the app
scripts/sym.sh 0x18053efd8  # guest address -> symbol in the firmware's cache
```

Two places on a device can hold the firmware, and the scripts take either
(`IDROID_TARGET`, `scripts/device.sh`): `shell`, the default, is `/data/local/tmp/idroid`,
run as adb's shell user; `app` is the app's own data, reached as the app's user with
`run-as`. One is enough, and the firmware is 28 GB: on a device that has the app's, the
tests run on it, beside the app's system and without ending it:

```sh
IDROID_TARGET=app scripts/run.sh /usr/local/bin/foundation
IDROID_TARGET=app scripts/test-guest.sh
```

There this build's `ikernel` is put into the app's `files/dev` and run from it, with a
scratch directory of its own (`run-as` may execute the app's files, which the app itself
may not): a change needs no new package to be tried. The app's system takes ikernel
options from `files/ikernel.args`, one argument a line, at its next boot.

`scripts/boot.sh` runs the same system from `/data/local/tmp/idroid` as the shell user,
where logs are within reach and any `ikernel` option can be given:

| Option | |
| --- | --- |
| `--log trap,missing,load,vm,path,enter,caller,frames` | what to trace: every trap, unimplemented calls, images, memory, paths, trap entries, callers' stacks; `frames`: once a second, the swaps the display showed and how long each waited |
| `--only PROG,…` | limit detailed tracing, probes and `--guest-env` to these programs |
| `--guest-env K=V` | adds to the environment of the traced programs (`OS_ACTIVITY_DT_MODE=1` sends os_log to stderr) |
| `--probe ADDR[:HITS[:REG:OFF]]`, `--poke ADDR=INSN` | log registers at a guest address; patch an instruction |
| `--panel-port N` | the panel link's port (0: none) |
| `--scratch DIR` | where this run keeps its own state (the shared arena), for a guest run beside a booted system on the same root |
| `--gpu SOCKET`, `--gpu-not PROG`, `--gpu-record FILE` | hardware rendering: the GPU's host to carry Metal out ([gpu/README.md](gpu/README.md)); programs that get no GPU; answers from a device's record with no host |
| `--camera-apps PROG,…` | insert the camera shim into these programs (experimental, [docs/camera.md](docs/camera.md)); none by default |
| `--refresh HZ` | the panel's refresh rate (60): how often Core Animation draws at most, and what the app asks this phone's screen for |
| `--no-motion`, `--no-rotation` | no accelerometer, gyroscope or orientation sensor (the app sends none either); or the sensors without the orientation sensor, so iOS stays portrait |
| `--keyboard` | a hardware keyboard service: what an Android-attached keyboard types goes to it (the app adds this when Android has a keyboard at boot) |

Inside the app the same options go, one per line, into `files/ikernel.args`; a guest
program named in `files/ikernel.run` runs instead of launchd.

**Guest networking** uses Android sockets and the app’s network access. Guest apps and
background services can make outbound connections. The optional `idroid-dns` daemon
answers Network.framework address lookups through Android’s resolver (IPv4 only).
Network.framework sees a single interface. Network changes are not signalled yet.
WebKit Networking falls back to TCP for HTTPS. Its IPv4 UDP port 443 attempts via
`connectx` return `ENETUNREACH` because QUIC path migration requires NECP flow
registrations that the kernel does not yet provide.

**Location** is Android's. With the location permission, the app writes the latest fix
(fused provider, one a second, while iOS is on the screen) to `/private/var/idroid/location`
in the root. The `idroid-locationd` daemon (`guest/location`) hands each new fix to
locationd as a simulated location (`CLSimulationManager`, the interface of Xcode's Simulate
Location), and turns Location Services on. locationd, otherwise disabled, is brought back,
on demand, only where the app carries that daemon. Experimental: not yet tested on a device.

**The camera** is experimental: this device's camera reaches iOS's side as NV12 frames on
`/dev/idroid-camera` (ikernel's camera link, the app's `CameraLink`), opened only while a
guest program asks. Nothing of iOS's own camera stack reads them yet; a probe proves the
path on a device. [docs/camera.md](docs/camera.md) says how, and why the Camera app is
further off.
**Host bridges in iOS's userland** run in one daemon, `idroid-hostd` (`guest/hostd`), one
module a feature. A module and the app (`HostBridge.java`) talk through small one-line files
in `/private/var/idroid` in the root: the app sees what iOS writes at once (inotify), and the
daemon picks up what the app writes within a second. The daemon runs, as root, only where
the app carries it.

**Dark mode** follows Android's: the app writes `1 dark` or `1 light` to
`/private/var/idroid/appearance` when it shows and when Android's night mode changes, and
the `appearance` module of `idroid-hostd` sets iOS's Light/Dark switch to match
(`UISUserInterfaceStyleMode`). Experimental: not yet tested on a device.

**Brightness** is iOS's: the `brightness` module of `idroid-hostd` reads the brightness
iOS keeps (`BKSDisplayBrightnessGetCurrent`) twice a second and writes it to
`/private/var/idroid/brightness` when it changes; the app sets its window's brightness to it
while iOS is on the screen (never below 2%). Experimental: not yet tested on a device.

**Notifications** iOS shows on the phone itself (alarms, timers, reminders, apps' local
notifications; there is no push) go to Android's shade while iOS is not on the screen: the
`notifications` module of `idroid-hostd` observes BulletinBoard (`BBObserver`) and writes the
last ones to `/private/var/idroid/notifications`, and the app posts what is new, with the
notification permission. Experimental: not yet tested on a device.

**Silent mode, Low Power Mode and Do Not Disturb** follow Android's ringer mode, battery
saver and Do Not Disturb (`SystemModes.java`). The ring/silent switch is a HID event over the
panel link (telephony page, Ring Enable); the `ringer` module of `idroid-hostd` reports where
SpringBoard has it, and the app learns which way the event goes from iOS's answer. The
`lowpower` module sets Low Power Mode (`_CDBatterySaver`), the `focus` module the Do Not
Disturb Focus (`DNDModeAssertionService`). Experimental: not yet tested on a device.
**Photos** go both ways. What iOS's camera and screenshots add to `DCIM` is copied, within
seconds, to Android's `Pictures/iOS` and `Movies/iOS` (`PhotosOut`, Android 10 and later; what
was there before stays in iOS). "Add to iOS Photos" in Android's share sheet puts photos and
videos into iOS's photo library (the `photos` module of `idroid-hostd`, PhotoKit). "photos" in
`files/guest-off` switches both off. Experimental: not yet tested on a device.

**Now Playing**: what iOS plays (Music, Podcasts, any app with Now Playing info) shows in
Android's media controls, with artwork, and their buttons, the lock screen's and a headset's
control it: the `nowplaying` module of `idroid-hostd` reads MediaRemote and sends its commands,
and the app's `NowPlaying` keeps a media session. While iOS plays, its sound goes on when the
app leaves the screen, until it stops. "nowplaying" in `files/guest-off` switches it off.
Experimental: not yet tested on a device.

**Links** open in iOS: iDroid is one of the browsers Android offers for a web link, and
"Open in iOS" in the share sheet takes the first link of shared text; the `openurl` module of
`idroid-hostd` opens it (Safari) and iOS comes to the screen. "openurl" in `files/guest-off`
switches it off. Experimental: not yet tested on a device.

**Contacts** go from Android to iOS: with the contacts permission, each contact added or
changed on Android is handed over as a vCard as the app shows (`ContactsSync`), and the
`contacts` module of `idroid-hostd` saves it to iOS's Contacts, replacing what it made of it
before. Nothing is deleted on either side. "contacts" in `files/guest-off` switches it off.
Experimental: not yet tested on a device.

**A hardware keyboard** attached to Android (Bluetooth, USB, a keyboard cover) is iOS's: when
Android has one at boot, ikernel gets `--keyboard` and gives iOS a keyboard service, and its
keys go there as an external keyboard's (Ctrl, Shift, Alt as Option, the Windows/Meta key as
Command). With it iOS keeps its on-screen keyboard down; attach the keyboard before starting
iOS. "keyboard" in `files/guest-off` switches it off. Experimental: not yet tested on a device.

**Calendar** events go from Android to iOS: with the calendar permission, each event added or
changed on Android (recurring ones, and others from the last 30 days on) is handed over as the
app shows (`CalendarSync`), and the `calendar` module of `idroid-hostd` saves it to a calendar
named "Android" in iOS's Calendar, replacing what it made of it before; an event deleted on
Android is removed there. Repeats keep their frequency, interval, end and weekdays; other
RRULE parts are dropped. Nothing made on iOS is touched. "calendar" in `files/guest-off`
switches it off. Experimental: not yet tested on a device.

**Text size, Reduce Motion and Bold Text** follow Android's font size, "Remove animations"
(animator duration scale 0) and bold text setting, written before each boot with the time
zone and languages (`fwprep locale`), so a change shows at iOS's next start. As with the locale,
a choice made in iOS's own Settings stays until Android's changes. "accessibility" in
`files/guest-off` switches it off. Experimental: not yet tested on a device.

**Alarms** set in iOS's Clock, and its running timers, are kept by Android: the `alarms` module of `idroid-hostd` reads
them every 30 seconds (MobileTimer) and the app sets an Android alarm clock for the next one.
If iOS is not running when it goes off (the app was closed, or the phone restarted), it rings
as an alarm notification that opens iOS; while iOS runs, iOS's own alarm rings. Exact timing
needs Android's "Alarms & reminders" permission for iDroid. "alarms" in `files/guest-off`
switches it off. Experimental: not yet tested on a device.

**Auto-Lock**: while iOS's screen is on, Android's stays on; when iOS turns its screen off
(Auto-Lock, or the side button), Android's own screen timeout applies again instead of keeping
a black screen lit. "autolock" in `files/guest-off` keeps the screen on whatever iOS does.

**Photos widget**: `photoanalysisd`, which picks the featured photos and memories the Photos
widget shows, starts on demand instead of being disabled. "photoanalysisd" in
`files/guest-off` disables it again (takes effect at the next start of iOS). Experimental: not
yet tested on a device.

**iOS's apps on Android's home screen**: the `apps` module of `idroid-hostd` lists the apps
iOS's Home Screen shows, with their icons, and "iOS apps" in iDroid's long-press menu lists
them: tap one to open it in iOS, touch and hold to pin it to Android's home screen. A pinned
app opens straight into it, booting iOS first if need be. The three opened last are in the
long-press menu too. "apps" in `files/guest-off` switches it off. Experimental: not yet tested
on a device. Tapping one of iOS's notifications in Android's shade opens
the app it is from.

**Send to Android**: iOS's Files app gets a folder "Send to Android" in On My iPhone. A file
saved or moved there (Share > Save to Files, from any iOS app) is moved to Android's
`Download/iOS` folder, with a notification that opens it. Files Safari downloads (On My
iPhone/Downloads) are copied there too as they finish, and stay in iOS. "sendtoandroid" in
`files/guest-off` switches both off, "downloads" only the copying of downloads. Experimental:
not yet tested on a device.

**Keyboards**: iOS gets a keyboard for each of Android's languages (those whose iOS keyboard
is named by language and region alone, such as German or French), added to the ones iOS has,
before each boot as Android's languages change. "keyboards" in `files/guest-off` switches it
off. Experimental: not yet tested on a device.

**Haptics** are experimental: the speaker's driver also gives the audio server a haptic
actuator, an output device named "Haptics" that is never a default. What is played to it is
reduced to a strength per IO cycle and written to `/dev/idroid-haptic`; ikernel's haptic link
(files/haptic.sock; 127.0.0.1:27046 on a shell boot with --panel-port) hands it to the app, which runs this device's vibrator as touch feedback
(Android's touch-vibration setting applies). Whether iOS's audio server plays haptics to such
a device is what a device's log tells: `adb shell run-as dev.idroid.panel grep haptic
files/ikernel.log`. "haptics" in `files/guest-off` switches it off: the driver then presents
the speaker and the microphone only, and the app leaves the vibrator alone.

**The panel link** (`kernel/hostlink.h`) is how the screen leaves `ikernel`: a TCP socket
on 127.0.0.1:27042 served by the process that owns the framebuffer (backboardd). Frames
(when the picture changes, at most 30 a second) and the panel's power state go out;
touches and button changes come in. The app is one client; `tools/panel.py` is another,
for the development machine:

```sh
adb forward tcp:27042 tcp:27042
tools/panel.py swipe 0.5 0.995 0.5 0.3 shot home.png
```

It serves several clients at once, the app among them. A client started before
backboardd is up (some twenty seconds into a boot) reaches nothing and hangs.

**The audio link** is the speaker's way out, a second socket on the next port (27043).
The driver in the phone's audio server (`guest/audio/idroid_audio.c`: an
AudioServerPlugIn with one output device, `Speaker`, the name the firmware's audio
routing knows the built-in speaker by) writes each cycle of mixed sound to
`/dev/idroid-audio`, a device only `ikernel` has; `ikernel` sends it to the link's client:
16-bit stereo at 48 kHz, only while something plays. `tools/panel.py listen out.wav 10`
records it on the development machine. Everything above the driver is the firmware's
own: audio sessions, routes, volume, mixing.

Things that cost time:

- The device's `grep` is toybox's: `a\|b` matches nothing, without a word. `grep -E 'a|b'`
  there (and `-a` on the logs), or pull the file and search it on the Mac.
- `adb shell kill -30 PID` (the host pid of a guest process) writes every guest thread's
  pc and frames to the log; `scripts/sym.sh` names the addresses. It stops the process for
  seconds.
- A guest's stderr and os_log reach the log only with `--log trap`, for the programs
  `--only` names.
- `scripts/run.sh` under the shell target ends the system booted there (they share the
  directory's arena); a guest run beside a booted system needs `--scratch`, as
  `scripts/test-gpu.sh` and `run.sh` under the app target do it.
- As the app's user, a walk over all of `/proc` takes eight seconds on a phone (every
  other user's process is refused, one by one): `ps -o pid= -u $(id -u)` first.
- A boot that is slow is usually waiting for a daemon that hangs or keeps dying, not
  working: look for what restarts, and for watchdogs at 10, 60, 240 and 300 seconds.
- The first boot of a new Data volume takes minutes (the migration, 49 system apps); with
  the app's window in front it takes three times as long on the emulator, where every
  frame of the progress bar crosses the panel link.
- This firmware's launchd takes its jobs from one cache, `/System/Library/xpc/launchd.plist`
  alone: a plist dropped into a LaunchDaemons directory is ignored. A test that must be a
  job is added to the cache for one boot (`scripts/test-audio.sh`).
- dyld refuses unsigned code in the root; an ad hoc signature (`codesign -s -`) is enough.

`scripts/prepare-data.sh` (run by `run.sh`, `boot.sh` and `demo.sh`) runs `fwprep data` on
the device, which makes what a restore leaves on a device: directories of the Data volume,
the persona manifest, a finished Setup Assistant, the daemons of missing hardware switched
off, and the disk, a sparse image that the firmware's own `newfs_apfs` formats as the APFS
container. The image is what `/dev/disk0s1` reads as (the boot-time `fsck` checks it); the
files themselves live in the root directory. It also switches the lock screen off
(SpringBoard's `SBDontLockEver`, as a managed preference of the user); with
`IDROID_LOCKSCREEN=1` in the environment the phone keeps it.

`tools/fwprep` is the one place each step of the firmware's preparation is written: the
app's install and the scripts run the same code. A new patch of the shared cache's code
goes into `codePatches` in `tools/fwprep/cache.go`; `fwprep cache -patch-only DIR` adds it
to a cache prepared before (`work/cache/24B156`, or a device's
`private/preboot/Cryptexes/OS/System/Library/Caches/com.apple.dyld`).

## Layout

| Path | What |
| --- | --- |
| `kernel/` | `ikernel` (C++20, static, Android arm64) |
| `kernel/entry.S`, `signals.cpp` | entering guest code; the signal path (x18 and TPIDR_EL0 switching) |
| `kernel/loader.cpp`, `commpage.cpp` | shared cache, dyld, executable, initial stack, commpages |
| `kernel/trap.cpp`, `bsd*.cpp`, `mach.cpp` | trap dispatch; BSD calls, sysctl, proc_info; Mach traps |
| `kernel/ipc.cpp`, `mig.cpp` | ports, rights, messages, port sets, timers; MIG routines of kernel objects |
| `kernel/threads.cpp`, `kevent.cpp` | pthreads, the workqueue, semaphores; kqueue, kevent, workloops |
| `kernel/proc.cpp`, `shm.cpp`, `vm.cpp`, `memobj.cpp` | processes; the shared arena and its locks; the guest address space; memory entries |
| `kernel/iokit.cpp`, `iosurface.cpp`, `hostlink.cpp` | IOKit registry and user clients (framebuffer, HID, keybag); IOSurface; the panel link and the audio link |
| `kernel/gen/` | trap and MIG routine names, generated from XNU's tables (`tools/gen_*_names.py`) |
| `fw/` | `isa_census.py` (which instructions the firmware's cache uses) |
| `tools/fwprep/` | the firmware's preparation (Go), on the device and on a computer alike: the images out of the AEA archives, the shared cache (`cache.go`), the IOKit registry from the device tree (`registry.go`), the Data volume (`data.go`); `scripts/build-fwprep.sh` builds it for Android and for this machine |
| `tools/` | also `panel.py` (panel and audio link client), `gen_logo.py` |
| `guest/audio/` | the speaker's driver, loaded by iOS's audio server (built with the iOS SDK, arm64e) |
| `guest/installer/` | the IPA installer's daemon inside iOS (`scripts/build-installer.sh`) |
| `gpu/` | hardware rendering: the GPU's host process, patches to reims-vgpu and metal2vulkan, the Metal bundle's build, tests ([gpu/README.md](gpu/README.md)) |
| `app/` | the Android app |
| `scripts/` | build, run, boot, demo, tests; `device.sh` says where iOS lives on the device (`IDROID_TARGET=shell` or `app`) |
| `tests/guest/` | test programs that run as iOS processes (built with the iOS SDK, arm64e) |
| `tests/host/` | tests of `ikernel`'s own parts, run on the device |
| `site/` | the website, [idroid.run](https://idroid.run/), published to GitHub Pages by `.github/workflows/site.yml` on a push to `main` |
| `spikes/p0probe.c` | checks what a host allows (seccomp traps, PAuth keys, …) |
| `work/` (ignored) | firmware, root file system, prepared cache; under `work/src`, Apple's open sources (for reference; `kernel/gen/` was made from the tables of [xnu](https://github.com/apple-oss-distributions/xnu) at `xnu-12377.1.9`) and the reims-vgpu and metal2vulkan working copies |
| `build/` (ignored) | everything built |

## Legal

iDroid is an independent project, not affiliated with or endorsed by Apple or Google.
iOS and iPhone are trademarks of Apple Inc.; Android is a trademark of Google LLC.

This repository contains no firmware and no code of Apple's. `kernel/gen/` holds names of
system calls and MIG routines taken from the tables in Apple's open-source XNU;
`gpu/bundle/compat/` declares a few calls and records as those sources give them, and names
one class of the firmware's IOGPU framework, for the link.

The Android robot in the app's icon and boot picture is reproduced or modified from work
created and shared by Google and used according to terms described in the
[Creative Commons 3.0 Attribution License](https://creativecommons.org/licenses/by/3.0/).
The apple is the project's own drawing.

## License

Copyright (C) 2026 the iDroid authors (each commit's author, in the git history).

iDroid is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3
of the License, or (at your option) any later version ([LICENSE](LICENSE)). It is
distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the
implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. Each source file
names its license on its first line (`SPDX-License-Identifier`).

As section 7(e) of the GPL allows, the license grants no rights under trademark law to the
name "iDroid" or to the project's picture: a changed version takes a name and an icon of its
own ([TRADEMARKS.md](TRADEMARKS.md)).

Other people's work in the repository and in the app stays under its own license:

- `gpu/patches/` holds changes to `reims-vgpu` and `metal2vulkan`, which are their authors'
  under the GNU GPL (version 2 or later) or LGPL (version 3 or later); the patches, and
  `gpu/bundle/compat/` that the bundle's build uses, carry those licenses
  (`GPL-2.0-or-later OR LGPL-3.0-or-later`). The app carries the two built from their
  sources at the commits `gpu/sources.lock` pins, with these patches.
- `tools/fwprep/aea/` is blacktop's, under the MIT license
  ([its LICENSE](tools/fwprep/aea/LICENSE)).

Contributions are under the license of the files they change, signed off under the
Developer Certificate of Origin: [CONTRIBUTING.md](CONTRIBUTING.md).
