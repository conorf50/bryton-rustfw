#!/usr/bin/env python3
"""Generates src/ui/fonts.rs from Barlow Semi Condensed Bold, Regular, and Italic (tools/fonts/, SIL Open Font License 1.1,
copyright 2017 The Barlow Project Authors, https://github.com/jpt/barlow; TTF and licence from
https://github.com/google/fonts/tree/main/ofl/barlowsemicondensed).

Each scale 1 to 8 is rasterized 1:1 with 4 bits of coverage per pixel and cropped to its ink.
- Proportional advances from the TTF so narrow glyphs ('i', 'l', '.') sit closer than wide ones ('W', 'M').
- Tabular digits ('0'..'9'): all digits share the widest digit's advance so live ride values never jitter.
- Non-ASCII support on scales 2 to 4: Latin-1 Supplement (0xA0..=0xFF), supported Latin Extended-A
  (0x100..=0x17F), and common punctuation symbols (en/em dashes, curly quotes, bullet, ellipsis, euro).
- Cue arrows (control codes 0x01..=0x0a) are rasterized from tools/pixel_font.py at every scale.
- Scales 5 to 8 contain BIG_CHARS only (digits, capitals, basic punctuation, degree sign) to keep the
  firmware image small.

The output is committed, so a build needs neither this script nor PIL. Run it again after changing the font:

    python3 tools/font.py
"""
import argparse, math, subprocess, sys
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parent.parent
FIRST, LAST = 0x20, 0x7e     # printable ASCII; unsupported characters are drawn as '?'

FONTS_DIR = Path(__file__).resolve().parent / 'fonts'
BARLOW_TTF = FONTS_DIR / 'BarlowSemiCondensed-Bold.ttf'
REGULAR_TTF = FONTS_DIR / 'BarlowSemiCondensed-Regular.ttf'
ITALIC_TTF = FONTS_DIR / 'BarlowSemiCondensed-Italic.ttf'
SMOOTH_EM = 8.5              # px per em per unit of scale: keeps diacritics and descenders in the 10*s cell
HEIGHT = 10                  # line height per unit of scale (matches existing UI vertical layouts)
BASELINE = 8                 # baseline from top per unit of scale
SCALES = range(1, 9)
# From scale 5 only what a big numeric/label value shows: full lowercase/Latin would add hundreds of KB.
BIG_SCALE, BIG_CHARS = 5, "0123456789.:-+/%'° ABCDEFGHIJKLMNOPQRSTUVWXYZ"

# Common punctuation symbols outside Latin-1 / Latin Ext-A (en dash, em dash, curly quotes, bullet, ellipsis, euro).
EXTRA_SYMBOLS = [0x2013, 0x2014, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2026, 0x20AC]


def unicode_extras(ttf_path):
    """Sorted Unicode codepoints > 0x7e that the TTF actually provides (skips .notdef)."""
    font = ImageFont.truetype(str(ttf_path), 20)

    def render(ch):
        img = Image.new('L', (48, 48), 0)
        ImageDraw.Draw(img).text((12, 34), ch, 255, font=font, anchor='ls')
        return img.tobytes()

    notdef = render('\uffff')
    candidates = [*range(0xA0, 0x100), *range(0x100, 0x180), *EXTRA_SYMBOLS]
    out = []
    for cp in candidates:
        if cp == 0xA0 or render(chr(cp)) != notdef:
            out.append(cp)
    return sorted(out)


def arrow_cell(code, scale):
    """Rasterize one cue arrow glyph from tools/pixel_font.py scaled cleanly to `scale`."""
    from pixel_font import GLYPHS, ADVANCE, BASELINE as PX_BASE
    rows = GLYPHS[chr(code)].split()
    w, h = ADVANCE * scale, HEIGHT * scale
    # Align the 7-row arrow near the middle-top of the cell, matching the cap height.
    y_off = max(0, BASELINE * scale - PX_BASE * scale)
    img = Image.new('L', (w, h), 0)
    for y, r in enumerate(rows):
        for x, c in enumerate(r):
            if c == '#':
                for dy in range(scale):
                    for dx in range(scale):
                        px, py = x * scale + dx, y_off + y * scale + dy
                        if 0 <= px < w and 0 <= py < h:
                            img.putpixel((px, py), 255)
    return cell(code, w, img)


