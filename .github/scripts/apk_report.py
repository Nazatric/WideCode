#!/usr/bin/env python3
"""What is actually inside a built APK, and is anything an install needs missing?

The GitHub artifact host is not reachable from every sandbox this repository is built in, so an APK cannot be pulled
down and unzipped by hand after a run. This script runs on the runner, prints the numbers into the job log, and posts
the important ones as check-run annotations so a build explains itself.

Two lessons are baked in:

* a release build runs AGP's resource path shortening — `res/raw/catalog.json` becomes something like `res/XS.ttf` — so
  resources are checked by *content*, never by path; looking for the old path in a release APK once "proved" the shipped
  catalog was missing when it was there all along, under a shorter name;
* "small" is not "startable". The DEX is searched for the classes the launch path walks, because that is what a shrinker
  is capable of removing.

Usage: apk_report.py <apk> [--require-class FQCN]

Exit code 1 when something required is missing.
"""

import os
import re
import sys
import zipfile

# Never renamed by AGP: the PRoot loader chain is what runs any binary at all, and these paths are fixed.
REQUIRED_FILES = (
    "AndroidManifest.xml",
    "classes.dex",
    "lib/arm64-v8a/libproot.so",
    "lib/arm64-v8a/libproot-loader.so",
    "lib/arm64-v8a/libandroid-shmem.so",
    "lib/arm64-v8a/libtalloc.so",
)

# Checked by content, because a release build shortens resource paths. The first two are the shipped catalog Discover
# paints before the engine answers (`res/raw/catalog.json`).
REQUIRED_CONTENT = {
    "the shipped catalog": (b"builtin:phone", b"leanrea"),
    "the PRoot executables are real ELF files": (b"\x7fELF",),
}

# Classes the launch path cannot do without. DEX type descriptors are plain strings in the file, so no dex library is
# needed; a name that is gone means a shrinker removed something startup uses.
REQUIRED_CLASSES = (
    "Lapp/ocmobile/OcApp;",
    "Lapp/ocmobile/MainActivity;",
    "Lapp/ocmobile/Graph;",
    "Lkotlinx/serialization/json/Json;",
    "Lokhttp3/OkHttpClient;",
    "Lapp/ocmobile/data/Prefs;",
    "Lapp/ocmobile/runtime/RuntimeController;",
)

BUCKETS = ("classes", "lib/", "res/", "assets/", "META-INF/", "kotlin/")
SMALL_ENTRY = 400_000


def human(n: float) -> str:
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
        n /= 1024.0
    return f"{n:.1f} GB"


def bucket_of(name: str) -> str:
    if re.match(r"classes\d*\.dex$", name):
        return "classes (dex)"
    for prefix in BUCKETS:
        if prefix != "classes" and name.startswith(prefix):
            return prefix
    return "other"


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: apk_report.py <apk> [--require-class FQCN]", file=sys.stderr)
        return 2
    apk_path = sys.argv[1]
    extra_classes = [sys.argv[i + 1] for i, arg in enumerate(sys.argv) if arg == "--require-class"]

    with zipfile.ZipFile(apk_path) as apk:
        infos = apk.infolist()
        names = [info.filename for info in infos]
        name_set = set(names)
        sizes: dict[str, int] = {}
        for info in infos:
            sizes[bucket_of(info.filename)] = sizes.get(bucket_of(info.filename), 0) + info.file_size
        total = sum(sizes.values())

        dex = "\n".join(
            apk.read(info.filename).decode("latin-1") for info in infos if re.match(r"classes\d*\.dex$", info.filename)
        )

        # Every small, non-dex entry decompressed once: resource content is what the checks below look for.
        blobs: list[bytes] = []
        for info in infos:
            if info.file_size > SMALL_ENTRY or re.match(r"classes\d*\.dex$", info.filename):
                continue
            try:
                blobs.append(apk.read(info.filename))
            except Exception:
                continue

    on_disk = os.path.getsize(apk_path)
    print(f"APK: {apk_path}")
    print(f"size on disk: {human(on_disk)}   contents uncompressed: {human(total)}")
    for bucket, size in sorted(sizes.items(), key=lambda kv: -kv[1]):
        print(f"  {bucket:<16} {human(size):>10}  {100.0 * size / total if total else 0:5.1f}%")
    print("largest entries:")
    for info in sorted(infos, key=lambda i: -i.file_size)[:10]:
        print(f"  {human(info.file_size):>10}  {info.filename}")
    shortened = [n for n in names if re.match(r"^res/[^/]+$", n)]
    if shortened:
        print(f"resource path shortening is on: {len(shortened)} entries renamed, e.g. {shortened[:3]}")
    print(f"res entries: {sum(1 for n in names if n.startswith('res/'))}, assets entries: {sum(1 for n in names if n.startswith('assets/'))}")

    missing = [name for name in REQUIRED_FILES if name not in name_set]
    for name in list(missing):
        stem = name.rsplit("/", 1)[-1].split(".")[0]
        lookalikes = sorted(n for n in names if stem in n)
        if lookalikes:
            print(f"  {name} is absent; entries that mention '{stem}': {lookalikes[:6]}")

    absent_content = [label for label, markers in REQUIRED_CONTENT.items() if not all(any(m in b for b in blobs) for m in markers)]
    absent_classes = [name for name in REQUIRED_CLASSES + tuple(extra_classes) if name not in dex]

    found_classes = [c for c in REQUIRED_CLASSES if c in dex]
    print(f"classes found: {len(found_classes)}/{len(REQUIRED_CLASSES)}")

    summary = [
        f"{os.path.basename(apk_path)}: {human(on_disk)} on disk, {human(total)} uncompressed",
        " ".join(f"{bucket}={human(size)}" for bucket, size in sorted(sizes.items(), key=lambda kv: -kv[1])),
        "top: " + ", ".join(f"{human(i.file_size)} {i.filename}" for i in sorted(infos, key=lambda i: -i.file_size)[:5]),
    ]
    if shortened:
        summary.append(f"resource path shortening: {len(shortened)} renamed entries")
    if missing:
        summary.append("MISSING: " + ", ".join(missing))
    if absent_content:
        summary.append("MISSING CONTENT: " + ", ".join(absent_content))
    if absent_classes:
        summary.append("MISSING CLASSES: " + ", ".join(absent_classes))

    text = " | ".join(summary)
    level = "error" if (missing or absent_content or absent_classes) else "notice"
    for start in range(0, min(len(text), 1800), 600):
        piece = text[start : start + 600].replace("%", "%25").replace("\n", "%0A")
        print(f"::{level} title=apk report::{piece}")

    if missing or absent_content or absent_classes:
        print(
            f"apk_report: {len(missing)} missing entr(ies), {len(absent_content)} missing content group(s), "
            f"{len(absent_classes)} missing class(es)"
        )
        return 1
    print("apk_report: everything an install needs is present")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
