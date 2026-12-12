"""Records what the original physics library does in small, isolated scenarios.

A case is a physhost script with a few directives of its own: cases/*.phys for
Sekai.dll (commands at the top of sekai.cpp) and cases/*.newton for Newton.dll
(newton.cpp). Every command is sent to physhost and written to
results/<case>.txt together with the library's reply, so a result file reads
as a transcript and is the reference to compare a reimplementation against.

    python tools/physhost/physcases.py run --sekai <Sekai.dll> --newton <Newton.dll>
    python tools/physhost/physcases.py run -k hinge --print        # show, keep results
    python tools/physhost/physcases.py verify                      # results still reproduce?

The libraries can also come from $PHYSHOST_SEKAI and $PHYSHOST_NEWTON. They are
the games' own files ("Reksio i Wehikul Czasu/sekai.dll", "Reksio i Kretes w
akcji/Newton.dll") and are not part of this repository. Cases of a library that
was not given are skipped.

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

and in a .newton case:

    @inertia                   the world as Inertia.dll sets it up, called w:
                               solver and friction model 1, size -1000..1000,
                               gravity 0 -9.81 0 and its material groups with
                               every pair's softness, elasticity, friction and
                               contact callback. The groups are named by the
                               index Inertia knows them under: m0 (the default,
                               every dynamic body), m1, m2, m5, m6 and m7 (every
                               static body).
    @body box <name> <mass> <x> <y> <degrees> <sx> <sy> [<sz>]
    @body sphere <name> <mass> <x> <y> <degrees> <radius>
                               a body made the way Inertia.dll makes one, in
                               the Z = 0 plane and turned around Z: collision,
                               body, material group (m0, or m7 for mass 0),
                               mass matrix, matrix, the host's callbacks and,
                               for a dynamic body, the PLANE2D joint. The
                               order of the calls and the moments of inertia
                               are Inertia's (its code at RVA 0x7e80 for the
                               box, 0x9070 for the sphere).
    @step <n> <body>...        n times: UPDATE w 1/60, BODY of every body,
                               CONTACTS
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
LIBRARIES = {".phys": "sekai", ".newton": "newton"}     # case suffix -> the library its script is for
MULTILINE = ("OBJECTS", "BODIES", "CONTACTS", "JOINTS", "SIGS")


def inertia_world():
    """The calls Inertia.dll makes to set its world up (its code at RVA 0x12040 and 0x12170)."""
    lines = ["w = NewtonCreate", "NewtonSetSolverModel w 1", "NewtonSetFrictionModel w 1",
             "NewtonSetWorldSize w -1000 -1000 -1000 1000 1000 1000", "GRAVITY 0 -9.81 0",
             "m0 = NewtonMaterialGetDefaultGroupID w"]
    lines += [f"{name} = NewtonMaterialCreateGroupID w" for name in ("m1", "m2", "m7", "m6", "m5")]
    # (softness, elasticity, collidable); pairs that collide report their contacts.
    pairs = [("m0", "m0", 0.05, 0.2, 1), ("m2", "m2", 0.001, 0, 1), ("m2", "m0", 0.001, 0, 1),
             ("m1", "m1", 0.05, 0.8, 1), ("m1", "m0", 0.05, 0.6, 1), ("m1", "m2", 0.05, 0.01, 1),
             ("m7", "m7", 0.05, 0.4, 0), ("m7", "m0", 0.05, 0.4, 1), ("m7", "m2", 0.001, 0, 1),
             ("m7", "m1", 0.05, 0.8, 1),
             ("m6", "m6", 0.05, 0.4, 0), ("m6", "m0", 0.05, 0.4, 0), ("m6", "m2", 0.05, 0, 0),
             ("m6", "m1", 0.05, 0.8, 0), ("m6", "m7", 0.05, 0.8, 0),
             ("m5", "m5", 0.05, 0, 0), ("m5", "m0", 0.05, 0, 1), ("m5", "m2", 0.05, 0, 1),
             ("m5", "m1", 0.05, 0, 1), ("m5", "m7", 0.05, 0, 0), ("m5", "m6", 0.05, 0, 0)]
    for first, second, softness, elasticity, collidable in pairs:
        pair = f"w {first} {second}"
        callback = "host host host" if collidable else "null null null"
        lines += [f"NewtonMaterialSetDefaultSoftness {pair} {softness}",
                  f"NewtonMaterialSetDefaultElasticity {pair} {elasticity}",
                  f"NewtonMaterialSetDefaultCollidable {pair} {collidable}",
                  f"NewtonMaterialSetDefaultFriction {pair} 1 0.5",
                  f"NewtonMaterialSetCollisionCallback {pair} {callback}"]
    return lines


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


def inertia_body(words):
    shape, name, mass, x, y, degrees = words[1], words[2], *(float(w) for w in words[3:7])
    sizes = [float(w) for w in words[7:]]
    if shape == "box" and len(sizes) in (2, 3):
        sx, sy, sz = (sizes + [1.0])[:3]
        create = f"NewtonCreateBox w {sx:g} {sy:g} {sz:g} null"
        moments = [(sz * sz + sy * sy) * mass / 12, (sz * sz + sx * sx) * mass / 12, (sy * sy + sx * sx) * mass / 12]
    elif shape == "sphere" and len(sizes) == 1:
        create = f"NewtonCreateSphere w {sizes[0]:g} {sizes[0]:g} {sizes[0]:g} null"
        moments = [0.4 * mass * sizes[0] ** 2] * 3
    else:
        raise ValueError("@body is box <name> <mass> <x> <y> <degrees> <sx> <sy> [<sz>] or sphere ... <radius>")
    cos, sin = math.cos(math.radians(degrees)), math.sin(math.radians(degrees))
    matrix = [cos, sin, 0, 0, -sin, cos, 0, 0, 0, 0, 1, 0, x, y, 0, 1]
    lines = [f"{name}.shape = {create}", f"{name} = NewtonCreateBody w {name}.shape",
             f"NewtonReleaseCollision w {name}.shape",
             f"NewtonBodySetMaterialGroupID {name} {'m0' if mass > 0 else 'm7'}",
             f"NewtonBodySetMassMatrix {name} {mass:g} " + " ".join(f"{m:.9g}" for m in moments),
             f"NewtonBodySetMatrix {name} " + " ".join(f"{m:.9g}" for m in matrix),
             f"NewtonBodySetTransformCallback {name} host", f"NewtonBodySetForceAndTorqueCallback {name} host"]
    if mass > 0:
        lines.append(f"{name}.plane = PLANE2D {name}")
    return lines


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
            elif words[0] == "@inertia":
                target.extend(inertia_world())
            elif words[0] == "@body":
                target.extend(inertia_body(words))
            elif words[0] == "@step":
                for _ in range(int(words[1])):
                    target.append("UPDATE w 0.016666668")
                    target.extend(f"BODY {ident}" for ident in words[2:])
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


def run_case(path, library, timeout=60.0):
    boxes, commands = expand(path.read_text(encoding="utf-8").splitlines(), path)
    with tempfile.TemporaryDirectory(prefix="physcase-") as work:
        if boxes:
            write_world(Path(work) / "world.sek", boxes)
        process = subprocess.Popen([str(PHYSHOST), str(library)], cwd=work, stdin=subprocess.PIPE,
                                   stdout=subprocess.PIPE, text=True, encoding="ascii", errors="replace")
        try:
            # communicate() feeds and drains at once; writing everything first would
            # block as soon as the replies fill the pipe.
            script = "\n".join(commands + ["QUIT"]) + "\n"
            replies = process.communicate(script, timeout=timeout)[0].splitlines()
        except subprocess.TimeoutExpired:
            process.kill()
            replies = process.communicate()[0].splitlines() + ["!! timed out"]
    if not replies or not replies[0].startswith(f"READY {LIBRARIES[path.suffix]} "):
        raise SystemExit(f"physhost did not start the {LIBRARIES[path.suffix]} module for {library.name}: {replies[:1]}")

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
    cases = sorted(c for c in CASES_DIR.iterdir() if c.suffix in LIBRARIES)
    if patterns:
        cases = [c for c in cases if any(fnmatch.fnmatch(c.stem, f"*{p}*") for p in patterns)]
    return cases


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("mode", choices=("run", "verify"))
    parser.add_argument("--sekai", type=Path, default=None, help="the game's Sekai.dll (default: $PHYSHOST_SEKAI)")
    parser.add_argument("--newton", type=Path, default=None, help="the game's Newton.dll (default: $PHYSHOST_NEWTON)")
    parser.add_argument("-k", "--case", action="append", help="case name pattern (repeatable)")
    parser.add_argument("--print", action="store_true", help="run: print the transcripts, keep the results")
    arguments = parser.parse_args()

    libraries = {}
    for kind, given in (("sekai", arguments.sekai), ("newton", arguments.newton)):
        path = given or (Path(os.environ[f"PHYSHOST_{kind.upper()}"]) if os.environ.get(f"PHYSHOST_{kind.upper()}") else None)
        if path and not path.is_file():
            raise SystemExit(f"{path} is not a file")
        if path:
            libraries[kind] = path.resolve()
    if not libraries:
        raise SystemExit("no library: pass --sekai / --newton or set PHYSHOST_SEKAI / PHYSHOST_NEWTON")
    if not PHYSHOST.is_file():
        raise SystemExit(f"{PHYSHOST} is missing: run tools/physhost/build.ps1")

    failed = 0
    for case in select(arguments.case):
        library = libraries.get(LIBRARIES[case.suffix])
        if not library:
            print(f"skip  {case.stem} (no {LIBRARIES[case.suffix]} library)")
            continue
        text = "\n".join(run_case(case, library)) + "\n"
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
