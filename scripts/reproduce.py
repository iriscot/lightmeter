"""Build the release twice in independent source trees and compare the bytes."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
output = root / "build"
output.mkdir(exist_ok=True)
hashes = []
with tempfile.TemporaryDirectory(dir=output) as temp:
    for name, timezone in (("one", "UTC"), ("different path/two", "Asia/Tokyo")):
        tree = Path(temp) / name
        shutil.copytree(root, tree, ignore=shutil.ignore_patterns(
            ".git", ".gradle", ".idea", "build", "local.properties", "*.keystore", "*.jks", "__pycache__"))
        subprocess.run(["bash", "build.sh"], cwd=tree, env=dict(os.environ, TZ=timezone), check=True)
        apk = tree / "build/lightmeter-release-unsigned.apk"
        digest = hashlib.sha256(apk.read_bytes()).hexdigest()
        print(name, digest, flush=True)
        hashes.append(digest)
    if hashes[0] != hashes[1]:
        raise SystemExit("Unsigned APKs differ")
    reference = root / "docs/release.sha256"
    expected, filename = reference.read_text().strip().split(maxsplit=1)
    if filename != "build/" + apk.name or digest != expected:
        raise SystemExit(f"Both builds agree but differ from {reference}: {digest}  build/{apk.name}")
    shutil.copyfile(apk, output / apk.name)
    (output / "SHA256SUMS").write_text(f"{digest}  {apk.name}\n")
    print("Identical unsigned APKs match docs/release.sha256. Verify with (cd build && sha256sum -c SHA256SUMS)")
