# Building the Android side on Windows (WSL2)

The full app needs a Mac: the speaker's driver, the IPA installer and DNS daemons and the GPU
path's Metal bundle run inside iOS and are built with the iOS SDK. Everything that runs on
Android (ikernel, the app, the display library and relay, fwprep, the GPU host and its library)
builds on Linux. This guide builds those parts in WSL2 and takes the iOS-side parts, unchanged,
from an APK that CI (`.github/workflows/apk.yml`) built.

Use it when a change touches only Android-side code: `kernel/`, `app/`, `tools/`, `gpu/host/`,
or the host half of `gpu/patches/`. A change to `guest/`, to the bundle half of the GPU
patches, or to the wire between them needs a CI build.

## 1. WSL2 and Ubuntu

In an administrator PowerShell:

```powershell
wsl --install -d Ubuntu-24.04
```

Restart if asked, open Ubuntu, create the Linux user. The Rust build of the GPU library is
memory hungry; if WSL has less than 8 GB, raise it in `%UserProfile%\.wslconfig`:

```ini
[wsl2]
memory=12GB
```

then `wsl --shutdown` and reopen Ubuntu.

Work inside the Linux file system (`~/`), not under `/mnt/c`: builds there are many times
slower, and Windows git turns the scripts' line endings into CRLF, which breaks them.

## 2. Packages

```sh
sudo apt update
sudo apt install -y build-essential git cmake ninja-build python3 zip unzip curl \
  openjdk-21-jdk-headless pkg-config
```

CMake must be 3.22 or later (24.04 ships 3.28). JDK 17 or later is needed by `d8`; `javac
--release 8` works on 21.

### Go

`tools/fwprep/go.mod` names Go 1.26. Ubuntu's `golang` package is older; install from
<https://go.dev/dl/> (the `linux-amd64` tarball):

```sh
curl -LO https://go.dev/dl/go1.26.0.linux-amd64.tar.gz   # or the latest 1.26+/1.27 listed there
sudo rm -rf /usr/local/go && sudo tar -C /usr/local -xzf go1.26.*.linux-amd64.tar.gz
echo 'export PATH=/usr/local/go/bin:$PATH' >> ~/.bashrc
```

### Rust

```sh
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y
. ~/.cargo/env
```

The toolchain itself is installed later, from inside the reims-vgpu working copy, because its
`rust-toolchain.toml` names the version.

### Android SDK 36 and NDK 29

The SDK goes where the scripts look by default (`~/dev/env/android-sdk`), so no variable is
strictly needed; they are set anyway for clarity. Take the current "Command line tools only"
Linux zip from <https://developer.android.com/studio#command-tools> (the name below was the
latest at the time of writing):

```sh
mkdir -p ~/dev/env/android-sdk/cmdline-tools && cd ~/dev/env/android-sdk/cmdline-tools
curl -LO https://dl.google.com/android/repository/commandlinetools-linux-14742923_latest.zip
unzip -q commandlinetools-linux-*_latest.zip && mv cmdline-tools latest && rm commandlinetools-linux-*.zip

cat >> ~/.bashrc <<'EOF'
export ANDROID_HOME=$HOME/dev/env/android-sdk
export ANDROID_NDK=$ANDROID_HOME/ndk/29.0.14206865
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH
EOF
. ~/.bashrc

yes | sdkmanager --licenses >/dev/null
sdkmanager "platforms;android-36" "build-tools;36.0.0" "ndk;29.0.14206865"
```

`build-apk.sh` uses the newest build-tools installed; NDK 29.0.14206865 is the exact one CI
uses. `platform-tools` (adb) is not needed in WSL: adb stays on Windows (section 7).

Check:

```sh
cmake --version; ninja --version; javac -version; go version; rustup --version
ls $ANDROID_HOME/platforms/android-36/android.jar $ANDROID_NDK/build/cmake/android.toolchain.cmake
```

## 3. The source

```sh
mkdir -p ~/src && cd ~/src
git clone -b pr19-adreno https://github.com/Its-Nevmo/iDroid
cd iDroid
```

Use the branch you want to build; everything below runs from the repository's root.

## 4. iOS-side parts from a CI APK

