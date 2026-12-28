#!/usr/bin/env python3
"""Run once per pinned ARM APK with the same output directory before a local release."""

import argparse
import hashlib
import io
from pathlib import Path
import zipfile


ABI_BY_SHA256 = {
    "a8bd48347cad2a52381da5131c315a129399c1d414b169bf301dd516df775784": "arm64-v8a",
    "c2fdeaf198634e0abfed55560d06dbe969b0f88cd4c5e7efa75382ccdf7bbbd5": "armeabi-v7a",
}


def prepare(apk: Path, output: Path) -> None:
    with apk.open("rb") as stream:
        digest = hashlib.sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    abi = ABI_BY_SHA256.get(digest.hexdigest())
    if not abi:
        raise ValueError("Expected a pinned Ace Stream Engine 3.1.80.0 ARM APK")

    assets = output / "assets" / "ace-runtime"
    libraries = output / "jniLibs" / abi
    assets.mkdir(parents=True, exist_ok=True)
    libraries.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(apk) as engine:
        python = engine.read(f"assets/engine/{abi}_private_py.zip")
        (assets / f"{abi}_private_py.zip").write_bytes(python)
        (assets / f"{abi}_private_res.zip").write_bytes(engine.read(f"assets/engine/{abi}_private_res.zip"))
        with zipfile.ZipFile(io.BytesIO(python)) as runtime:
            # Android installs this PIE executable in its read-only native library directory.
            (libraries / "libacepython.so").write_bytes(runtime.read("python/bin/python"))
            (libraries / "libpython3.8m.so").write_bytes(runtime.read("python/lib/libpython3.8m.so"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    prepare(args.apk, args.output)
