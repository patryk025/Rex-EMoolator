"""Records what the original physics library does in small, isolated scenarios.

A case is a physhost script (see the header of physhost.cpp) with a few
directives of its own. Every command is sent to physhost and written to
results/<case>.txt together with the library's reply, so a result file reads
as a transcript and is the reference to compare a reimplementation against.

    python tools/physhost/physcases.py run --sekai <Sekai.dll>     # record all
    python tools/physhost/physcases.py run -k hinge --print        # show, keep results
    python tools/physhost/physcases.py verify --sekai <Sekai.dll>  # results still reproduce?

The library can also come from $PHYSHOST_SEKAI. It is the game's own file
(e.g. "Reksio i Wehikul Czasu/sekai.dll") and is not part of this repository.

Directives, one per line:

    # text                     comment
    @box <id> <cx> <cy> <cz> <sx> <sy> <sz> [<degrees>]
                               a static slab of the world: a box of twelve
                               triangles, centre and size in Sekai coordinates,
                               optionally turned around the Z axis. All boxes
                               of a case become world.sek, which the case then
                               loads with "Create world.sek" (Sekai cannot make
                               a world without a file).
    @trace <n> <ms> <id>...    n times: FRAME <ms>, BODY of every id, CONTACTS
    @repeat <n> / @end         the lines between them, n times
"""

from __future__ import annotations

import argparse
import fnmatch
import math
import os
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
CASES_DIR = HERE / "cases"
RESULTS_DIR = HERE / "results"
PHYSHOST = HERE / "build" / "physhost.exe"
MULTILINE = ("OBJECTS", "BODIES", "CONTACTS", "JOINTS", "SIGS")


# -------------------------------------------------------------------- world

def box_triangles(centre, size, degrees):
    """Twelve triangles of a box, wound so that their normals point outwards."""
    half = [s / 2 for s in size]
    angle = math.radians(degrees)
    cos, sin = math.cos(angle), math.sin(angle)

    def place(corner):
        x, y, z = (corner[i] * half[i] for i in range(3))
        return (centre[0] + x * cos - y * sin, centre[1] + x * sin + y * cos, centre[2] + z)

    triangles = []
    for axis in range(3):
        u, v = (axis + 1) % 3, (axis + 2) % 3
        for side in (-1, 1):
            def corner(a, b):
                c = [0, 0, 0]
                c[axis], c[u], c[v] = side, a, b
                return c
            quad = [corner(-1, -1), corner(1, -1), corner(1, 1), corner(-1, 1)]
            if side < 0:
                quad.reverse()
            normal = [0.0, 0.0, 0.0]
            normal[axis] = float(side)
            normal = (normal[0] * cos - normal[1] * sin, normal[0] * sin + normal[1] * cos, normal[2])
            for a, b, c in ((0, 1, 2), (0, 2, 3)):
                triangles.append(([place(quad[a]), place(quad[b]), place(quad[c])], normal))
    return triangles


def write_world(path, boxes):
    """A version 004 .SEK holding one static triangle mesh per box."""
    out = bytearray(b"SEKAI81080701915004")
    out += struct.pack("<i", len(boxes))
    for ident, centre, size, degrees in boxes:
        triangles = box_triangles(centre, size, degrees)
        # The length field counts 108 bytes a triangle and nothing else, as in the game's files.
        out += struct.pack("<ii", 1, len(triangles) * 108)
        out += struct.pack("<ii", ident, 0)
        out += struct.pack("<9f", *centre, 0, 0, 0, 100, 100, 100)
        out += struct.pack("<i", 0)                       # no properties
        out += struct.pack("<ii", 0, len(triangles))
        for corners, normal in triangles:
            out += b"Default\0"
            for corner in corners:
                out += struct.pack("<8f", *corner, *normal, 0, 0)
            out += struct.pack("<3f", 1, 1, 1)
    path.write_bytes(out)


# --------------------------------------------------------------------- cases