Download the artifact of a CI run (Actions, APK workflow, the run's "Artifacts" section). It is
a zip holding `iDroid-<commit>.apk`. Unzip it on Windows, e.g. into `Downloads`. Then, in WSL
(replace the path):

```sh
APK=/mnt/c/Users/<you>/Downloads/iDroid-<commit>/iDroid-<commit>.apk
T=$(mktemp -d) && unzip -q "$APK" 'assets/*' -d "$T"
mkdir -p build/gpu/bundle build/guest-audio build/guest-installer build/guest-dns
rm -rf build/gpu/bundle/reims-graphics.bundle build/guest-audio/iDroidAudio.driver
cp -R "$T/assets/gpu/reims-graphics.bundle"  build/gpu/bundle/
cp -R "$T/assets/audio/iDroidAudio.driver"   build/guest-audio/
cp "$T/assets/daemons/idroid-installd"       build/guest-installer/
cp "$T/assets/daemons/idroid-dns"            build/guest-dns/
chmod +x build/guest-installer/idroid-installd build/guest-dns/idroid-dns
ls "$T/assets/daemons"; rm -rf "$T"
```

These are the paths `scripts/build-apk.sh` packs from. If `ls` shows a daemon other than the
two above (a branch that adds one), find where `build-apk.sh` expects it (its `for daemon in`
line) and copy it there too.

Take the APK from a CI run of a commit whose `guest/` and `gpu/patches/` match the tree being
built. The bundle and the host library talk over a versioned wire; after building the library
(section 5), the two numbers below must be equal, or GPU rendering will not start:

```sh
ls build/gpu/bundle/reims-graphics.bundle | grep wire-version
sed -n 's/^#define RGFX_VERSION //p' work/src/reims-vgpu/crates/reims-vgpu-graphics/include/reims_graphics_wire.h
```

## 5. Build

```sh
scripts/build.sh                      # ikernel -> build/android/ikernel

scripts/gpu-sources.sh                # clones reims-vgpu and metal2vulkan into work/src, applies gpu/patches
(cd work/src/reims-vgpu && rustup toolchain install && rustup target add aarch64-linux-android)
scripts/build-gpu.sh lib host         # GPU library and host -> build/gpu (first run: long)
```

Do not run `build-gpu.sh` without arguments, nor `build-audio.sh`, `build-installer.sh`,
`build-dns.sh`: those build the iOS-side parts and need Xcode. `bundle` is the part section 4
replaces.

`scripts/gpu-sources.sh` reports, on later runs, whether `work/src` still matches
`gpu/patches`. After pulling a change to the patches, delete `work/src` and run it again.

## 6. Sign and package

Every build must be signed with the fork's key, so that it installs over a CI build without
uninstalling (which would delete the app's data and the prepared firmware). The key is the
project file `signing/idroid-fork.keystore` (alias `debug`, password `android`, the values
`build-apk.sh` uses). Download it to Windows and copy it in place; `build/` is ignored by git,
so it is never committed:

```sh
cp /mnt/c/Users/<you>/Downloads/idroid-fork.keystore build/debug.keystore
scripts/build-apk.sh                  # -> build/apk/idroid.apk
```

Without `build/debug.keystore`, `build-apk.sh` makes a new key, and the APK will not install
over any other build.

The output must not contain any `build-apk.sh: no ...` line; each one names a part that is
missing from the APK (CI fails on them for the same reason).

To confirm a local and a CI APK carry the same signature:

```sh
BT=$ANDROID_HOME/build-tools/36.0.0
$BT/apksigner verify --print-certs build/apk/idroid.apk | grep SHA-256
$BT/apksigner verify --print-certs "$APK" | grep SHA-256
```

CI signs with this key only once the repository secret `ANDROID_KEYSTORE` holds
`signing/ANDROID_KEYSTORE.base64.txt`. A CI APK built before that was signed with a one-off key:
the first move from it to a local build (or back) needs an uninstall.

## 7. Install from Windows

adb stays on Windows. WSL's files are reachable from PowerShell under `\\wsl.localhost\`:

```powershell
adb install -r \\wsl.localhost\Ubuntu-24.04\home\<linux-user>\src\iDroid\build\apk\idroid.apk
```

(Run `wsl -l` for the distribution's name if it differs.) `INSTALL_FAILED_UPDATE_INCOMPATIBLE`
means the installed build has another signature: see the end of section 6.

## Rebuilding

After a change, run only what it touches, then `scripts/build-apk.sh` and install:

| Changed | Run |
| --- | --- |
| `kernel/`, `CMakeLists.txt` | `scripts/build.sh` |
| `gpu/host/` | `scripts/build-gpu.sh host` |
| `gpu/patches/` (host side) | delete `work/src`, `scripts/gpu-sources.sh`, `scripts/build-gpu.sh lib host` |
| `app/`, `tools/display-relay.c`, `tools/fwprep/` | nothing more: `build-apk.sh` builds them |
| `guest/`, bundle side of `gpu/patches/` | a new CI APK, then section 4 again |
