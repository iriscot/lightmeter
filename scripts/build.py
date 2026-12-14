"""Offline release build using the SDK tools directly. No signing material required."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SRC = Path("app/src/main")


def run(*args):
    subprocess.run(args, check=True)


def check_revision(path, expected):
    metadata = path / "source.properties"
    if not metadata.is_file():
        raise SystemExit(f"Missing SDK package at {path} (revision {expected}). See docs/BUILD.md")
    props = metadata.read_text()
    if not re.search(r"^Pkg.Revision\s*=\s*" + re.escape(expected) + r"$", props, re.M):
        raise SystemExit(f"Expected revision {expected} at {path}")


def package(base, dex, output):
    # Normalize order, timestamps, modes and compression before zipalign.
    with zipfile.ZipFile(base) as source, zipfile.ZipFile(output, "w") as archive:
        for name in sorted([*source.namelist(), "classes.dex"]):
            data = dex.read_bytes() if name == "classes.dex" else source.read(name)
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.external_attr = 0o100644 << 16
            archive.writestr(info, data, compress_type=zipfile.ZIP_STORED)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--debug", action="store_true", help="Build a debuggable unsigned APK")
    args = parser.parse_args()
    os.chdir(ROOT)
    os.environ.update(LC_ALL="C", TZ="UTC", SOURCE_DATE_EPOCH="315532800")
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    if not sdk:
        raise SystemExit("Set ANDROID_HOME to the Android SDK directory")
    sdk = Path(sdk).resolve()
    os.environ["ANDROID_HOME"] = str(sdk)
    tools = sdk / "build-tools/35.0.1"
    platform = sdk / "platforms/android-35"
    check_revision(tools, "35.0.1")
    check_revision(platform, "2")
    android = platform / "android.jar"
    config = Path("app/build.gradle").read_text()

    def setting(key):
        match = re.search(r"^\s*" + key + r"\s+'?([\w.]+)'?\s*$", config, re.M)
        if not match:
            raise SystemExit("Missing Gradle setting " + key)
        return match.group(1)

    build = ROOT / "build"
    build.mkdir(exist_ok=True)
    mode = "debug" if args.debug else "release"
    output = build / f"lightmeter-{mode}-unsigned.apk"
    with tempfile.TemporaryDirectory(dir=build) as temp:
        work = Path(temp)
        os.environ["TMPDIR"] = temp
        assets = work / "assets"
        run("bash", "build-native-helper.sh", assets)
        manifest = (SRC / "AndroidManifest.xml").read_text()
        manifest = manifest.replace("<manifest ", f'<manifest package="{setting("applicationId")}" ', 1)
        if args.debug:
            manifest = manifest.replace("<application", '<application android:debuggable="true"', 1)
        (work / "AndroidManifest.xml").write_text(manifest)
        run(tools / "aapt2", "compile", "--dir", SRC / "res", "-o", work / "res.zip")
        run(tools / "aapt2", "link", "-I", android, "--manifest", work / "AndroidManifest.xml",
            "--min-sdk-version", setting("minSdk"), "--target-sdk-version", setting("targetSdk"),
            "--version-code", setting("versionCode"), "--version-name", setting("versionName"),
            "-A", assets, "-o", work / "base.apk", work / "res.zip")
        classes = work / "classes"
        dex = work / "dex"
        classes.mkdir()
        dex.mkdir()
        run("java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-encoding", "UTF-8",
            "-source", "17", "-target", "17", "-XDstringConcat=inline", "-g:source,lines",
            "-classpath", android, "-d", classes, *sorted((SRC / "java").rglob("*.java")))
        run("java", "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--" + mode,
            "--min-api", setting("minSdk"), "--lib", android, "--output", dex,
            *sorted(classes.rglob("*.class")))
        package(work / "base.apk", dex / "classes.dex", work / "packed.apk")
        run(tools / "zipalign", "4", work / "packed.apk", work / "aligned.apk")
        run(tools / "zipalign", "-c", "4", work / "aligned.apk")
        (work / "aligned.apk").replace(output)
    print(output)


if __name__ == "__main__":
    main()