def barlow_glyphs(ttf_path, scale, extras):
    """Proportional Barlow glyphs for one scale. Returns (height, baseline, extra_codes, glyph cells)."""
    from pixel_font import EXTRA
    font = ImageFont.truetype(str(ttf_path), SMOOTH_EM * scale)
    h, base = HEIGHT * scale, BASELINE * scale
    tab_adv = max(math.ceil(font.getlength(d)) for d in '0123456789')
    use_extras = extras if 2 <= scale < BIG_SCALE else []
    extra_codes = use_extras
    # Slot order matches src/ui/text.rs Font::glyph:
    #   0x20..=0x7e (95), then cue arrows 0x01..=0x0a (10), then extra_codes.
    out = []
    for code in [*range(FIRST, LAST + 1), *map(ord, EXTRA), *use_extras]:
        if 1 <= code < 0x20:
            out.append(arrow_cell(code, scale))
            continue
        ch = chr(code)
        if scale >= BIG_SCALE and ch not in BIG_CHARS:
            out.append((code, 0, 0, 0, 0, 0, []))
            continue
        if ch in (' ', '\u00a0'):
            adv = max(1, round(font.getlength(' ')))
            out.append((code, adv, 0, 0, 0, 0, []))
            continue
        pad = max(8, 2 * h)
        big = Image.new('L', (pad * 3, 3 * h), 0)
        ImageDraw.Draw(big).text((pad, h), ch, 255, font=font, anchor='ls')
        box = big.getbbox()
        raw_adv = max(1, math.ceil(font.getlength(ch)))
        is_digit = '0' <= ch <= '9'
        adv = tab_adv if is_digit else raw_adv
        if not box:
            out.append((code, adv, 0, 0, 0, 0, []))
            continue
        glyph = big.crop(box)
        if is_digit:
            x = max(0, (tab_adv - glyph.width) // 2)
        else:
            x = max(0, box[0] - pad)
        y = box[1] - h + base
        # Keep tall diacritics (e.g. 'Å') and deep descenders inside the cell without clipping off the ink.
        if y + glyph.height > h:
            y = h - glyph.height
        if y < 0:
            y = 0
        if glyph.height > h:
            glyph = glyph.crop((0, 0, glyph.width, h))
        adv = max(adv, x + glyph.width)
        # Keep glyph advance within u8 (255).
        if adv > 255:
            adv = 255
        img = Image.new('L', (adv, h), 0)
        img.paste(glyph, (x, y))
        out.append(cell(code, adv, img))
    return h, base, extra_codes, out


def cell(code, advance, img):
    """One glyph cell image cropped to its ink: (code, advance, x, y, w, h, coverage 0..15 row by row)."""
    x0, y0, x1, y1 = img.getbbox() or (0, 0, 0, 0)
    px = [(img.getpixel((x, y)) * 15 + 127) // 255 for y in range(y0, y1) for x in range(x0, x1)]
    return (code, advance, x0, y0, x1 - x0, y1 - y0, px)


def code_comment(code):
    if 0x20 <= code <= 0x7e:
        return repr(chr(code))
    if 1 <= code < 0x20:
        return f"'\\x{code:02x}'"
    return f"U+{code:04X}"


def main():
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    ap = argparse.ArgumentParser(description='Writes the proportional Barlow font as Rust.')
    ap.add_argument('-o', metavar='PATH', default=str(ROOT / 'src' / 'ui' / 'fonts.rs'), help='the file to write')
    args = ap.parse_args()
    extras = unicode_extras(BARLOW_TTF)
    lines = [
        '//! Generated by tools/font.py: do not edit. Barlow Semi Condensed Bold (base), Regular, and Italic',
        '//! (SIL OFL 1.1, copyright 2017 The Barlow Project Authors, <https://github.com/jpt/barlow>, licence in',
        '//! tools/fonts/OFL.txt) rasterized 1:1 with proportional advances, tabular digits, cue arrows from',
        '//! tools/pixel_font.py, and Latin-1 / Latin Extended-A.',
        '',
        'use crate::text::{Font, Glyph, Weight};',
        '',
        f'static EXTRA_CODES: [u16; {len(extras)}] = [',
    ]
    for i in range(0, len(extras), 12):
        lines.append('    ' + ' '.join(f'0x{c:04x},' for c in extras[i:i + 12]))
    lines += ['];', '']

    families = [
        ('BARLOW', 'Bold', BARLOW_TTF, SCALES),
        ('REGULAR', 'Regular', REGULAR_TTF, range(1, 5)),
        ('ITALIC', 'Italic', ITALIC_TTF, range(2, 4)),
    ]
    total = len(extras) * 2
    for prefix, label, ttf_path, scales in families:
        for n in scales:
            name = f'{prefix}{n}'
            height, ascent, extra_codes, gs = barlow_glyphs(ttf_path, n, extras)
            codes_ref = '&EXTRA_CODES' if extra_codes else '&[]'
            data, table = bytearray(), []
            for code, advance, x, y, w, h, px in gs:
                at = len(data)
                px = px + [0] * (len(px) % 2)
                data += bytes(px[i] << 4 | px[i + 1] for i in range(0, len(px), 2))
                glyph = f'Glyph {{ advance: {advance}, x: {x}, y: {y}, w: {w}, h: {h}, at: {at} }}'
                table.append(f'    {glyph}, // {code_comment(code)}')
            total += len(data) + 8 * len(gs)
            lines += [
                f'/// Barlow Semi Condensed {label} at scale {n}, drawn 1:1: {height} px per line, baseline {ascent} px from the top.',
                f'pub static {name}: Font = Font {{ height: {height}, glyphs: &{name}_GLYPHS, extra_codes: {codes_ref}, alpha: &{name}_ALPHA }};',
                '',
                f'static {name}_GLYPHS: [Glyph; {len(gs)}] = [',
                *table,
                '];',
                '',
                f'static {name}_ALPHA: [u8; {len(data)}] = [',
            ]
            for i in range(0, len(data), 24):
                lines.append('    ' + ' '.join(f'0x{b:02x},' for b in data[i:i + 24]))
            lines += ['];', '']

    lines += [
        '/// The font for text with `weight` at `scale` (1..=8), drawn 1:1.',
        '/// Falls back to Bold for scales where a secondary weight is not bundled.',
        'pub fn for_style(weight: Weight, scale: u32) -> &\'static Font {',
        '    match (weight, scale) {',
        '        (Weight::Regular, 1) => &REGULAR1,',
        '        (Weight::Regular, 2) => &REGULAR2,',
        '        (Weight::Regular, 3) => &REGULAR3,',
        '        (Weight::Regular, 4) => &REGULAR4,',
        '        (Weight::Italic, 2) => &ITALIC2,',
        '        (Weight::Italic, 3) => &ITALIC3,',
        '        (_, 1) => &BARLOW1,',
        '        (_, 2) => &BARLOW2,',
        '        (_, 3) => &BARLOW3,',
        '        (_, 4) => &BARLOW4,',
        '        (_, 5) => &BARLOW5,',
        '        (_, 6) => &BARLOW6,',
        '        (_, 7) => &BARLOW7,',
        '        _ => &BARLOW8,',
        '    }',
        '}',
        '',
        '/// The base font (Bold) for text at `scale` (1..=8), drawn 1:1.',
        'pub fn for_scale(scale: u32) -> &\'static Font {',
        '    for_style(Weight::Bold, scale)',
        '}',
        '',
    ]
    out = Path(args.o)
    out.write_text('\n'.join(lines))
    rustfmt = 'rustfmt'
    subprocess.run([rustfmt, '--edition', '2024', '--config-path', str(ROOT / 'rustfmt.toml'), str(out)], check=True)
    print(f'src/ui/fonts.rs: {len(SCALES)} scales ({len(extras)} extra Unicode glyphs), about {total} B in the image')


if __name__ == '__main__':
    sys.exit(main())
