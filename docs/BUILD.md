# Reproduce the unsigned APK

The canonical release uses the SDK tools directly. It runs offline with no Gradle dependency resolution. The optional Android Studio project is for development. Its output can differ from the canonical APK.

## Toolchain

Use Linux x86-64, Bash, Python 3.9 or later and OpenJDK 21 with the compiler module on PATH. The verification environment used Debian OpenJDK 21.0.13.1 and Python 3.12. Install the following SDK packages under ANDROID_HOME.

| Component | Revision | Official archive and SHA-256 |
| --- | --- | --- |
| Android platform 35 | 2 | [platform-35_r02.zip](https://dl.google.com/android/repository/platform-35_r02.zip) · `0988cacad01b38a18a47bac14a0695f246bc76c1b06c0eeb8eb0dc825ab0c8e0` |
| Build Tools | 35.0.1 | [build-tools_r35.0.1_linux.zip](https://dl.google.com/android/repository/build-tools_r35.0.1_linux.zip) · `5993499f3229a021b89f87088c57242aeefaa62316bf3d69da7de40bfd5350f1` |
| NDK r27d | 27.3.13750724 | [android-ndk-r27d-linux.zip](https://dl.google.com/android/repository/android-ndk-r27d-linux.zip) · `601246087a682d1944e1e16dd85bc6e49560fe8b6d61255be2829178c8ed15d9` |

With Android command-line tools installed, run from the project root. Adjust the SDK path for your machine.

```bash
export ANDROID_HOME="$HOME/Android/Sdk"
sdkmanager --sdk_root="$ANDROID_HOME" 'platforms;android-35' 'build-tools;35.0.1' 'ndk;27.3.13750724'
./scripts/test.sh
./build.sh
python3 scripts/reproduce.py
(cd build && sha256sum -c SHA256SUMS)
sha256sum -c docs/release.sha256
```

If sdkmanager installs a different platform revision, use the exact archive above and verify its checksum. The platform directory must contain `platforms/android-35/android.jar`. The build accepts ANDROID_NDK_HOME for a separate NDK. It checks SDK revisions before packaging.

The reproduction script builds from two clean copies with different paths and time zones. It verifies both SHA-256 digests against the committed `docs/release.sha256` and writes the verified APK to `build/lightmeter-release-unsigned.apk`. Both C++ programs are compiled for Android ARM64 API 26 with source paths remapped. The build fixes locale, time zone and ZIP metadata, sorts inputs, stores entries without compression and aligns the APK. The NDK redistribution notice is included in assets.

## Installing a development build

The release artifact is unsigned. Use a separate test key for local installation. Keep the key outside the repository. Generate it once, then reuse it for test updates.

```bash
keytool -genkeypair -keystore "$HOME/lightmeter-test.jks" -alias lightmeter -keyalg RSA -validity 3650
./build.sh --debug
"$ANDROID_HOME/build-tools/35.0.1/apksigner" sign --ks "$HOME/lightmeter-test.jks" --out build/test.apk build/lightmeter-debug-unsigned.apk
adb install -r build/test.apk
```

Android requires the same signing certificate for in-place updates. Export readings before switching signing keys. The generated `build/SHA256SUMS` only checks the local copy. The independent reference lives at `docs/release.sha256` relative to the project root. The release digest covers the unsigned APK only. A signed APK has different bytes. For a mismatch, compare the unzipped entries, Java runtime and SDK archive hashes before changing the recorded digest.
