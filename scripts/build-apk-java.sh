#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later

# The app's Java and resources, over the native parts of an APK that has them: ikernel, the
# GPU path, the speaker's driver and the IPA installer stay the base APK's, only classes.dex
# and the resources are new. Where a change is Java or resources alone -- the GPU fallback is
# one -- this is the whole build, and it needs no Mac, no iOS SDK and no Rust.
#
#   scripts/build-apk-java.sh BASE.apk [OUT.apk]
#
# Tools: aapt2, d8, zipalign and apksigner from build-tools (the newest that runs here: some
# are x86-64 only), android.jar from a platform (ANDROID_HOME, else ANDROID_SDK_ROOT, else
# /usr/lib/android-sdk; ANDROID_JAR names one). The key: build/debug.keystore, else
# JAVA_KEYSTORE, else one made for this run -- and a package signed with another key than the
# installed one needs an uninstall, which takes its data directory (the firmware) with it.
set -eu
BASE=${1:?the APK whose native parts are kept}
OUT=${2:-build/apk/idroid-java.apk}
REPO=$(cd "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}
JAR=${ANDROID_JAR:-$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | grep -E 'android-[0-9]+/android\.jar$' | sort -V | tail -1)}
BTS=$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sed 's:/*$::' | grep -E '/[0-9]+\.[0-9]+\.[0-9]+$' | sort -Vr)

# The newest build-tools that runs this tool here (a build-tools of another architecture is
# there to be read, not run: `cannot execute binary file`).
tool() {
    for bt in $BTS; do
        [ -x "$bt/$1" ] || continue
        c=0; "$bt/$1" "${@:2}" >/dev/null 2>&1 || c=$?
        case $c in 126|127) continue ;; *) echo "$bt/$1"; return 0 ;; esac
    done
    echo "build-apk-java.sh: no $1 in build-tools" >&2
    return 1
}
AAPT2=$(tool aapt2 version)
D8=$(tool d8 --version)
ZIPALIGN=$(tool zipalign -h)
APKSIGNER=$(tool apksigner version)
[ -f "$JAR" ] || { echo "build-apk-java.sh: no android.jar (ANDROID_JAR)" >&2; exit 1; }

WORK=$REPO/build/java-only
rm -rf "$WORK"
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/base" "$(dirname "$OUT")"
echo "build-apk-java.sh: $AAPT2, $D8, $JAR, over $BASE"

# The resources, and R.java from them.
"$AAPT2" compile --dir "$REPO/app/res" -o "$WORK/res.zip"
"$AAPT2" link -o "$WORK/app.unsigned.apk" -I "$JAR" \
    --manifest "$REPO/app/AndroidManifest.xml" -R "$WORK/res.zip" --java "$WORK/gen" \
    --min-sdk-version 26 --target-sdk-version 33 --version-code 1 --version-name 0.1 \
    --auto-add-overlay

# The code: Java 8's bytecode, as the app's own build makes it. A platform's android.jar has
# the JDK's classes too and is the boot class path; one assembled from elsewhere may not, and
# then javac's own (--release 8) stands in, the platform's classes on the class path.
# A platform's android.jar is the boot class path, as the app's own build has it -- but its
# LambdaMetafactory is a stub without metafactory (AGP brings core-lambda-stubs.jar for
# that), and Java 8's lambdas do not compile against it. Where javac refuses, its own Java 8
# classes stand in, and the platform's are on the class path.
if ! javac -nowarn -source 8 -target 8 -bootclasspath "$JAR" -d "$WORK/classes" \
        $(find "$REPO/app/src" "$WORK/gen" -name '*.java') 2>"$WORK/javac.log"; then
    echo "build-apk-java.sh: the boot class path refused Java 8's lambdas ($WORK/javac.log): --release 8" >&2
    rm -rf "$WORK/classes"; mkdir -p "$WORK/classes"
    javac -nowarn --release 8 -classpath "$JAR" -d "$WORK/classes" \
        $(find "$REPO/app/src" "$WORK/gen" -name '*.java')
fi

if ! "$D8" --min-api 26 --lib "$JAR" --output "$WORK/dex" \
        $(find "$WORK/classes" -name '*.class') 2>"$WORK/d8.log"; then
    # d8 wants a JDK of its own generation (r8 8.2 is JDK 17's); dx does the same work for
    # this Java 8 bytecode, and does not.
    DX=$(tool dx --version)
    echo "build-apk-java.sh: d8 failed ($WORK/d8.log), dx instead" >&2
    "$DX" --dex --min-sdk-version=26 --output="$WORK/dex/classes.dex" "$WORK/classes"
fi

# The base's native parts and assets, and the new dex, in the package aapt2 linked.
unzip -q -o "$BASE" 'lib/*' 'assets/*' -d "$WORK/base"
(cd "$WORK/base" && zip -q -r ../app.unsigned.apk lib assets)
(cd "$WORK/dex" && zip -q -j ../app.unsigned.apk classes.dex)

"$ZIPALIGN" -p -f 4 "$WORK/app.unsigned.apk" "$WORK/aligned.apk"

KEY=${JAVA_KEYSTORE:-$REPO/build/debug.keystore}
if [ ! -f "$KEY" ]; then
    KEY=$WORK/run.keystore
    echo "build-apk-java.sh: no key at $KEY: making one for this run" >&2
    keytool -genkeypair -keystore "$KEY" -storepass android -keypass android \
        -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" \
        -keyalg RSA -keysize 2048 -validity 10000
fi
"$APKSIGNER" sign --ks "$KEY" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey --out "$OUT" "$WORK/aligned.apk"
"$APKSIGNER" verify "$OUT"
echo "build-apk-java.sh: $OUT"
