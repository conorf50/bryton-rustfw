#!/usr/bin/env python3
"""Turns the pixel font (tools/pixel_font.py) into src/ui/fonts.rs: 4 bits of coverage per pixel, each glyph cropped
to its ink. Also the ROBOTO set (the FONT setting): Roboto Mono Medium (tools/fonts/, SIL Open Font License 1.1,
copyright 2015 The Roboto Mono Project Authors, https://github.com/googlefonts/robotomono) anti-aliased by PIL into
the pixel font's own cell at each scale 2 to 8. The cap height fills the pixel font's 7 rows. One horizontal scale
puts the font's own advance, side bearings included, into the first 5 columns; the last column stays blank, so the
layouts that count on it stay true. Drawn 1:1. Glyphs the font lacks (the cue arrows) have advance 0 and are drawn
with the pixel font. The output is committed, so a build needs neither this script nor PIL. Run it again after
changing a font:

    python3 tools/font.py
"""
import argparse, math, subprocess, sys
from pathlib import Path
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
FIRST, LAST = 0x20, 0x7e     # printable ASCII; anything else is drawn as '?'

# (Rust name, what it is for, glyphs): PIXEL is this project's own (tools/pixel_font.py); ROBOTO<n> is the FONT
# setting's, one for each scale n the UI draws at.
def fonts():
    yield 'PIXEL', 'the UI: 5 x 7 dot matrix, drawn scaled like Ferris', pixel_glyphs()
    for n in SMOOTH_SCALES:
        yield f'ROBOTO{n}', f'the UI at scale {n} in Roboto Mono Medium (FONT = ROBOTO), drawn 1:1', smooth_glyphs(ROBOTO_TTF, n)


def pixel_glyphs():
    """The glyphs of the pixel font: coverage is 0 or 15. Returns (line height, baseline, glyph cells)."""
    from pixel_font import GLYPHS, ADVANCE, HEIGHT, BASELINE, EXTRA
    out = []
    for code in [*range(FIRST, LAST + 1), *map(ord, EXTRA)]:
        rows = GLYPHS[chr(code)].split()
        assert all(len(r) == 5 for r in rows) and len(rows) in (7, 8, 9), repr(chr(code))
        img = Image.new('L', (ADVANCE, HEIGHT), 0)
        for y, r in enumerate(rows):
            for x, c in enumerate(r):
                if c == '#':
                    img.putpixel((x, y), 255)
        out.append(cell(code, ADVANCE, img))
    return HEIGHT, BASELINE, out


ROBOTO_TTF = Path(__file__).resolve().parent / 'fonts' / 'RobotoMono-Medium.ttf'
SMOOTH_SCALES = range(2, 9)
SUP = 4            # drawn this many times larger, then scaled down: the squeeze keeps the side bearings
# from scale 5 only what a value shows (digits, capitals, punctuation): lower case would add 250 KB
BIG_SCALE, BIG_CHARS = 5, "0123456789.:-+/%' ABCDEFGHIJKLMNOPQRSTUVWXYZ"


def cap_px(ttf, scale):
    """Largest integer size whose H fits the pixel font's 7 rows at `scale`. Hinting, so not one em for every scale."""
    from PIL import ImageFont
    target = 7 * scale
    best = 1
    for px in range(1, target * 4):
        bb = ImageFont.truetype(str(ttf), px).getbbox('H', anchor='ls')
        if bb[3] - bb[1] <= target:
            best = px
        else:
            break
    return best


