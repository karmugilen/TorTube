#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.11"
# dependencies = ["pillow"]
# ///
"""Builds the README graphics in docs/images/readme/.

  specs       the numbers, in terminal boxes
  mesh        animated explainer: a search passes from phone to phone
  engine      animated diagram of swarm -> engine -> player
  tour.gif    animated tour made from the store screenshots
  tour.png    still of the tour, for readers who prefer reduced motion

The first three are text, see textpics.py, each with a -dark and a -light SVG.
Made elsewhere: the night scene (night.py) and the title, hero-*.svg (banner.mjs).

Run: uv run scripts/readme-graphics/build.py [specs mesh engine tour]
The GIF needs gifski, and JetBrains Mono Bold or README_FONT.
"""

import os
import random
import subprocess
import sys
import tempfile
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

from textpics import Grid, big, save

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "docs/images/readme"
FONT = os.environ.get("README_FONT", "/usr/share/fonts/TTF/JetBrainsMonoNerdFont-Bold.ttf")

A0, A1, AV, A4 = big("0"), big("100"), big("v1+v2"), big("4x")


def specs(f):
    g = Grid(88, 28)

    def tile(x, y, w, t, art, l1, l2, off):
        g.box(x, y, w, 13, t)
        g.art(x + 3, y + 2, art, glint=f - off if f >= off else None)
        g.put(x + 3, y + 9, l1, "i")
        g.put(x + 3, y + 10, l2, "m")

    tile(0, 0, 36, "servers", A0, "No central catalog.", "No ads. No account.", 0)
    tile(38, 0, 50, "megabytes", A1, "The most your search catalog can take.", "Oldest entries leave first.", 8)
    tile(0, 14, 54, "protocol", AV, "BitTorrent, old and new.", "Plus WebTorrent peers and IPv6 hole punching.", 4)
    tile(56, 14, 32, "speed", A4, "Hold. Slide. Faster.", "From 0.25x to 4x.", 24)
    return g


def draw_specs():
    save(OUT, "specs", 88, 27, 64, 4.8, specs, "Zero central servers. A search catalog of at most 100 MB. BitTorrent v1 and v2. Playback speed from 0.25 to 4 times.", 63)


