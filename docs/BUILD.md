# Building MyRec

Run these commands from the repository root. You need JDK 17+, Android SDK 37,
build tools 36.0.0, NDK 28.2.13676358, CMake 3.31.6, Python 3.12, and curl.
The wrapper pins Gradle 9.6.0.

## Get the source and build

The checkout uses this remote:

```sh
git clone https://github.com/Ninnix/MyRecApp.git MyRecApp
cd MyRecApp
python3 scripts/prepare-runtimes.py
python3 scripts/prepare-person.py
./scripts/build.sh :app:assembleDebug :app:assembleDebugAndroidTest :app:testEditor
```

The runtime script downloads the pinned sources, ONNX Runtime and ncnn into
`.build/runtime-sources/`. [runtimes.json](../runtimes.json) records the sources
and checksums. The person script verifies or restores the bundled segmentation
model from [data/models.json](../data/models.json). Audio and caption downloads
are optional; you do not need them to compile.

The app uses Kotlin and C11. External runtime implementations stay outside the
application sources and are called through C APIs. Local reference screenshots
and experiments are not needed for a build.

## Set SDK paths

Set `JAVA_HOME` and `ANDROID_HOME` if they are not already configured.
`scripts/build.sh` also finds the usual Android Studio JDK location on Linux.
Put machine-specific SDK paths in the ignored `local.properties`:

```properties
sdk.dir=/absolute/path/to/Android/Sdk
```

For an NDK outside the SDK, pass
`-PmyrecNdkPath=/absolute/path/to/android-ndk` to the build command.
The app targets ARM64 and needs Android 9 or later. Auto Background preview can
use Vulkan through ncnn with ONNX Runtime as the CPU fallback. The standard
build needs only the Android toolchain for native code.

## Optional Hexagon acceleration

On Linux, install Ninja, the Android NDK r28c and the
[Hexagon SDK 6.7.0.0](https://github.com/snapdragon-toolchain/hexagon-sdk/releases/tag/v6.7.0.0).
Use the SDK directory containing `hexagon_sdk.json`. Set the following variables
before preparing the runtimes.

```sh
export ANDROID_NDK_ROOT=/path/to/android-ndk-r28c
export HEXAGON_SDK_ROOT=/path/to/6.7.0.0
python3 scripts/prepare-person.py
python3 scripts/prepare-runtimes.py
./scripts/build.sh -PmyrecHexagon=true :app:assembleDebug :app:assembleDebugAndroidTest
```

The optional step downloads the pinned [Qwen fork](https://github.com/Ninnix/qwen-asr/tree/a48aecfdc925dbe16853f8544a2e7f8fa1e4a0cd/hexagon)
and builds upstream ggml, its v73, v75, v79, v81 and v85 DSP kernels and the
MyRec GGUF and PPHumanSeg adapters. Segmentation reuses the bundled preview
tensors. ONNX Runtime already includes the WebGPU provider for audio.
Run `python3 scripts/prepare-hexagon.py` again after changes
to the adapters, person graph or runtime revisions. Gradle includes prepared libraries by
default. Set `-PmyrecHexagon=true` to require them or `-PmyrecHexagon=false`
to omit the Hexagon libraries. Android extracts the native
libraries so FastRPC can open the matching DSP kernel by path.
The manual build below omits Hexagon.

## Install

```sh
adb -s SERIAL install -r app/build/outputs/apk/debug/app-debug.apk
```

Open MyRec and grant camera and microphone access when recording. The package
is `org.myrec.app`; it does not replace `org.yourec.app` or copy that app's
private data. Keep the old installation if it contains projects you need.
See [Testing](TESTING.md) before running device checks.

## Build without a Gradle daemon

```sh
python3 scripts/build.py
```

This uses the installed SDK/NDK and cached Kotlin compiler. Prepare the runtimes
first. The APK is `.build/manual/myrec-debug.apk`. It uses the same Kotlin module
name and assets as Gradle. Use the wrapper for the first build to populate the
compiler cache.

## Keep the iOS source nearby

```sh
git clone --depth 1 https://github.com/antirez/YouRecApp.git reference/YouRecApp
git -C reference/YouRecApp rev-parse HEAD
```

Skip the clone if the folder already exists. `reference/` is ignored.
Record the exact commit when comparing algorithms or behavior. Signing is
covered in [Releasing](../RELEASE.md).
