"""Builds the small animations, images and sounds the crosscheck cases describe.

A case lists them under `media."NAME.EXT"`; the extension picks the format. They are made
here, so the repository needs no assets of the games, and the manifest carries the bytes, so
the emulator replays exactly the files the engines got.

    [defaults.media."KOG.ANN"]
    fps = 10
    images = [[8, 4, 30, 20], [8, 4, 32, 20]]              # width, height, x, y
    events = [{ name = "TALK", frames = [0, 1, 0] }]       # numbers of images
        # optional per event: offsets = [[x, y], ...] and names = ["...", ...], one per frame,
        # loop = [first, last, count], flags = 0x80000

    [defaults.media."PIC.IMG"]
    image = [8, 4, 30, 20]

    [defaults.media."LINE.WAV"]
    ms = 300

The left half of every image is opaque, the right half transparent.
"""
import struct


def pixels(width: int, height: int, shade: int) -> tuple[bytes, bytes]:
    color = struct.pack("<H", 0xF800 >> (shade % 5)) * (width * height)
    alpha = bytes(255 if x < width // 2 else 0 for _ in range(height) for x in range(width))
    return color, alpha


def fixed(text: str, size: int) -> bytes:
    data = text.encode("cp1250")
    if len(data) >= size:
        raise ValueError(f"{text!r} does not fit in {size} bytes")
    return data.ljust(size, b"\0")


def animation(spec: dict) -> bytes:
    images, events = spec["images"], spec["events"]
    author = b"crosscheck\0"
    # Constants without a comment are the values the games' own files have there.
    out = [b"NVP\0", struct.pack("<3H13sI4xB12xI", len(images), 16, len(events), b"", spec.get("fps", 16), 255, len(author)),
           author, struct.pack("<I", 0)]
    for event in events:
        frames = event["frames"]
        first, last, count = event.get("loop", (0, 0, 0))
        out.append(fixed(event["name"], 32) + struct.pack("<H4x4HIIB12x", len(frames), first, last, count, 0, 16, event.get("flags", 0), 255))
        out.append(struct.pack(f"<{len(frames)}H", *frames))
        offsets = event.get("offsets", [(0, 0)] * len(frames))
        names = event.get("names", [f"{event['name']}_{i + 1}" for i in range(len(frames))])
        for (x, y), name in zip(offsets, names, strict=True):
            text = name.encode("cp1250") + b"\0"
            out.append(struct.pack("<4s4xhhiI4xB5xI", b"\x60\x7d\x55\x00", x, y, -1, 0, 255, len(text)) + text)
    data = [pixels(w, h, i) for i, (w, h, _, _) in enumerate(images)]
    for i, (width, height, x, y) in enumerate(images):
        color, alpha = data[i]
        out.append(struct.pack("<HHhhHI", width, height, x, y, 0, len(color)) + struct.pack("<I10xI", 4, len(alpha)) + fixed(f"IMAGE_{i + 1}", 20))
    out += [part for pair in data for part in pair]
    return b"".join(out)


def picture(spec: dict) -> bytes:
    width, height, x, y = spec["image"]
    color, alpha = pixels(width, height, 0)
    return b"PIK\0" + struct.pack("<9I", width, height, 16, len(color), 0, 0, len(alpha), x, y) + color + alpha


def sound(spec: dict) -> bytes:
    """A square wave, 16-bit mono at 22050 Hz, the format of the games' own sounds."""
    rate = 22050
    samples = rate * spec["ms"] // 1000
    data = b"".join(struct.pack("<h", 6000 if i // 25 % 2 else -6000) for i in range(samples))
    return b"RIFF" + struct.pack("<I", 36 + len(data)) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16) \
        + b"data" + struct.pack("<I", len(data)) + data


FORMATS = {"ANN": animation, "IMG": picture, "WAV": sound}


def build(name: str, spec: dict) -> bytes:
    extension = name.rpartition(".")[2].upper()
    if extension not in FORMATS:
        raise ValueError(f"{name}: no generator for .{extension}")
    return FORMATS[extension](spec)
