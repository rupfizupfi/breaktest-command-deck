# Branding

Logo files for Breaktest Command Deck. **Nothing here is wired into the app yet** — the
drawer header and the login overlay still show the plain-text title, and no favicon or
manifest is served. The evaluation that produced these files is the umbrella's
`doc/@work/research/design-system.md`.

## Files

| File | What | Use it for |
|---|---|---|
| `logo.svg` | Mark + wordmark, horizontal lockup, `viewBox 0 0 251 64` | Drawer header (`views/@layout.tsx` in both modules, replacing the title `<span>`), `LoginOverlay` header (`cms/.../views/login.tsx`), docs |
| `logo-mark.svg` | Mark only, square, `viewBox 0 0 64 64` | Collapsed drawer, PWA/manifest icons (192, 512), app-switcher tiles, anywhere ≥ 24 px |
| `favicon.svg` | Mark simplified for 16/32 px: no necking, two-segment fracture, wider gap; carries a `prefers-color-scheme` query | `<link rel="icon" type="image/svg+xml" href="…">` in both modules' `index.html` |
| `logo-mono.svg` | Full lockup in one colour, everything `currentColor` | Print, stamps on exported reports, light surfaces where the orange has too little contrast, anywhere one colour is all you get |

All four are hand-written SVG: `viewBox` only (no fixed width/height), no raster, no
external fonts. The wordmark is Barlow Condensed 700 (BREAKTEST) and 500 (COMMAND DECK)
converted to paths from the `@fontsource/barlow-condensed` copy the theme already imports,
so it renders identically where the font is not installed. `COMMAND DECK` is tracked out to
the exact width of `BREAKTEST` — a justified two-line lockup; do not re-set it in live text.

## The mark

A tensile test specimen ("dog-bone") seen from the side, fractured in the gauge section.
The two halves share one jagged fracture line offset by a fixed gap, so the surfaces match
like a real break; the gauge necks down toward the fracture. It is one colour with a
transparent gap, which is why it survives any background without a tile or outline.

## Colours

| Role | Value | Notes |
|---|---|---|
| Brand orange | `#EB5905` = `hsl(22 96% 47%)` = `oklch(64.9% 0.195 41.8)` | The app's existing `--lumo-primary-color`, unchanged. Contrast 4.7:1 on `#1f1f1f`, 3.5:1 on white, **2.8:1 on `#e6e6e6`** |
| Favicon, light tab strip | `#D64F04` = `oklch(60.3% 0.183 41.3)` | Slightly darker so the 16 px glyph holds on white (4.2:1) |
| Favicon, dark tab strip | `#F26A1C` = `oklch(68.2% 0.186 44.7)` | Set by the SVG's own `prefers-color-scheme: dark` query (5.3:1 on `#202124`) |
| Wordmark | `currentColor` | Inlined, it takes the surrounding text colour. Standalone (`<img>`), `logo.svg` picks `#1f1f1f` or `#e6e6e6` from the OS scheme |

Because the mark sits at 2.8:1 on the app's light grey, put it on white or near-white
(`#f5f5f5` or lighter) when the surface is light, or use `logo-mono.svg` in the text colour.
On the dark drawer it is fine as is.

## Clear space and minimum size

- **Clear space:** the grip height of the mark (the tall end block) on every side — 40
  units in the 64-unit box, i.e. 62 % of the mark's rendered height. Nothing else, text
  included, inside that.
- **Minimum size:** `logo-mark.svg` 24 px; `logo.svg` 160 px wide (the small line is 12 px
  cap height there — below that, use the mark alone); `favicon.svg` 16 px, which is what it
  is drawn for; `logo-mono.svg` as `logo.svg`.
- **PWA maskable icons:** the mark fills 60 of 64 units horizontally. For a maskable icon,
  wrap it in a tile (brand orange or `#1f1f1f`) with the mark scaled to the inner 80 %
  safe zone; do not ship the bare mark as `purpose: maskable`.

## Do / don't

- **Never** render the mark or wordmark in the machine-status colours — red, yellow or
  green are reserved for abnormal/emergency, abnormal and normal states (IEC 60073). The
  brand is orange on neutrals, and orange must stay visibly distinct from the status
  yellow on the same screen.
- Don't recolour the gap, add an outline, a drop shadow, a gradient or a tile behind the
  lockup; the transparent gap is the point.
- Don't rotate, skew or set the mark vertically; don't separate the fracture halves further.
- Don't re-typeset the wordmark from live text — use the paths. If a context really needs
  live text (an e-mail, a plain `<title>`), it is `Breaktest Command Deck` in sentence case,
  not the caps lockup.
- Do use `logo-mono.svg` wherever one colour is forced; do use the mark alone when the
  lockup would be narrower than 160 px.

## Wiring (when it is done)

- **Drawer header:** inline `logo.svg` (paste the SVG into a tiny `Logo.tsx`, or serve it
  from `src/main/resources/META-INF/resources/branding/` and use `<img>`) at 32–40 px
  high in place of the title `<span>`. Inlining is preferred so the wordmark follows the
  theme's text colour; an `<img>` follows the OS scheme instead, which is wrong while the
  app forces dark.
- **LoginOverlay:** the `header` slot of `cms/src/main/frontend/views/login.tsx` instead of
  the text title; keep the text title as `aria-label` or visually-hidden text.
- **Favicon:** `favicon.svg` via `<link rel="icon" type="image/svg+xml">` in both
  `index.html` files; add a PNG fallback only if a target browser needs one. Both modules
  must get the same files — they are served from different jars.
- **Manifest / PWA:** `logo-mark.svg` rasterised to 192 and 512 px (plus a maskable tile
  per above) and `theme-color` = brand orange or the nav background, when a manifest is
  added. `META-INF/resources/icons/icon.png` is unused and can be replaced.
- **deck-run baselines:** any of the above changes the 1600×1000 screenshots under
  `.claude/skills/deck-run/shots/`; those are guarded and the owner refreshes them by hand.
