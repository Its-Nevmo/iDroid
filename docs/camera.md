# The camera (experimental)

Status: the transport works off-device (a loopback test of ikernel's link); the device test
is the probe below. Nothing of iOS's own camera stack reads the frames yet.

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

## Trying it (Windows PowerShell, adb)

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

1. **Frames into apps that use AVCaptureVideoDataOutput**: a library injected into an app
   (ikernel already sets a program's environment) that answers AVCaptureDevice discovery
   with one device and drives the app's sample-buffer delegate from `/dev/idroid-camera`,
   wrapping NV12 in IOSurface-backed CVPixelBuffers. Works for apps built for it; Camera.app
   and FaceTime use more of AVFoundation than such a shim answers.
2. **A FigCaptureSource of our own inside cameracaptured**: replace the source the capture
   graph gets from the ISP with one that reads the device. Every app would see a camera, but
   it means the private CMCapture interfaces of this exact firmware, found by disassembly.
3. **ISP user-client emulation**: rejected above.

The transport here is what all three need; the probe proves it on the device first.
