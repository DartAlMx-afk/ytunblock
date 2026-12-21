# Design

<!-- impeccable:design-schema 1 -->

## World

A quiet extension of YouTube's own dark chrome. The WPF shell is a 48 px strip
that could belong to a desktop video app; the in-page sheet is indistinguishable
from a YouTube settings section until you read its content. No dashboard, no
brand skin, no glowing "tool" surfaces. The product earns trust by disappearing
into the task.

Mode: **Operate** — the user is watching, not configuring. Familiarity is the
feature.

## Palette

| Role | Token | Value | Use |
|---|---|---|---|
| Ground | `Bg` | `#0F0F0F` | window, page backdrop, top bar |
| Surface | `Surface` | `#212121` | sheet, cards, controls, selected rows |
| Surface raised | `SurfaceRaised` | `#272727` | hover, dropdown, grouped rows |
| Text primary | `Text` | `#F1F1F1` | headings, values, active labels |
| Text secondary | `TextMuted` | `#AAAAAA` | descriptions, metadata |
| Divider | `Divider` | `#303030` | 1 px borders, row separators |
| Accent | `Accent` | `#FF0000` | primary action, on-state, active selection only |
| Accent hover | `AccentHover` | `#E60000` | pressed / hover of accent |
| Success | `Success` | `#5FA97C` | "Готово", healthy pin |
| Warning | `Warning` | `#C9A227` | probing, needs attention |
| Error | `Error` | `#C96A6A` | no connection, failed step |
| Focus | `Focus` | `#3EA6FF` | keyboard focus ring (YouTube's focus blue) |

Rules:

- Red is a state, never decoration. At most one red element per view; if the
  switch is on, the primary button in that view is neutral.
- Success/error are desaturated; no `#00FF00` / `#FF0000` semantic colors.
- Secondary text on colored surfaces is tinted from the surface, never pure
  gray.

## Typography

- **Shell:** `Segoe UI Variable Text` → fallback `Segoe UI`. One family.
- **In-page sheet:** `Roboto` → `Segoe UI` → `Arial`, because that is what
  YouTube renders in.
- Scale (fixed px, no fluid type): 20 / 16 / 14 / 12.5 / 11.
  - Sheet title 20 semibold; section heading 16 medium; row title 14; row
    description 12.5; metadata 11.
  - Shell title 14 semibold; status 12.5 semibold; detail 11.
- Weights: 400 body, 500 labels and headings, 600 only for the product name and
  the sheet title.
- Body measure: descriptions cap at 62ch. No letter-spacing tricks; tracking
  never below `-0.01em`.
- Numerals in speeds/latencies use `font-variant-numeric: tabular-nums`.

## Spacing, shape, depth

- Base unit 4 px. Shell padding 16 px; sheet padding 24 px; section gap 28 px;
  row height 64 px with 12 px vertical padding.
- Radii: 8 px controls, 10 px rows, 12 px sheet/dialog, 999 px switches and
  status pills.
- Borders: 1 px `Divider`; no double borders. Focus ring 2 px `Focus` with 2 px
  offset.
- Shadows: only for floating layers, `0 12px 40px rgba(0,0,0,.55)` with a 1 px
  top highlight `rgba(255,255,255,.04)`. No colored halos.
- Density: one primary action per section; rows carry one control.

## Motion

- 160 ms for state changes, 200 ms for the sheet slide, 240 ms for the error
  screen fade. Easing `cubic-bezier(.2,0,0,1)`.
- Motion communicates state only: sheet in/out, switch knob, probe step.
- No page-load choreography, no looping decoration, no parallax.
- `prefers-reduced-motion: reduce` removes transforms and keeps 80 ms fades.

## Components

### Shell top bar (48 px)

Left: drawn mark (red rounded play tile) + `YtUnblock` + `YouTube` in muted.
Center: status dot (7 px) + status label + one-line detail; an elevation action
appears inline only when rights are the blocker.
Right: strategy select (compact, 30 px high), gear icon button (32 px), switch
with the label `Обход`.

No reload button in the bar. No "Run as admin" permanent button. No second row.

### Switch

44 × 24 track, 18 px knob, 2 px inset. Off: `#3A3A3A` track, `#AAAAAA` knob.
On: `#FF0000` track, white knob. Focus ring on the track, `aria-checked`.

### Status

- `Готово` — success dot, "Обход включён · PID 1234" or "Обход выключен".
- `Подбираю` — warning dot, pulsing 1.6 s opacity (disabled for reduced motion).
- `Нет связи` — error dot, human detail; never a code.
- `Нужны права` — warning dot + inline "Перезапустить с правами".

### Error screen

Centered column, max 420 px, on `#0F0F0F`. Drawn broken-link mark in
`#303030`/`#AAAAAA`, 20 px title, 13 px body, primary "Повторить", secondary
"Подобрать заново", quiet "Открыть журнал". No Edge/WebView/Chromium words, no
error codes. Browser is hidden while this screen is up.

### Strategy picker

Centered sheet 460 px on `#0F0F0F`, title "Подбор стратегии", one-line truth
about duration, thin 2 px progress, list of steps (dot + strategy name +
state), cancel as a quiet text button. No percentages racing, no log lines.

### In-page settings sheet

Fixed right sheet, 440 px (92vw max), full height, `#212121`, 1 px `#303030`
left border, 20 px title, 24 px padding, sections: Обход / Сеть / Приложение /
О программе. Header holds the wordmark, a state chip, and close. Footer holds
`YtUnblock 1.0 · MIT`. Rows use a 14 px title and 12.5 px description; controls
sit at the trailing edge. IP rows use a green dot for DoH pins, an amber dot for
system-DNS fallback, and a muted red dot for a dead pin. The menu entry in
YouTube's sidebar uses a 24 px stroke gear and 14 px label, 48 px tall, 10 px
radius, hover `rgba(255,255,255,.08)`.

## Rules

1. The video frame is never covered except by the settings sheet, the picker,
   or an error that stops playback.
2. Red = active / primary. A red switch and a red primary button never appear in
   the same view.
3. Every error names a recovery. Every toggle has a visible saved state.
4. Shell controls are 30–32 px tall; touch-sized rows are not needed here.
5. No stock WPF ComboBox look, no default blue selection, no system MessageBox
   for product states.
6. Theme browser surfaces: selection `rgba(255,0,0,.35)`, caret `#FF0000`,
   scrollbars `#3A3A3A` on `#0F0F0F`, focus ring `#3EA6FF`.
7. Icons are authored SVG paths in one 24 px / 1.7 px stroke language. No emoji.
8. Copy is Russian, sentence case, no exclamation marks.
