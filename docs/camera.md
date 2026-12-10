# The camera (experimental)

Status: stage 1, the transport, works off-device (a loopback test of ikernel's link); the
device test is the probe below. Stage 2, the camera shim, gives frames to apps that take them
through AVFoundation's video data output or preview layer; it is off unless switched on per
app. iOS's own camera stack (cameracaptured, the ISP) still reads nothing. Neither stage has
run on a device yet.

## What exists

- **ikernel's camera link** (`kernel/hostlink.h`, `hostlink.cpp`): `/dev/idroid-camera`, a
  device only ikernel has, and a fourth loopback socket (panel port + 3, 27045). A guest
  program writes what it wants (on/off, front/back, size, rate); the socket's client sends
  NV12 frames; the guest reads each as a 24-byte header record and 32 KiB pixel records. A
  frame the guest has no room for is cut short, never delayed. ikernel logs one frame's size
  and mean luma about every five seconds to `files/ikernel.log`.
- **The app's client** (`CameraLink.java`): Camera2, `ImageReader` in `YUV_420_888`,
  repacked to NV12 at the camera's size nearest to the one asked for. The camera is open only
  while a guest program asks; the CAMERA permission is asked for then, not at start.
- **The probe** (`guest/camera/idroid-camprobe.c`, `scripts/build-camprobe.sh`): a launchd
  job that runs once a boot and exits at once unless asked. It is the switch: no request, no
  camera.

- **The camera shim** (`guest/camera/idroid-camshim.m`, built by the same script into
  `/usr/lib/idroid/libidroidcam.dylib`): ikernel inserts it (DYLD_INSERT_LIBRARIES) only into
  the programs that `--camera-apps` names. In such a program it answers AVCaptureDevice's
  lookups, when they find nothing, with a back and a front camera of its own, and access as
  granted; a session given that camera's input does not start the firmware's capture but reads
  `/dev/idroid-camera` at 1280x720, 30 fps; each frame goes to every
  AVCaptureVideoDataOutput delegate (full-range NV12, or 32BGRA where the output's
  videoSettings ask for it) and into every AVCaptureVideoPreviewLayer of the session as an
  IOSurface, turned upright (and mirrored for the front camera) by a sublayer of its own.
  AVCapturePhotoOutput's capturePhotoWithSettings:delegate: gets the latest frame, upright,
  as a JPEG photo (fileDataRepresentation, CGImageRepresentation), through the delegate calls
  a real capture makes. Sample buffers stay in the sensor's orientation, as an iPhone's do.
  AVCaptureMovieFileOutput records the frames as H.264 (.mov, or .mp4/.m4v by the file's
  extension) through AVAssetWriter, upright by the track's transform. Sound: where the app
  adds an audio device input (the shim answers the audio lookup with a microphone of its own
  when the firmware has none), an AudioQueue on the default input records 48 kHz mono into
  an AAC track. That input is the audio server's Microphone, this phone's microphone through
  the mic link (iOS's microphone permission for the app, and Android's RECORD_AUDIO, apply).
- **When Android refuses**: without the CAMERA permission, or with no camera that faces the
  way asked, CameraLink sends a refusal instead of frames ('IDCD', kernel/hostlink.h). The
  shim posts AVCaptureSessionRuntimeErrorNotification (not authorized, or not connected) and
  reports camera access as denied until frames come; photos and movies end with errors,
  never a wait. Granting the permission later restarts the link, and frames resume.
  The device's videoZoomFactor (1 to 10, ramps jump) and focusPointOfInterest with
  focusMode reach Android's camera as a control record: zoom as a crop of the sensor
  (SCALER_CROP_REGION, so every output and the photo see it), a point as AF/AE regions with
  one autofocus trigger. Not answered: exposure and white balance controls, torch, flash,
  HEIC, RAW, Live Photos, the device's formats (activeFormat is nil).
- **Orientation** travels with each frame: the app puts the sensor's orientation (quarter
  turns) and whether it is a front camera into the frame header's format word
  (kernel/hostlink.h).

## Switching it off

`files/guest-off` with the word `camera` (or `all`) turns every camera part off at the next
start of the app: no probe, no shim (and no `--camera-apps`), no CameraLink:

```powershell
adb shell "run-as dev.idroid.panel sh -c 'echo camera >> files/guest-off'"
```

## Trying the shim

