#!/usr/bin/env python3
"""What is actually inside a built APK, and is anything an install needs missing?

The GitHub artifact host is not reachable from every sandbox this repository is built in, so the APK cannot be pulled
down and unzipped by hand after a run. This script runs on the runner, prints the numbers into the job log, and posts
the important ones as check-run annotations so a red — or suspicious — build explains itself.

Usage: apk_report.py <apk> [--require-class app.ocmobile.OcApp ...] [--strict]

Exit codes: 0 everything required is present; 1 something required is missing (only with --strict, or always when a
required entry is absent).
"""

import os
import re
import sys
import zipfile

# Every install needs these: the PRoot loader chain is what runs any binary at all, and the shipped catalog is what
# Discover paints before the engine answers.
REQUIRED_FILES = (
    "AndroidManifest.xml",
    "classes.dex",
    "res/raw/catalog.json",
    "lib/arm64-v8a/libproot.so",
    "lib/arm64-v8a/libproot-loader.so",
    "lib/arm64-v8a/libandroid-shmem.so",
    "lib/arm64-v8a/libtalloc.so",
)

# Classes an install of *this* app cannot start without. DEX type descriptors are plain strings in the file, so the
# check works without a dex library: a name that is gone means R8 removed something the launch path uses.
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


def human(n: int) -> str:
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
        n /= 1024.0
    return f"{n:.1f} GB"


def bucket_of(name: str) -> str:
    for prefix in BUCKETS:
        if prefix == "classes" and re.match(r"classes\d*\.dex$", name):
            return "classes (dex)"
        if name.startswith(prefix):
            return prefix
    return "other"


def dex_descriptors(apk: zipfile.ZipFile) -> str:
    """The DEX files concatenated, with non-printable bytes turned into separators, for substring checks."""
    chunks = []
    for info in apk.infolist():
        if re.match(r"classes\d*\.dex$", info.filename):
            chunks.append(apk.read(info.filename).decode("latin-1"))
    return "\n".join(chunks)


def manifest_bits(apk: zipfile.ZipFile) -> dict:
    """The manifest attributes that decide whether native code can run, as far as they can be read from binary XML.

    The manifest is compiled to binary XML, so this is a best-effort string sweep; `aapt2 dump xmltree` in the workflow
    is the authoritative check. Saying "unparsed" is better than printing an empty dict that looks like a clean bill.
    """
    try:
        raw = apk.read("AndroidManifest.xml").decode("utf-16-be", "ignore")
    except KeyError:
        return {"manifest": "absent"}
    found = {}
    for name in ("extractNativeLibs", "debuggable"):
        match = re.search(re.escape(name) + r"[\x00-\x20]{0,4}([\x00-\x1f]?)", raw)
        if match:
            # The value follows the name in the string pool as 0 (false) / 1 (true) / 0xffffffff (unset).
            found[name] = {"\x00": "unset", "\x01": "true", "\x02": "false"}.get(match.group(1), "?")
    return found or {"manifest": "binary, unparsed"}


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: apk_report.py <apk> [--require-class FQCN]", file=sys.stderr)
        return 2
    apk_path = sys.argv[1]
    extra = [sys.argv[i + 1] for i, arg in enumerate(sys.argv) if arg == "--require-class"]
    strict = "--strict" in sys.argv

    with zipfile.ZipFile(apk_path) as apk:
        entries = [(i.filename, i.file_size, i.compress_size) for i in apk.infolist()]
        names = {name for name, _, _ in entries}
        sizes: dict[str, int] = {}
        for name, uncompressed, _ in entries:
            sizes[bucket_of(name)] = sizes.get(bucket_of(name), 0) + uncompressed
        total_uncompressed = sum(sizes.values())
        dex = dex_descriptors(apk)
        bits = manifest_bits(apk)

    on_disk = os.path.getsize(apk_path)
    print(f"APK: {apk_path}")
    print(f"size on disk: {human(on_disk)}   contents uncompressed: {human(total_uncompressed)}")
    for bucket, size in sorted(sizes.items(), key=lambda kv: -kv[1]):
        share = 100.0 * size / total_uncompressed if total_uncompressed else 0.0
        print(f"  {bucket:<16} {human(size):>10}  {share:5.1f}%")

    print("largest entries:")
    for name, uncompressed, _ in sorted(entries, key=lambda e: -e[1])[:10]:
        print(f"  {human(uncompressed):>10}  {name}")

    print(f"manifest (best effort): {bits}")

    raw_entries = sorted((name, size) for name, size, _ in entries if name.startswith("res/raw/"))
    print(f"res/raw entries ({len(raw_entries)}):")
    for name, size in raw_entries:
        print(f"  {human(size):>10}  {name}")
    res_total = sum(1 for name, _, _ in entries if name.startswith("res/"))
    print(f"res entries in total: {res_total}")

    missing = [name for name in REQUIRED_FILES if name not in names]
    # When a required file is gone, say where it went if it went anywhere: a resource that AGP renamed is a different
    # bug from one that was never packaged, and the difference is invisible in a size total.
    for name in list(missing):
        stem = name.rsplit("/", 1)[-1].split(".")[0]
        lookalikes = sorted(n for n in names if stem in n)
        if lookalikes:
            print(f"  {name} is absent; entries that mention '{stem}': {lookalikes[:6]}")
    absent_classes = [name for name in REQUIRED_CLASSES + tuple(extra) if name not in dex]

    # Annotations are the only channel out of a run that a sandbox can read: post the summary as one, in chunks.
    summary = [
        f"{os.path.basename(apk_path)}: {human(on_disk)} on disk, {human(total_uncompressed)} uncompressed",
        " ".join(f"{bucket}={human(size)}" for bucket, size in sorted(sizes.items(), key=lambda kv: -kv[1])),
        "top: " + ", ".join(f"{human(size)} {name}" for name, size, _ in sorted(entries, key=lambda e: -e[1])[:5]),
        f"manifest: {bits}",
    ]
    if missing:
        summary.append("MISSING: " + ", ".join(missing))
    if absent_classes:
        summary.append("MISSING CLASSES: " + ", ".join(absent_classes))
    text = " | ".join(summary)
    level = "error" if (missing or absent_classes) else "notice"
    for start in range(0, min(len(text), 1800), 600):
        piece = text[start : start + 600].replace("%", "%25").replace("\n", "%0A")
        print(f"::{level} title=apk report::{piece}")

    if missing or absent_classes:
        print(f"apk_report: {len(missing)} missing entr(ies), {len(absent_classes)} missing class(es)")
        return 1
    if strict:
        print("apk_report: everything required is present")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
