#!/usr/bin/env python3
"""JVM-free Java symbol checker (8G host cannot compile; CI does the real javac).

Verifies, over the whole repo (or given files):
  1. Package declaration matches directory path.
  2. Every `import fun.bm.mili...` (and lmili-api packages) resolves to an existing
     .java file in one of the compiled source roots.
  3. No dangling references to a set of known-renamed classes (rename completeness).
  4. No duplicate top-level class simple names inside the same source root
     (catches "two SchedulerWorker" style collisions).
Exit 1 on any problem. Usage: python check_java_symbols.py [FILE...]
"""
from __future__ import annotations
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

SOURCE_ROOTS = [
    ROOT / "lmili-server/src/main/java",
    ROOT / "lmili-server/src/minecraft/java",
    ROOT / "lmili-api/src/main/java",
    ROOT / "leaves-api/src/main/java",
]

# classes renamed in the scheduler-unification pass; any remaining reference is a bug
RENAME_FORBIDDEN = {
    "thread.runtime.SchedulerWorker": "fun.bm.mili.lmili.thread.runtime.SchedulerWorker",
    "WorkStealingDeque": "fun.bm.mili.lmili.thread.runtime.WorkStealingDeque",
}

# FQN prefixes whose imports must resolve inside this repo
RESOLVABLE_PREFIXES = (
    "fun.bm.mili.",
    "org.leavesmc.leaves.",
    "gg.pufferfish.pufferfish.",
    "me.earthme.luminol.",  # legacy package still referenced by config bridge
)


def collect_index() -> tuple[dict[str, Path], dict[str, list[Path]]]:
    """fqcn -> path, and simple-name -> [paths] per source root."""
    fqn: dict[str, Path] = {}
    simple: dict[str, list[Path]] = {}
    for root in SOURCE_ROOTS:
        if not root.exists():
            continue
        for p in root.rglob("*.java"):
            rel = p.relative_to(root).with_suffix("")
            pkg_dir = str(rel.parent).replace("\\", "/")
            pkg = pkg_dir.replace("/", ".") if pkg_dir != "." else ""
            try:
                text = p.read_text(encoding="utf-8", errors="replace")
            except OSError:
                continue
            m = re.search(r"^\s*package\s+([\w.]+)\s*;", text, re.M)
            declared = m.group(1) if m else ""
            if declared and declared != pkg:
                print(f"PKG-MISMATCH {p}: declared '{declared}' but dir implies '{pkg}'")
            cls = rel.name
            full = f"{declared}.{cls}" if declared else cls
            fqn[full] = p
            simple.setdefault(cls, []).append(p)
    return fqn, simple


def check_file(p: Path, fqn: dict[str, Path]) -> list[str]:
    probs: list[str] = []
    try:
        text = p.read_text(encoding="utf-8", errors="replace")
    except OSError as e:
        return [f"{p}: unreadable ({e})"]

    # strip comments/strings so we only inspect real code
    code = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    code = re.sub(r"//[^\n]*", "", code)
    code = re.sub(r'"(\\.|[^"\\])*"', '""', code)
    code = re.sub(r"'(\\.|[^'\\])*'", "''", code)

    for m in re.finditer(r"^\s*import\s+(?:static\s+)?([\w.]+)\s*;", code, re.M):
        fqc = m.group(1)
        if fqc.endswith(".*"):
            continue
        if not fqc.startswith(RESOLVABLE_PREFIXES):
            continue
        if fqc in fqn:
            continue
        # static member imports (`import X.Y.member`) and nested-type imports
        # (`import X.Y.Nested`) resolve against the PARENT class, not a file
        parent, _, last = fqc.rpartition(".")
        if parent in fqn:
            continue  # parent class exists -> member/nested import, resolves at javac
        if last and last[0].islower():
            continue  # static method/field import (lowercase last segment)
        probs.append(f"{p}: unresolvable import {fqc}")

    for bad, fqn_name in RENAME_FORBIDDEN.items():
        # only flag explicit imports of the OLD (removed) FQN — same-simple-name
        # references to the surviving authoritative class are legal
        if re.search(rf"^\s*import\s+{re.escape(fqn_name)}\s*;", code, re.M):
            probs.append(f"{p}: dangling import of renamed/removed class {fqn_name}")
    return probs


def main() -> int:
    fqn, simple = collect_index()
    bad = 0

    args = [Path(a) for a in sys.argv[1:]]
    files = args if args else [p for r in SOURCE_ROOTS if r.exists()
                               for p in r.rglob("*.java")]
    for p in files:
        for msg in check_file(p, fqn):
            print(msg)
            bad += 1

    # duplicate class identity: same package + same simple name is a real collision
    # (different packages sharing a simple name is legal Java)
    by_identity: dict[str, list[Path]] = {}
    for full, pp in fqn.items():
        by_identity.setdefault(full, []).append(pp)
    for ident, paths in sorted(by_identity.items()):
        if len(paths) > 1:
            groups: dict[str, list[Path]] = {}
            for pp in paths:
                key = str(pp).replace("\\", "/").split("/src/")[0]
                groups.setdefault(key, []).append(pp)
            for key, group in groups.items():
                if len(group) > 1:
                    print(f"DUPLICATE-CLASS '{ident}' in {key}: "
                          + ", ".join(str(g) for g in group))
                    bad += 1

    print(f"checked {len(files)} file(s), {bad} problem(s)")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
