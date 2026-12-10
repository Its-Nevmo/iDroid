#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds guest/camera (arm64e, iOS SDK), ad hoc signed, into build/guest-camera: the camera
# link's probe, idroid-camprobe, which the app puts into the root's /usr/libexec, and the camera
# shim, libidroidcam.dylib, which it puts into /usr/lib/idroid (GuestFiles). docs/camera.md
# says how to use both.
set -e
cd "$(dirname "$0")/.."
O=build/guest-camera
mkdir -p "$O"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall \
  guest/camera/idroid-camprobe.c -o "$O/idroid-camprobe"
codesign -f -s - "$O/idroid-camprobe"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall -fobjc-arc -dynamiclib \
  -install_name /usr/lib/idroid/libidroidcam.dylib \
  -framework Foundation -framework AVFoundation -framework CoreMedia -framework CoreVideo -framework QuartzCore \
  -framework CoreGraphics -framework ImageIO -framework AudioToolbox \
  guest/camera/idroid-camshim.m -o "$O/libidroidcam.dylib"
codesign -f -s - "$O/libidroidcam.dylib"
ls -l "$O/idroid-camprobe" "$O/libidroidcam.dylib"
