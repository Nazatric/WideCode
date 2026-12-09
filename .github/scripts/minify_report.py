#!/usr/bin/env python3
"""What R8 threw away, in the configuration that shipped a launcher-crashing release APK.

`-printusage` produces exactly the list of classes and members R8 removed. Run against the *old* ten-line rules file,
that list is the set of things the crashing build no longer contained — which is as close to a root cause as a build can
get without the phone in the loop. Entries are grouped by the subsystem they belong to, because "WorkManager's worker was
removed" means something to a reader and "1841 entries" does not.

Usage: minify_report.py <usage.txt> [<seeds.txt>]
"""

import re
import sys
from collections import Counter

# A removed member only matters if something reaches it by name at run time. These are the families that do.
FAMILIES = (
    ("WorkManager (workers are instantiated from the class name in its database)", re.compile(r"androidx\.work|ListenableWorker|Worker\b")),
    ("kotlinx.serialization (serializers are found through `$$serializer` by name)", re.compile(r"serializ|Serializer", re.I)),
    ("the app's own classes", re.compile(r"\bapp\.ocmobile\b")),
    ("the Keystore path", re.compile(r"SecretStore|KeyStore|keystore", re.I)),
    ("OkHttp's platform lookup", re.compile(r"okhttp3\.internal\.platform|Conscrypt|OpenJSSE|Bouncy")),
    ("Coil", re.compile(r"\bcoil\b")),
    ("Compose runtime", re.compile(r"androidx\.compose")),
    ("Firebase / ML Kit registration", re.compile(r"com\.google\.firebase|com\.google\.android\.gms")),
    ("AndroidX startup initialisers", re.compile(r"androidx\.startup")),
)


def classes(lines: list[str]) -> list[str]:
    """`usage.txt` names classes at column 0 and their members indented under them."""
    return [line.strip() for line in lines if line and not line.startswith((" ", "\t"))]


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: minify_report.py <usage.txt>", file=sys.stderr)
        return 2
    try:
        with open(sys.argv[1], "r", encoding="utf-8", errors="replace") as handle:
            lines = [line.rstrip("\n") for line in handle]
    except OSError as error:
        print(f"::warning title=R8 report::could not read {sys.argv[1]}: {error}")
        return 0

    gone = classes(lines)
    print(f"R8 removed {len(gone)} classes and {len(lines) - len(gone)} members under the rules the crashing build used.")

    buckets: Counter[str] = Counter()
    examples: dict[str, list[str]] = {}
    for name in gone:
        for label, pattern in FAMILIES:
            if pattern.search(name):
                buckets[label] += 1
                examples.setdefault(label, [])
                if len(examples[label]) < 6:
                    examples[label].append(name)
                break

    summary = [f"R8 removed {len(gone)} classes under the shipped rules"]
    for label, count in buckets.most_common():
        summary.append(f"{count} × {label}")
        print(f"  {count:5d}  {label}")
        for name in examples.get(label, []):
            print(f"         e.g. {name}")
    print("first 40 removed classes:")
    for name in gone[:40]:
        print(f"  {name}")

    text = " | ".join(summary)
    for start in range(0, min(len(text), 1800), 600):
        piece = text[start : start + 600].replace("%", "%25").replace("\n", "%0A")
        print(f"::warning title=R8 removed::{piece}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
