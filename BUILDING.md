# Building Lilim AI

This document describes how the Android app is built from source, with enough
detail for a contributor or an F-Droid buildserver to reproduce an APK.

## Repository layout (relevant parts)

```
app/                                   Gradle project root (settings.gradle.kts)
  build.gradle.kts                     plugin versions (AGP 9.5.3, Kotlin 2.5.0)
  gradle.properties
  app/
    build.gradle.kts                    applicationId, ndkVersion, versionCode/Name
    src/main/AndroidManifest.xml
    src/main/java/org/lilim/app/...
    src/main/cpp/                       CMake project for the fadvise shim
      CMakeLists.txt
      fadvise.c
    src/main/jniLibs/arm64-v8a/         .gitignore'd prebuilt .so (LOCAL ONLY)
```

## Application facts

| Field          | Value                                            |
|----------------|--------------------------------------------------|
| applicationId  | `org.lilim.app`                               |
| namespace      | `org.lilim.app`                               |
| compileSdk     | 37.1                                             |
| targetSdk      | 35                                               |
| minSdk         | 29 (Android 10)                                  |
| ABI            | `arm64-v8a` only                                 |
| Java/Kotlin    | 17                                               |
| AGP / Kotlin   | 9.5.3 / 2.5.0                                   |
| versionCode    | 23                                               |
| versionName    | 0.3.0                                            |

## Toolchain

* **JDK 17** (source/target 17). F-Droid's buildserver provides a FOSS JDK; do
  not require Oracle JDK.
* **Android SDK**, platform 37.1 and build-tools matching AGP 9.5.3.
* **Android NDK `30.0.16248370`** (stable r30) as pinned in
  `app/app/build.gradle.kts` (`ndkVersion`).

  This is the stable r30 revision, replacing the earlier r30-rc1 pin. It is the
  NDK installed on the reference build host. A different NDK is a different
  compiler: update `ndkVersion` and `ANDROID_NDK_VERSION` together and re-run
  the benchmark before publishing numbers.

## Native code: llama.cpp / ggml

Lilim AI bundles the llama.cpp inference engine. **F-Droid requires that every
native object be built from source on their buildserver** — prebuilt `.so` files
are not acceptable, and the current repo's `app/app/src/main/jniLibs/` approach
(locally built, then copied in by `app/sync-native.sh`) does **not** satisfy this.

llama.cpp is a **pinned submodule** at `third_party/llama.cpp`, and the native
artifacts are built from it before Gradle runs.

    git submodule update --init --recursive

Pinned engine revision: **`e9be3d8f6701ee7ef1989ebaa337639817f68d2d`**
(`e9be3d8`), built with llama.cpp `-fit off`. Do not float a branch; each
measurement in `docs/performance.md`, `docs/models.md` and `docs/benchmark.md`
carries its own dated app/engine vintage, and historical figures are labelled as
such rather than attributed to this revision.

### Building the native artifacts

    export ANDROID_NDK_HOME=$ANDROID_SDK_ROOT/ndk/30.0.16248370
    ./app/build-native.sh

That script configures llama.cpp for `arm64-v8a`, `android-29`, shared libraries,
`GGML_CPU_ALL_VARIANTS=ON`, `GGML_BACKEND_DL=ON`, `GGML_CPU_REPACK=ON`,
KleidiAI, `LLAMA_BUILD_SERVER=ON` and no browser UI (`LLAMA_BUILD_UI=OFF`),
builds `llama-server`, then installs the executable as `libllama-server.so`
plus the `libggml*`/`libllama*` shared objects into
`app/app/src/main/jniLibs/arm64-v8a/`. The rename is required because Android
only extracts files named `lib*.so`.

`GGML_CPU_REPACK=ON` stays enabled so Q4_K weights are repacked when the
selected ISA backend has dot-product kernels. See `docs/performance.md` for the
dated measurements and the 0.1.7 correction to the earlier repack attribution.

### Expected native library set

Every release APK must contain these files under `lib/arm64-v8a/` (the list is
authoritative in `app/native-libs.required` and shared by the sync script, the
release build and the APK guard):