def expand(lines, where):
    """Case lines -> (boxes, commands)."""
    boxes, commands = [], []
    stack = [(1, commands)]
    for number, raw in enumerate(lines, 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        words = line.split()
        target = stack[-1][1]
        try:
            if words[0] == "@box":
                values = [float(w) for w in words[2:]]
                if len(values) not in (6, 7):
                    raise ValueError("@box takes an id, a centre, a size and maybe an angle")
                boxes.append((int(words[1]), values[0:3], values[3:6], values[6] if len(values) == 7 else 0.0))
            elif words[0] == "@trace":
                count, ms, ids = int(words[1]), words[2], words[3:]
                for _ in range(count):
                    target.append(f"FRAME {ms}")
                    target.extend(f"BODY {ident}" for ident in ids)
                    target.append("CONTACTS")
            elif words[0] == "@repeat":
                stack.append((int(words[1]), []))
            elif words[0] == "@end":
                if len(stack) == 1:
                    raise ValueError("@end without @repeat")
                count, body = stack.pop()
                stack[-1][1].extend(body * count)
            elif words[0].startswith("@"):
                raise ValueError(f"unknown directive {words[0]}")
            else:
                target.append(line)
        except (ValueError, IndexError) as error:
            raise SystemExit(f"{where}:{number}: {error}")
    if len(stack) != 1:
        raise SystemExit(f"{where}: @repeat without @end")
    return boxes, commands


def run_case(path, sekai, timeout=60.0):
    boxes, commands = expand(path.read_text(encoding="utf-8").splitlines(), path)
    with tempfile.TemporaryDirectory(prefix="physcase-") as work:
        if boxes:
            write_world(Path(work) / "world.sek", boxes)
        process = subprocess.Popen([str(PHYSHOST), str(sekai)], cwd=work, stdin=subprocess.PIPE,
                                   stdout=subprocess.PIPE, text=True, encoding="ascii", errors="replace")
        try:
            process.stdin.write("\n".join(commands + ["QUIT"]) + "\n")
            process.stdin.close()
            replies = process.stdout.read().splitlines()
            process.wait(timeout=timeout)
        finally:
            process.kill()
    if not replies or not replies[0].startswith("READY"):
        raise SystemExit(f"physhost did not start: {replies[:1]}")

    # Pair the commands with their replies. A message box line comes before the
    # reply of the command that raised it; a crash ends the transcript.
    out = [replies[0]]
    cursor = 1
    for command in commands:
        out.append(f"> {command}")
        while cursor < len(replies):
            reply = replies[cursor]
            cursor += 1
            out.append(reply)
            if reply.startswith("CRASH"):
                return out
            if reply.startswith("MSG"):
                continue
            if command.split()[0].upper() in MULTILINE and not reply.startswith(("END", "ERR")):
                continue
            break
        else:
            out.append("!! no reply")
            break
    return out


def select(patterns):
    cases = sorted(CASES_DIR.glob("*.phys"))
    if patterns:
        cases = [c for c in cases if any(fnmatch.fnmatch(c.stem, f"*{p}*") for p in patterns)]
    return cases


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("mode", choices=("run", "verify"))
    parser.add_argument("--sekai", type=Path, default=None, help="the game's Sekai.dll (default: $PHYSHOST_SEKAI)")
    parser.add_argument("-k", "--case", action="append", help="case name pattern (repeatable)")
    parser.add_argument("--print", action="store_true", help="run: print the transcripts, keep the results")
    arguments = parser.parse_args()

    sekai = arguments.sekai or (Path(os.environ["PHYSHOST_SEKAI"]) if os.environ.get("PHYSHOST_SEKAI") else None)
    if not sekai or not sekai.is_file():
        raise SystemExit("no Sekai.dll: pass --sekai or set PHYSHOST_SEKAI")
    if not PHYSHOST.is_file():
        raise SystemExit(f"{PHYSHOST} is missing: run tools/physhost/build.ps1")
    sekai = sekai.resolve()

    failed = 0
    for case in select(arguments.case):
        text = "\n".join(run_case(case, sekai)) + "\n"
        result = RESULTS_DIR / f"{case.stem}.txt"
        if arguments.mode == "verify":
            same = result.is_file() and result.read_text(encoding="ascii") == text
            print(f"{'ok  ' if same else 'DIFF'} {case.stem}")
            failed += not same
        elif arguments.print:
            sys.stdout.write(f"==== {case.stem}\n{text}")
        else:
            RESULTS_DIR.mkdir(exist_ok=True)
            result.write_text(text, encoding="ascii", newline="\n")
            crashed = "CRASH" in text or "!! no reply" in text
            print(f"{'CRASH' if crashed else 'ok   '} {case.stem} ({text.count(chr(10))} lines)")
            failed += crashed
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