The switch is two lines in the app's `files/ikernel.args`: the option, then the programs'
executable names, comma-separated (an app's executable, as in its bundle; `Camera` for the
firmware's Camera app, which also uses photo output, so expect it to show the preview at most).
`IDROID_CAMERA_DEFAULT=front` through `--guest-env` makes the default camera the front one.

```powershell
adb shell "run-as dev.idroid.panel sh -c 'echo --camera-apps >> files/ikernel.args; echo Camera >> files/ikernel.args'"
# swipe iDroid away, open it again, open the app; allow the camera when Android asks
adb shell run-as dev.idroid.panel grep camera files/ikernel.log
# to switch it off: remove those two lines
adb shell run-as dev.idroid.panel cat files/ikernel.args
```

The shim writes `idroid-camshim:` lines to the app's stderr, which reach the log with
`--log trap` and `--only` naming the app (README, "Things that cost time").

## Trying the probe (Windows PowerShell, adb)

```powershell
adb shell run-as dev.idroid.panel touch files/root/private/var/idroid/camera-probe
# for the front camera instead:
adb shell "run-as dev.idroid.panel sh -c 'echo front > files/root/private/var/idroid/camera-probe'"
# open iDroid (a fresh boot), allow the camera when asked, wait ~30 s after the Home Screen
adb shell run-as dev.idroid.panel cat files/root/private/var/idroid/camera-probe.txt
adb shell run-as dev.idroid.panel cat files/root/private/var/idroid/camera-probe.pgm > probe.pgm
adb shell run-as dev.idroid.panel grep camera files/ikernel.log
```

The permission prompt comes the first time; the probe of that boot may see no frames. Ask
again and reboot iOS (swipe the app away). Covering the lens shows as `luma=` falling.
Frames are in the sensor's orientation (usually 90 degrees from the panel's).

## Why not the Camera app yet

iOS's camera stack, top to bottom: AVFoundation in the app, `cameracaptured`
(CMCapture/Celestial's capture graph), the ISP's user client (`AppleH13CamIn` on the A15's
iPhone14,7) and the ISP's own firmware, with `appleh13camerad` for its calibration (pruned in
`tools/fwprep/launchd.go`). There is no supported seam for a third party's camera on iPhone:

- Core Media I/O camera extensions, the way macOS takes a virtual camera, are macOS only.
- External (UVC) cameras are iPad only: AVCaptureDevice's `.external` type exists on
  iOS 17+, but an iPhone lists no such device (Apple DTS, developer forums thread 775883).
- Emulating the ISP user client means answering its private command set as the firmware
  would (sensor modes, buffer pools, metadata, 3A statistics): undocumented, large, and
  different per SoC. Not a prototype's work.

## Paths from here, cheapest first

1. **Frames into apps that use AVCaptureVideoDataOutput**: the camera shim (stage 2, above).
   Next for it: the device's formats and controls, AVCaptureMovieFileOutput, and the
   connection's rotation angle for apps that read it.
2. **A FigCaptureSource of our own inside cameracaptured**: replace the source the capture
   graph gets from the ISP with one that reads the device. Every app would see a camera, but
   it means the private CMCapture interfaces of this exact firmware, found by disassembly.
   Evaluated (stage 4), not built; see "Stage 4" below.
3. **ISP user-client emulation**: rejected above.

The transport here is what all three need; the probe proves it on the device first.

## Stage 4: a frame source inside cameracaptured (evaluated 2026-12-10, not built)

Goal: the firmware's own Camera app, and every app without the shim, sees a camera.

What sits in the way, top to bottom:

- An app's AVFoundation does not touch the camera: AVCaptureSession and its sources are
  proxies (FigCaptureSessionRemote, FigCaptureSourceRemote) over FigXPC to the capture
  daemon. The names show in logs apps get today ([Apple forums thread 810894][fig]).
- In the daemon, CMCapture builds the session's graph of BW nodes from FigCaptureSource
  objects. Those come from the platform's capture-device vendor, which on this phone wraps
  the ISP (AppleH13CamIn). Sources and their streams are CoreMedia "CMBaseObject" classes:
  C function tables (copyProperty, setProperty, start/stop, a sample-buffer callback) whose
  layout and property keys are private and change between iOS releases.
- The graph expects each frame's attachments to carry the ISP's metadata (exposure, gain,
  focus position, face and scene data, 3A statistics, timing). The photo path (Smart HDR,
  Deep Fusion nodes) reads many of these and asserts on their absence; the preview and video
  paths need fewer.
- The daemon also expects the device's capabilities as property lists (formats, zoom
  factors, multi-camera groupings) that the vendor builds from the ISP's sensor
  descriptions.

What stage 4 would take:

1. The OS cryptex's dyld shared cache, to disassemble CMCapture and the vendor in this exact
   firmware (iOS 27.2.1, 24B156): the vtable layouts, property keys, the minimum attachments.
2. A library inserted into cameracaptured (ikernel can do that the way --camera-apps does)
   that registers one FigCaptureSource whose stream reads /dev/idroid-camera and stamps
   plausible metadata on each frame.
3. Iteration on the device for each assert, first for preview, then video, then photos.

Judgement: several weeks of reverse engineering, tied to one firmware build, with nothing
testable off the device. Not worth starting before the shim (stages 2 and 3) has run on the
phone. A cheaper first look at the stock Camera app: put `Camera` in --camera-apps with
`--log trap --only Camera` in ikernel.args, open the app, and collect the shim's
`idroid-camshim:` lines and the private calls that fail. That shows how far the shim is from
the Camera app before committing to stage 4.

[fig]: https://developer.apple.com/forums/thread/810894
