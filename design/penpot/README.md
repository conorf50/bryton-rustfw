# bryton-rustfw UI kit for Penpot

This folder holds the fonts, design tokens, reference screenshots, and hardware constraints needed to design or iterate on `bryton-rustfw` screens in Penpot.

## Contents

- `tokens.json`: W3C Design Tokens file with the three built-in RGB565 themes (`dark`, `outdoor`, `light`) converted to `#RRGGBB`, layout dimensions, and font scales.
- `fonts/`: `BarlowSemiCondensed-Bold.ttf`, `BarlowSemiCondensed-Regular.ttf`, `BarlowSemiCondensed-Italic.ttf`, and `OFL.txt`.
- `screens/`: 42 current simulator screenshots exported as PNG at exact panel resolution (**240 × 320 px**).

## Importing into Penpot

1. **Upload the fonts** (Team → Fonts → Upload):
   - `fonts/BarlowSemiCondensed-Bold.ttf`
   - `fonts/BarlowSemiCondensed-Regular.ttf`
   - `fonts/BarlowSemiCondensed-Italic.ttf`
2. **Import design tokens** (Design file → Tokens panel → Import JSON):
   - Select `tokens.json`.
   - This adds `theme.dark`, `theme.outdoor`, `theme.light`, `dimensions`, `fontFamily`, and `fontSize`.
3. **Create a 240 × 320 px board** for each screen you want to redesign.
4. **Drop in reference PNGs** from `screens/` (e.g. `overview_today.png`, `ride_page.png`, `menu_settings.png`, `fonts.png`) at `(0, 0)` on a locked reference layer underneath your new design.

## Screen & layout metrics

| Constant | Value | Notes |
| --- | --- | --- |
| Panel size | `240 × 320 px` | ST7789 transflective TFT, RGB565 (16-bit color) |
| Top status strip (`STRIP_H`) | `22 px` | Time, GPS/BLE/USB dots, battery, turn/off-course alerts |
| Page start (`PAGE_Y`) | `24 px` | 2 px gap below the status strip |
| Field label band (`FIELD_LABEL_H`) | `22 px` | Label sits above the value; keep descenders inside this band |
| Banner height (`BANNER_H`) | `47 px` | Top overlay banner (`PAGE_Y + FIELD_LABEL_H + 1`) |
| Zone bar (`ZONE_BAR`) | `8 px` (range `4–8 px`) | Drawn at the top of power/HR cells |
| Selection frame (`FRAME`) | `3 px` (range `1–4 px`) | Page editor highlight border |
| Menu row (`MENU_ROW`) | `44 px` (range `44–56 px`) | Also the minimum recommended touch target height |

## Font scales (Barlow Semi Condensed)

The firmware bakes these fixed bitmap heights (`src/ui/fonts.rs`):

| Weight | Scales (pixel height) | Non-ASCII (228 extra glyphs) |
| --- | --- | --- |
| Bold (`BARLOW`) | `10`, `20`, `30`, `40`, `50`, `60`, `70`, `80 px` | `20`, `30`, `40 px` only |
| Regular (`REGULAR`) | `10`, `20`, `30`, `40 px` | `20`, `30`, `40 px` only |
| Italic (`ITALIC`) | `20`, `30 px` | `20`, `30 px` |

Tips:
- Stick to **sentence case** for labels, menus, and notices (`Settings`, `Ride resumed`), keeping acronyms (`GPS`, `BLE`, `ANT`, `HR`, `FTP`, `NP`, `TSS`, `USB`, `PC`, `OK`, `NE`/`SE`/`SW`/`NW`) and SI units (`km`, `km/h`, `m`, `ms`, `kJ`, `hPa`, `bpm`, `W`) properly cased.
- Only `BARLOW2..4`, `REGULAR2..4`, and `ITALIC2..3` include Swedish/European Latin characters (`å`, `ä`, `ö`, `é`, `ü`, etc.).

## Firmware constraints to keep in mind

- **Dirty-box redraws:** Every pixel costs SPI time and battery. Keep each changing value (digits, timer, HR, speed, zone bar) in its own fixed rectangular box so only the changed element needs to redraw.
- **No dynamic shadows/blurs or alpha blending over arbitrary backgrounds:** Prefer solid RGB565 fills and high-contrast foreground/background pairs.
- **RGB565 color depth:** Penpot displays 24-bit color; subtle gradients or dark shades may band slightly when packed to RGB565 (`5-6-5` bits).
- **Transflective contrast:** For outdoor/daylight readability (`light` and `outdoor` themes), maintain at least 4.5:1 contrast for text and 3:1 for lines/zones/course lines (`src/ui/theme.rs` enforces this on INI themes).
- **Touch targets:** Keep interactive buttons and rows at least **44 px** tall.
- **Four physical buttons:** Back/Power, Lap, Start/Stop, Page. Any new screen must work by buttons alone as well as touch.

## Applying designs back to the firmware

- **Colors and bounded metrics (`zone_bar`, `frame`, `menu_row`, `overview`):** export to `\Rustfw\Themes\<name>.ini` (no recompile needed; see `docs/theming.md`).
- **Layout / widget changes:** update the corresponding file in `src/ui/` (`overview.rs`, `fields.rs`, `menu.rs`, `strip.rs`, `card.rs`, `map.rs`, etc.), then inspect the result with the simulator:
  ```bash
  cargo test --target x86_64-unknown-linux-gnu --lib -- sim::walk_tests::walk_every_screen
  ```