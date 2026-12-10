#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the camera link's probe (guest/camera, arm64e, iOS SDK) into
# build/guest-camera/idroid-camprobe, ad hoc signed. The app puts it into the root's
# /usr/libexec at every boot (GuestFiles); docs/camera.md says how to run it.
set -e
cd "$(dirname "$0")/.."
O=build/guest-camera
mkdir -p "$O"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall \
  guest/camera/idroid-camprobe.c -o "$O/idroid-camprobe"
codesign -f -s - "$O/idroid-camprobe"
ls -l "$O/idroid-camprobe"