```
libllama-server.so
libggml-base.so
libggml.so
libllama.so
libllama-common.so
libllama-server-impl.so
libmtmd.so
libggml-cpu-android_armv8.0_1.so
libggml-cpu-android_armv8.2_1.so
libggml-cpu-android_armv8.2_2.so
libggml-cpu-android_armv8.6_1.so
libggml-cpu-android_armv9.0_1.so
libggml-cpu-android_armv9.2_1.so
libggml-cpu-android_armv9.2_2.so
```

`libggml-cpu-android_armv8.0_1.so` through
`libggml-cpu-android_armv9.2_2.so` are the per-ISA backends picked at load time;
shipping without them (or without `libllama-server.so`) is a broken APK.
`PHONON_OPENCL=1` adds the optional `libggml-opencl.so`, which is allowed but
not required.

`./app/sync-native.sh` defaults to `$PHONON_NATIVE_BUILD/bin` when that
variable is set, otherwise `<repo>/.native-build/bin` (the output of
`./app/build-native.sh`). It validates the complete set before touching
`jniLibs` and fails if a required library or CPU variant is missing.

The Gradle release path resolves these libraries from the built llama.cpp
outputs (`$PHONON_NATIVE_BUILD/bin` or `<repo>/.native-build/bin`, falling back
to an already-synced `src/main/jniLibs/arm64-v8a` for local checkouts), validates
the full set at `preReleaseBuild` before compiling/packaging, and inspects the
final APK after `assembleRelease`. A missing `.so` is a build failure, not a
silent two-library APK. The same checks are available standalone:

    ./app/verify-native-libs.sh --source <build/bin>
    ./app/verify-native-libs.sh --apk <apk>
    ./app/verify-native-libs.sh --self-test
    ./app/sync-native.sh --self-test

`.native-build/` and `app/app/src/main/jniLibs/` are both ignored; nothing
prebuilt is committed.

### F-Droid

The metadata sets `submodules: true` and a `prebuild` step that runs
`./app/build-native.sh` with the pinned NDK. Because the APK is built entirely
from source in the repository, the previous prebuilt-binary blocker no longer
applies.

### Building locally (mirrors what the buildserver does)

    git submodule update --init --recursive
    export ANDROID_NDK_HOME=$ANDROID_SDK_ROOT/ndk/30.0.16248370
    ./app/build-native.sh
    ./app/gradlew -p app :app:assembleDebug      # or :app:assembleRelease

## Gradle wrapper

The wrapper lives in `app/` (`app/gradlew`, `app/gradle/wrapper/`), with the
jar committed and the distribution pinned. Invoke it from the repository root
with `-p app`, which is what CI does.

    ./app/gradlew -p app :app:assembleDebug

## Signing

The release workflow (`.github/workflows/release.yml`) signs with the project
key. For F-Droid main-repo listing the default is that F-Droid signs with *their*
key; to keep the project key across GitHub Releases, Obtainium and F-Droid, the
metadata uses F-Droid's upstream-binary flow (`Binaries:` /
`AllowedAPKSigningKeys:`). The reproducible workflow is green on `testing` at
`8f89400` and the v0.3.0 release workflow succeeded, but the first F-Droid
buildserver run for this recipe is still unproven. If the buildserver cannot
reproduce the APK, deleting those two metadata lines falls back to F-Droid's own
key, and F-Droid- and GitHub-signed APKs then carry different signatures.

## Environment summary (for reproduction)

| Component    | Version / value                                    |
|--------------|----------------------------------------------------|
| JDK          | 17                                                 |
| Android SDK  | platform 37.1, build-tools for AGP 9.5.3           |
| Android NDK  | `30.0.16248370` (stable r30), pinned and measured  |
| Gradle       | 9.9.4 (wrapper in `app/`, distribution pinned)     |
| CMake / Ninja| 3.22.1 / Ninja (provided by AGP + SDK)             |
| ABI          | arm64-v8a                                          |
| llama.cpp    | `e9be3d8f6701ee7ef1989ebaa337639817f68d2d`         |

## Validation before submitting

    fdroid rewritemeta org.lilim.app     # normalise the YAML
    fdroid lint org.lilim.app            # metadata lint
    fdroid build -v -l org.lilim.app     # reproduce the build locally

Then confirm the built APK contains the llama.cpp/ggml shared objects built by
the local toolchain (not copied), and that no `.so` under `src/main/jniLibs/`
is reachable from the source checkout.
