#!/usr/bin/env python3
"""Build a signed ARMv7 sibling of a signed dual-ARM FreeCast APK.

Run python3 tools/armv7-apk.py FreeCast-TV-VERSION.apk with ANDROID_HOME,
JAVA_HOME and the same SIGNING_* environment variables as the release build.
"""
import argparse
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    source = parser.parse_args().apk
    output = source.with_name(source.stem + "-ARMv7.apk")
    if output.exists():
        parser.error(f"Output already exists: {output}")
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/34.0.0"

    def signer(path):
        result = subprocess.check_output(
            [tools / "apksigner", "verify", "--print-certs", path], text=True)
        return [line for line in result.splitlines() if "certificate SHA-256 digest:" in line]

    original = signer(source)
    if len(original) != 1:
        parser.error("Expected one release signer")
    with TemporaryDirectory() as work, ZipFile(source) as apk:
        raw = Path(work) / "raw.apk"
        aligned = Path(work) / "aligned.apk"
        signed = Path(work) / "signed.apk"
        abis = {name.split("/")[1] for name in apk.namelist() if name.startswith("lib/")}
        if abis != {"arm64-v8a", "armeabi-v7a"}:
            parser.error("Expected a dual-ARM APK")
        keep = {name for name in apk.namelist()
                if not name.startswith(("lib/arm64-v8a/", "assets/ace-runtime/arm64-v8a_"))}
        with ZipFile(raw, "w") as archive:
            for entry in apk.infolist():
                if entry.filename in keep:
                    data = apk.read(entry)
                    entry.extra = b""
                    archive.writestr(entry, data)
        subprocess.run([tools / "zipalign", "-p", "4", raw, aligned], check=True)
        password = "SIGNING_KEY_PASSWORD" if os.getenv("SIGNING_KEY_PASSWORD") else "SIGNING_KEYSTORE_PASSWORD"
        subprocess.run([tools / "apksigner", "sign", "--v1-signing-enabled", "false",
                        "--ks", os.environ["SIGNING_KEYSTORE"],
                        "--ks-key-alias", os.getenv("SIGNING_KEY_ALIAS", "freecast"),
                        "--ks-pass", "env:SIGNING_KEYSTORE_PASSWORD", "--key-pass", "env:" + password,
                        "--out", signed, aligned], check=True)
        if signer(signed) != original:
            parser.error("Signing certificate mismatch")
        subprocess.run([tools / "zipalign", "-c", "-p", "4", signed], check=True)
        with ZipFile(signed) as result, ZipFile(source) as reference:
            if set(result.namelist()) != keep or any(result.read(n) != reference.read(n) for n in keep):
                parser.error("Unexpected APK content change")
        with signed.open("rb") as src, output.open("xb") as dst:
            shutil.copyfileobj(src, dst)
        print(f"Verified {len(keep)} entries: {output}")


if __name__ == "__main__":
    main()
