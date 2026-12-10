#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the clipboard bridge (guest/clipboard, arm64e, iOS SDK) into
# build/guest-clipboard/idroid-pasteboardd, ad hoc signed with its entitlements. The app puts it
# into the root's /usr/libexec at every boot (GuestFiles).
set -e
cd "$(dirname "$0")/.."
O=build/guest-clipboard
mkdir -p "$O"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall -fobjc-arc \
  -framework Foundation -framework UIKit guest/clipboard/idroid-pasteboardd.m -o "$O/idroid-pasteboardd"
codesign -f -s - --entitlements guest/clipboard/entitlements.plist "$O/idroid-pasteboardd" 2>/dev/null
ls -l "$O/idroid-pasteboardd"
