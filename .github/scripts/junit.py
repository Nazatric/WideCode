#!/usr/bin/env python3
"""Turn JUnit XML reports into GitHub annotations.

The GitHub log and artifact hosts are not reachable from every sandbox this repository is built in, so annotations are
the only channel that carries a failing test's name back out of a run. Up to ten are posted: enough for the usual case,
a handful of assertions that disagree with the code.

Usage: junit.py <directory of TEST-*.xml>
"""

import glob
import os
import sys
import xml.etree.ElementTree as ElementTree

MAX_ANNOTATIONS = 10
MAX_MESSAGE = 600


def one(path: str) -> list[tuple[str, str, str]]:
    found: list[tuple[str, str, str]] = []
    try:
        root = ElementTree.parse(path).getroot()
    except (ElementTree.ParseError, OSError):
        return found
    for case in root.iter("testcase"):
        for tag in ("failure", "error"):
            node = case.find(tag)
            if node is None:
                continue
            message = (node.get("message") or node.text or "").strip().replace("\r", "")
            message = "\n".join(line for line in message.splitlines() if line.strip())[:MAX_MESSAGE]
            name = f"{case.get('classname', '?')}.{case.get('name', '?')}"
            found.append((name, case.get("file") or "app", message))
    return found


def main() -> int:
    if len(sys.argv) < 2:
        print("usage: junit.py <reports directory>", file=sys.stderr)
        return 2
    reports = sorted(glob.glob(os.path.join(sys.argv[1], "TEST-*.xml")))
    failures: list[tuple[str, str, str]] = []
    for report in reports:
        failures.extend(one(report))
    if not failures:
        print(f"::error title=junit::no failing test found in {len(reports)} report(s)")
        return 0
    for name, path, message in failures[:MAX_ANNOTATIONS]:
        escaped = message.replace("%", "%25").replace("\n", "%0A")
        print(f"::error title={name} file={path}::{escaped}")
    if len(failures) > MAX_ANNOTATIONS:
        print(f"::error title=junit::{len(failures) - MAX_ANNOTATIONS} more failing test(s) not shown")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
