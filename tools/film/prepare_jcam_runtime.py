"""Stage JTL from the pinned JCam or GalleryAI APK for a local arm64 build."""

import argparse
import hashlib
from pathlib import Path
from shutil import copyfileobj
from zipfile import ZipFile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("apk", type=Path)
args = parser.parse_args()
jcam_sha = "97be1c364fbbf7157ceb22a37afa22ced65e95f09904c6ecaee42200a9af846c"
galleryai_sha = "25887e4526119cea0bec8d0c80c0b7c5f9ccea4d0c21532d553878c2eeb11534"
with args.apk.open("rb") as source:
    digest = hashlib.file_digest(source, "sha256").hexdigest()
if digest not in {jcam_sha, galleryai_sha}:
    parser.error("use the pinned JCam 0.14.0-beta or GalleryAI 6.0.0 (302) APK")

root = Path(__file__).resolve().parents[2] / "local-jcam-runtime"
assets = root / "assets"
native = root / "jniLibs" / "arm64-v8a"
assets.mkdir(parents=True, exist_ok=True)
native.mkdir(parents=True, exist_ok=True)
# The app builds this library with CMake; an older staging run may have copied a duplicate.
(native / "libjtlfast.so").unlink(missing_ok=True)
excluded = {"libprism.so", "libprism_hdr.so", "libc++_shared.so", "libjtlfast.so"}
# These dependencies keep their original names in the GalleryAI APK.
jtl_support = {
    "libopenblas.so",
    "libpython3.10.so",
    "libjpeg_chaquopy.so",
    "libpng16.so",
    "libfreetype.so",
    "libcrypto_chaquopy.so",
    "libssl_chaquopy.so",
    "libsqlite3_chaquopy.so",
    "libcrypto_python.so",
    "libssl_python.so",
    "libsqlite3_python.so",
}
old_name, new_name = b"libonnxruntime.so\0", b"libjcamortcore.so\0"
assert len(old_name) == len(new_name)

with ZipFile(args.apk) as package:
    with package.open("assets/jtl-runtime.zip") as source, (assets / "jtl-runtime.zip").open("wb") as output:
        copyfileobj(source, output)
    for entry in package.infolist():
        if entry.is_dir() or not entry.filename.startswith("lib/arm64-v8a/"):
            continue
        name = Path(entry.filename).name
        if name in excluded:
            continue
        if digest == galleryai_sha and not (
            name.startswith("libjtl") or name == "libjcamortcore.so" or name in jtl_support
        ):
            continue
        source = package.read(entry)
        if digest == jcam_sha and name in {"libonnxruntime.so", "libjtlort.so", "libjtlbayer.so", "libjtlrunner.so"}:
            if source.count(old_name) != 1:
                raise ValueError(f"Unexpected ELF string table for {name}")
            source = source.replace(old_name, new_name)
            if name == "libonnxruntime.so":
                name = "libjcamortcore.so"
        (native / name).write_bytes(source)
