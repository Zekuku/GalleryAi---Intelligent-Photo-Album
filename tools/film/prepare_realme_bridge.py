"""Prepare local-only GalleryAI assets from calibrated DNGs and Find X8 Adobe Standard profiles."""
import argparse
from pathlib import Path
import shutil
import struct

import numpy as np
import tifffile


LENSES = {
    "main": "wide camera 23mm f1.8",
    "ultrawide": "ultra wide camera 15mm f2.0",
    "tele": "tele camera 73mm f2.6",
}
DNG_TAGS = (50708, 50721, 50722, 50778, 50779, 50937, 50938, 50939, 50964, 50965, 51107)


def embedded_profile(raw, output, *, reference, model="realme GT 8 Pro"):
    with tifffile.TiffFile(raw) as image:
        tags = image.pages[0].tags
        assert tags["Model"].value == ("OPPO Find X8" if reference else model), raw
        if reference:
            for code in (50938, 50939):
                if code in tags:
                    table = np.asarray(tags[code].value).reshape(-1, 3)
                    assert np.all(table == [0, 1, 1]), f"{raw}: Find X8 table is not identity"
        else:
            assert 50938 in tags, f"{raw}: missing {model} HueSatMap"
        entries = []
        for code in DNG_TAGS:
            if code not in tags or (reference and code in (50937, 50938, 50939)):
                continue
            tag = tags[code]
            dtype = int(tag.dtype)
            if dtype == 2:
                value = tag.value.encode("ascii") + b"\0"
                count = len(value)
            else:
                count = tag.count
                types = {3: "<u2", 4: "<u4", 5: "<u4", 10: "<i4", 11: "<f4"}
                value = np.asarray(tag.value, dtype=types[dtype]).tobytes()
            entries.append((code, dtype, count, value))
    entries.sort()
    directory = bytearray(b"II\x2a\x00" + struct.pack("<IH", 8, len(entries)))
    payload = bytearray()
    start = 10 + 12 * len(entries) + 4
    for code, dtype, count, value in entries:
        directory.extend(struct.pack("<HHI", code, dtype, count))
        if len(value) <= 4:
            directory.extend(value.ljust(4, b"\0"))
        else:
            directory.extend(struct.pack("<I", start + len(payload)))
            payload.extend(value)
            payload.extend(b"\0" * (-len(payload) % 4))
    output.write_bytes(directory + b"\0" * 4 + payload)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--oppo", type=Path, help="Find X8 DNGs and matching Adobe Standard DCPs")
    for lens in LENSES:
        parser.add_argument(f"--{lens}", type=Path, help=f"GT 8 Pro {lens} DNG with embedded HueSatMap")
    parser.add_argument("--oneplus-main", type=Path, help="OnePlus 15T main DNG with embedded HueSatMap")
    parser.add_argument("--oneplus-tele", type=Path, help="OnePlus 15T tele DNG with embedded HueSatMap")
    args = parser.parse_args()
    out = Path(__file__).resolve().parents[2] / "app/src/main/assets/film"
    if args.oneplus_main or args.oneplus_tele:
        if not args.oneplus_main or not args.oneplus_tele:
            parser.error("provide both --oneplus-main and --oneplus-tele")
        for lens, raw in (("main", args.oneplus_main), ("tele", args.oneplus_tele)):
            folder = out / "oneplus_15t" / lens
            folder.mkdir(parents=True, exist_ok=True)
            embedded_profile(raw, folder / "oneplus_embedded.tif", reference=False, model="OnePlus 15T")
        if not any((args.oppo, args.main, args.ultrawide, args.tele)):
            return
    if not all((args.oppo, args.main, args.ultrawide, args.tele)):
        parser.error("preparing Find X8 and GT 8 Pro assets requires --oppo, --main, --ultrawide and --tele")
    for lens, oppo_name in LENSES.items():
        folder = out / "realme_gt8_pro" / lens
        folder.mkdir(parents=True, exist_ok=True)
        embedded_profile(getattr(args, lens), folder / "realme_embedded.tif", reference=False)
        embedded_profile(args.oppo / f"{lens}.dng", folder / "oppo_embedded.tif", reference=True)
        shutil.copyfile(args.oppo / f"OPPO Find X8 {oppo_name} Adobe Standard.dcp", folder / "oppo_adobe.dcp")


if __name__ == "__main__":
    main()
