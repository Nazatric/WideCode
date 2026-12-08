#!/usr/bin/env python3
"""Turn a red CI log into GitHub annotations.

Two constraints shaped this script:

* GitHub keeps only the first ten annotations of a step and truncates a long one, so the
  diagnostics are posted as up to ten chunks of roughly 640 characters;
* the actions log host is not reachable from every sandbox (it is not reachable from the
  sandbox this repository was built in), so the annotations are the only readable evidence
  of why a job went red.

Usage: annotate.py <log file> [kotlin|bun]
"""

import re
import sys

MAX_CHUNK = 640
MAX_ANNOTATIONS = 10

ANDROID_PREFIX = re.compile(r"file:///\S*?/android/")
ANSI = re.compile(r"\x1b\[[0-9;]*m")

KOTLIN_PATTERN = re.compile(r"^e: ")
BUN_PATTERNS = (
    re.compile(r"^\(fail\)"),
    re.compile(r"^\s*error:"),
    re.compile(r"Expected|Received"),
    re.compile(r"Timed out"),
    re.compile(r"^test/.*\.test\.ts:"),
    re.compile(r"^\d+ (pass|fail)$"),
)


def read_lines(path: str) -> list[str]:
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as handle:
            return [line.rstrip("\r\n") for line in handle]
    except OSError:
        return []


def select(lines: list[str], kind: str) -> list[str]:
    if kind == "kotlin":
        return [ANDROID_PREFIX.sub("", line) for line in lines if KOTLIN_PATTERN.match(line)]
    return [ANSI.sub("", line) for line in lines if any(pattern.search(line) for pattern in BUN_PATTERNS)]


def chunk(lines: list[str]) -> list[str]:
    chunks: list[str] = []
    current = ""
    for line in lines:
        if current and len(current) + len(line) + 1 > MAX_CHUNK:
            chunks.append(current)
            current = ""
        current += line + "\n"
    if current:
        chunks.append(current)
    return chunks


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: annotate.py <log> [kotlin|bun]", file=sys.stderr)
        return 2
    kind = sys.argv[2] if len(sys.argv) > 2 else "bun"
    selected = select(read_lines(sys.argv[1]), kind)
    title = "kotlin" if kind == "kotlin" else "test failures"
    if not selected:
        print(f"::error title={title}::the command failed without diagnostics")
        return 0
    for piece in chunk(selected)[:MAX_ANNOTATIONS]:
        escaped = piece.replace("%", "%25").replace("\n", "%0A")
        print(f"::error title={title}::{escaped}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