def smooth_glyphs(ttf, scale):
    """Cells of 6s x 10s. Baseline 7s from the top (the pixel font's), so a pixel glyph on the same line sits with
    it. The advance, side bearings included, is scaled into the first 5s columns; the last column stays blank."""
    from PIL import ImageDraw, ImageFont
    from pixel_font import ADVANCE, HEIGHT, BASELINE, EXTRA
    cell_w, cell_h, base, slot = ADVANCE * scale, HEIGHT * scale, BASELINE * scale, 5 * scale
    font = ImageFont.truetype(str(ttf), cap_px(ttf, scale) * SUP)
    adv_px = max(1, math.ceil(font.getlength('0')))
    pad = 8 * SUP
    out = []
    for code in [*range(FIRST, LAST + 1), *map(ord, EXTRA)]:
        if not FIRST <= code <= LAST or (scale >= BIG_SCALE and chr(code) not in BIG_CHARS):
            out.append((code, 0, 0, 0, 0, 0, []))    # advance 0: not in this font, the pixel font draws it
            continue
        big = Image.new('L', (pad + adv_px + pad, cell_h * SUP), 0)
        # pen at x = pad, baseline at 7s in the final cell; a '$' or '(' past the cell is clipped by the crop
        ImageDraw.Draw(big).text((pad, base * SUP), chr(code), 255, font=font, anchor='ls')
        fitted = big.crop((pad, 0, pad + adv_px, cell_h * SUP)).resize((slot, cell_h), Image.LANCZOS)
        img = Image.new('L', (cell_w, cell_h), 0)
        img.paste(fitted, (0, 0))
        out.append(cell(code, cell_w, img))
    return cell_h, base, out


def cell(code, advance, img):
    """One glyph cell image cropped to its ink: (code, advance, x, y, w, h, coverage 0..15 row by row)."""
    x0, y0, x1, y1 = img.getbbox() or (0, 0, 0, 0)
    px = [(img.getpixel((x, y)) * 15 + 127) // 255 for y in range(y0, y1) for x in range(x0, x1)]
    return (code, advance, x0, y0, x1 - x0, y1 - y0, px)


def main():
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    ap = argparse.ArgumentParser(description='Writes the pixel and smooth fonts as Rust.')
    ap.add_argument('-o', metavar='PATH', default=str(ROOT / 'src' / 'ui' / 'fonts.rs'), help='the file to write')
    args = ap.parse_args()
    lines = ['//! Generated by tools/font.py: do not edit. PIXEL is this project\'s own, drawn in tools/pixel_font.py; ROBOTO2 to',
             '//! ROBOTO8 are Roboto Mono Medium (SIL OFL 1.1, copyright 2015 The Roboto Mono Project Authors,',
             '//! <https://github.com/googlefonts/robotomono>, licence in tools/fonts/RobotoMono-OFL.txt) in the same cells.',
             '',
             'use crate::text::{Face, Font, Glyph};',
             '']
    total = 0
    for name, what, (height, ascent, gs) in fonts():
        data, table = bytearray(), []
        for code, advance, x, y, w, h, px in gs:
            at = len(data)
            px = px + [0] * (len(px) % 2)
            data += bytes(px[i] << 4 | px[i + 1] for i in range(0, len(px), 2))
            glyph = f'Glyph {{ advance: {advance}, x: {x}, y: {y}, w: {w}, h: {h}, at: {at} }}'
            table.append(f'    {glyph}, // {chr(code)!r}')
        total += len(data) + 8 * len(gs)
        lines += [f'/// Font for {what}: {height} px per line, baseline {ascent} px from the top.',
                  f'pub static {name}: Font =',
                  f'    Font {{ height: {height}, glyphs: &{name}_GLYPHS, alpha: &{name}_ALPHA }};',
                  '',
                  f'static {name}_GLYPHS: [Glyph; {len(gs)}] = [',
                  *table,
                  '];',
                  '',
                  f'static {name}_ALPHA: [u8; {len(data)}] = [']
        for i in range(0, len(data), 24):
            lines.append('    ' + ' '.join(f'0x{b:02x},' for b in data[i:i + 24]))
        lines += ['];', '']
    lines += ['/// The smooth font of `face` for text the pixel font draws at `scale` (the same cell, drawn 1:1), if there is one:',
              '/// the pixel face and scale 1 have none.',
              'pub fn smooth(face: Face, scale: u32) -> Option<&\'static Font> {',
              '    match (face, scale) {',
              *[f'        (Face::Barlow, {n}) => Some(&ROBOTO{n}),' for n in SMOOTH_SCALES],
              '        _ => None,',
              '    }',
              '}', '']
    out = Path(args.o)
    out.write_text('\n'.join(lines))
    subprocess.run(['rustfmt', '--edition', '2024', '--config-path', str(ROOT / 'rustfmt.toml'), str(out)], check=True)
    print(f'src/ui/fonts.rs: {1 + len(SMOOTH_SCALES)} fonts, about {total} B in the image')


if __name__ == '__main__':
    sys.exit(main())