def mesh(f):
    g = Grid(88, 21)
    g.box(0, 0, 88, 21, "how search works")
    q = "big buck bunny"
    typed = q[: max(0, f - 2) // 2]
    ask, back, done = 34, 54, 76  # frames: question leaves, answers return, list ready

    def phone(x, y, name, lines, k="d", tk="p"):
        g.box(x, y, 20, 6, name, k, tk)
        for n, (l, kk) in enumerate(lines):
            g.put(x + 2, y + 2 + n, l, kk)

    phone(4, 7, "you", [("> " + typed + ("▌" if f % 8 < 4 and f < ask else ""), "i"),
        ("asking..." if ask <= f < done else "3 found" if f >= done else "", "o" if f >= done else "m")], "g", "o")
    near = [(38, 2, "a phone", 40), (38, 12, "a phone", 42), (64, 7, "further away", 48)]
    for x, y, name, at in near:
        lit = f >= at
        phone(x, y, name, [("its own catalog" if name[0] == "a" else "asked by both", "m"), ("▲ 1 match" if lit else "", "o")], "d")
    wires = [([(x, 5, "─") for x in range(29, 38)], (26, 5, "╭──"), 0), ([(x, 14, "─") for x in range(29, 38)], (26, 14, "╰──"), 2)]
    for n, (path, (cx, cy, ch), off) in enumerate(wires):
        g.put(cx, cy, ch, "d")
        y0, y1 = (6, 9) if cy == 5 else (11, 14)
        for y in range(y0, y1):
            g.put(26, y, "│", "d")
        full = path
        for i, (x, y, c) in enumerate(full):
            on = None
            if ask <= f < back:
                on = (i - f + off) % 6 == 0 and "p"
            elif back <= f < done:
                on = (i + f + off) % 6 == 0 and "o"
            g.put(x, y, "●" if on else c, on or "d")
    g.put(24, 9, "──┤", "d")
    g.put(26, 10, "│", "d")
    for y, ch, rng in ((5, "╮", range(6, 9)), (14, "╯", range(11, 14))):
        for i, x in enumerate(range(58, 61)):
            on = (ask + 6 <= f < back and (i - f) % 6 == 0 and "p") or (back <= f < done and (i + f) % 6 == 0 and "o")
            g.put(x, y, "●" if on else "─", on or "d")
        g.put(61, y, ch, "d")
        for yy in rng:
            g.put(61, yy, "│", "d")
    g.put(61, 9, "├──", "d")
    g.put(61, 10, "│", "d")
    words = "Type a name." if f < ask else "Your question goes from phone to phone." if f < back else "Matches come back to you." if f < done else "Tap one, and it plays."
    g.put(4, 18, words, "i")
    return g


def draw_mesh():
    save(OUT, "mesh", 88, 21, 104, 10.4, mesh, "You search, the question passes from phone to phone, and matches come back. No server keeps the list.", 100)


def engine(f):
    g = Grid(88, 23)

    def bx(x, y, w, t, ls, k="d", tk="o"):
        g.box(x, y, w, len(ls) + 2, t, k, tk)
        for i, l in enumerate(ls):
            g.put(x + (w - len(l)) // 2, y + 1 + i, l, "m" if k == "d" else "i")

    def flow(path, k, off=0):
        for i, (x, y, ch) in enumerate(path):
            on = (i - f + off) % 8 == 0
            g.put(x, y, "●" if on else ch, k if on else "d")

    bx(29, 0, 30, "tortube app", ["search mesh, player, UI"])
    bx(0, 9, 24, "swarm", ["", "TCP uTP WebRTC", "DHT PEX LSD", "BitTorrent v1 + v2", ""])
    bx(33, 8, 25, "rust engine", ["", "playhead first", "", "checks every piece", "", "punches through NAT", ""], "g", "p")
    bx(67, 4, 21, "built-in player", ["mpv and FFmpeg,", "inside the app"])
    bx(67, 17, 21, "storage", ["your folder, or", "a bounded RAM cache"])
    flow([(x, 12, "─") for x in range(25, 32)], "o")
    flow([(44, y, "│") for y in range(3, 8)], "p")
    g.put(46, 5, "JNI", "m")
    flow([(x, 10, "─") for x in range(59, 77)] + [(77, 10, "╯")] + [(77, y, "│") for y in range(9, 7, -1)], "o")
    flow([(x, 14, "─") for x in range(59, 77)] + [(77, 14, "╮")] + [(77, y, "│") for y in range(15, 17)], "p", 3)
    return g


def draw_engine():
    save(
        OUT,
        "engine",
        88,
        21,
        8,
        1.0,
        engine,
        "The swarm feeds the Rust engine, which streams to the built-in player and writes to storage or RAM. The Android app controls the engine over JNI.",
        0,
    )


# ----------------------------------------------------------------------- tour

SCENES = [  # screenshot, headline, detail
    ("1", "Search together.", "Results come from other people's phones, not a server."),
    ("4", "Press play.", "It streams while it downloads."),
    ("3", "Pick up where you stopped.", "Every video remembers its place."),
    ("2", "Or bring your own.", "Paste a magnet or open a .torrent file."),
    ("5", "Your choice.", "Turn community search on or off any time."),
]


FPS = 20
ease = lambda t: t * t * (3 - 2 * t)


def write_gif(name, frames, quality):
    """frames: (image, how many ticks it stays). gifski merges the repeats."""
    with tempfile.TemporaryDirectory() as tmp:
        paths = []
        for im, ticks in frames:
            path = f"{tmp}/{len(paths):05}.png"
            im.save(path, compress_level=1)
            paths.append(path)
            for _ in range(ticks - 1):
                link = f"{tmp}/{len(paths):05}.png"
                os.link(path, link)
                paths.append(link)
        subprocess.run(["gifski", "--quiet", "--fps", str(FPS), "--quality", str(quality), "-o", str(OUT / name), *paths], check=True)
    print(f"{name}: {len(paths) / FPS:.1f} s, {(OUT / name).stat().st_size / 1024:.0f} KB")


def tour():
    """The captures as a line of phones that glides past, one headline each."""
    w, h, pw, bezel, radius, top, spacing = 960, 760, 330, 10, 40, 216, 440

    phones = []
    for n, *_ in SCENES:
        shot = Image.open(ROOT / f"fastlane/metadata/android/en-US/images/phoneScreenshots/{n}.png").convert("RGB")
        ph = round(pw * shot.height / shot.width)
        fw, fh = (pw + 2 * bezel) * 2, (ph + 2 * bezel) * 2
        frame = Image.new("RGB", (fw, fh))
        d = ImageDraw.Draw(frame)
        # Brushed metal rim, dark bezel, then the screen.
        d.rounded_rectangle((0, 0, fw - 1, fh - 1), radius * 2, fill=(142, 142, 147))
        d.rounded_rectangle((3, 3, fw - 4, fh - 4), radius * 2 - 3, fill=(58, 58, 60))
        d.rounded_rectangle((7, 7, fw - 8, fh - 8), radius * 2 - 7, fill=(0, 0, 0))
        mask = Image.new("L", (pw * 2, ph * 2))
        ImageDraw.Draw(mask).rounded_rectangle((0, 0, pw * 2 - 1, ph * 2 - 1), (radius - bezel) * 2, fill=255)
        frame.paste(shot.resize((pw * 2, ph * 2), Image.LANCZOS), (bezel * 2, bezel * 2), mask)
        phones.append(frame.resize((fw // 2, fh // 2), Image.LANCZOS).crop((0, 0, fw // 2, h - top)))

    # A field of characters, brightest behind the phone in front.
    bg, rnd, small_type = Image.new("RGB", (w, h), "#0d1117"), random.Random(3), ImageFont.truetype(FONT, 15)
    d = ImageDraw.Draw(bg)
    for y in range(0, h, 20):
        for x in range(0, w, 12):
            v = max(0, 1 - (((x - w / 2) ** 2 + (y - 470) ** 2) / 330**2) ** 0.5)
            if rnd.random() < 0.25 + v:
                c = ".,-~:;=!*#$@"[min(11, int((v * 1.5 + rnd.random() * 0.12) * 11))]
                d.text((x, y), c, font=small_type, fill=tuple(int(13 + k * (0.16 + 0.55 * v)) for k in (120, 158, 214)))
    outline = Image.new("L", (phones[0].width * 2, 1600))
    ImageDraw.Draw(outline).rounded_rectangle((0, 0, outline.width - 1, 1599), radius * 2, fill=255)
    outline = outline.resize((phones[0].width, 800), Image.LANCZOS).crop((0, 0, phones[0].width, phones[0].height))

    big, small = ImageFont.truetype(FONT, 50), ImageFont.truetype(FONT, 20)

    def view(pos, words, strength=1.0):
        f = bg.copy()
        for k in range(-1, len(SCENES) + 2):
            away = min(1.0, abs(k - pos))
            x = round(w / 2 + (k - pos) * spacing - phones[0].width / 2)
            if -phones[0].width < x < w:
                im = phones[k % len(SCENES)]
                f.paste(Image.blend(im, Image.new("RGB", im.size, "#0d1117"), 0.72 * away), (x, top), outline)
        d = ImageDraw.Draw(layer := Image.new("RGBA", (w, h)))
        shade = lambda c: (*c, round(255 * strength))
        d.text((w / 2, 96), SCENES[words][1], font=big, fill=shade((240, 176, 58)), anchor="ms")
        d.text((w / 2, 146), SCENES[words][2], font=small, fill=shade((139, 148, 158)), anchor="ms")
        f.paste(layer, (0, 0), layer)
        return f

    frames, steps = [], 15
    for s in range(len(SCENES)):
        frames.append((view(s, s), 46))
        for k in range(1, steps):
            t = k / steps
            words, strength = (s, max(0, 1 - t * 3)) if t < 0.5 else ((s + 1) % len(SCENES), max(0, t * 3 - 2))
            frames.append((view(s + ease(t), words, strength), 1))
    OUT.mkdir(parents=True, exist_ok=True)
    write_gif("tour.gif", frames, 60)
    view(1, 1).save(OUT / "tour.png", optimize=True)


if __name__ == "__main__":
    jobs = {"specs": draw_specs, "mesh": draw_mesh, "engine": draw_engine, "tour": tour}
    for name in sys.argv[1:] or jobs:
        jobs[name]()
