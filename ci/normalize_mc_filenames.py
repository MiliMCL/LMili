#!/usr/bin/env python3
"""Normalize case-only Minecraft source file names before compilation.

Upstream sources sometimes keep an older vanilla file name (e.g. EnderMan.java,
RedStoneWireBlock.java) while the declared public type already uses different
casing (Enderman, RedstoneWireBlock). Windows folds both names onto one file;
Linux keeps them apart and javac then fails with:

    error: class Enderman is public, should be declared in a file named Enderman.java

This script renames each .java file to match its top-level public type name.
If both casings exist, identical content means the old name is a stale
duplicate and is removed; differing content keeps the correctly named file and
is reported as a clash instead of being silently overwritten.
"""

import os
import re
import sys

PUBLIC_TYPE = re.compile(
    r"^public\s+(?:final\s+|abstract\s+|sealed\s+|non-sealed\s+)*"
    r"(?:class|interface|enum|record)\s+(\w+)",
    re.MULTILINE,
)


def main() -> int:
    root = sys.argv[1] if len(sys.argv) > 1 else os.path.join("lmili-server", "src", "minecraft", "java")
    if not os.path.isdir(root):
        print(f"[normalize] {root} is not a directory, skipping")
        return 0

    scanned = changed = clashes = 0
    for dirpath, _dirnames, filenames in os.walk(root):
        if ".git" in dirpath.split(os.sep):
            continue
        for name in sorted(filenames):
            if not name.endswith(".java"):
                continue
            path = os.path.join(dirpath, name)
            scanned += 1
            try:
                with open(path, encoding="utf-8", errors="replace") as handle:
                    text = handle.read()
            except OSError:
                continue
            match = PUBLIC_TYPE.search(text)
            if match is None:
                continue
            type_name = match.group(1)
            if name[:-5] == type_name:
                continue
            target = os.path.join(dirpath, type_name + ".java")
            if os.path.exists(target):
                try:
                    with open(path, "rb") as handle:
                        left = handle.read()
                    with open(target, "rb") as handle:
                        right = handle.read()
                except OSError:
                    continue
                if left == right:
                    os.remove(path)
                    print(f"[normalize] removed duplicate {path} (same content as {target})")
                    changed += 1
                else:
                    print(f"[normalize] WARNING clash: keeping {target}, leaving {path}")
                    clashes += 1
                continue
            os.rename(path, target)
            print(f"[normalize] renamed {name} -> {type_name}.java")
            changed += 1

    print(f"[normalize] scanned={scanned} changed={changed} clashes={clashes}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
