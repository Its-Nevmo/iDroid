#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the host bridges' daemon (guest/hostd, arm64e, iOS SDK) into
# build/guest-hostd/idroid-hostd: every .m there, ad hoc signed with the entitlements of all
# its modules (guest/hostd/*.entitlements, merged). The app puts it into the root's
# /usr/libexec at every boot (GuestFiles).
set -e
cd "$(dirname "$0")/.."
O=build/guest-hostd
mkdir -p "$O"
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall -fobjc-arc \
  -framework Foundation guest/hostd/*.m -o "$O/idroid-hostd"
cp guest/hostd/base.entitlements "$O/entitlements.plist"
for e in guest/hostd/*.entitlements; do
  [ "$e" = guest/hostd/base.entitlements ] || /usr/libexec/PlistBuddy -c "Merge $e" "$O/entitlements.plist" >/dev/null
done
codesign -f -s - --entitlements "$O/entitlements.plist" "$O/idroid-hostd" 2>/dev/null
ls -l "$O/idroid-hostd"
