# splice.torad.ai's website

One page whose product parts are the console's markup, on copies of the console's stylesheets kept beside it in
`console/` (the stylesheets the console had before it moved to the Night Deck kit in November 2026), with made-up data. Since
December 2026 the page is built from Torad's design system (`torad/`, copies of `design/torad` in the torad repository): Torad's
bar, Front (a Temple first screen with the Vermilion Fold in full), type, theme roles and jade call to action, with the console's
parts drawn in the same palette. The worker beside this folder (`../worker.ts`) serves what the build writes at every path but `/download`.

```sh
# build (the film and its captions are too large for the repository; the torad repository holds them)
bun tools/release/downloads/website/build.ts tools/release/downloads/site \
  --media <torad-main>/apps/website/build/held/products/splice/assets
# test
bun test tools/release/test/website.test.ts
# deploy, with wrangler's own login
bunx wrangler@4 deploy --config tools/release/downloads/wrangler.jsonc
```

`--bands commands,team` builds the page with only those bands, to look at them alone.

## Files

- `torad/` is Torad's own: `tokens.css` (ground, inks, pigments, glass, steps, type roles, the `@font-face`s), the Torad and
  JetBrains Mono fonts with their notices (the footer links the notice), and `Fold/Vermilion.webp` with an 800 px copy for narrow
  screens. Refresh them from `design/torad` in the torad repository; never edit them here. The build serves them at `/torad/`.
- `console/tokens.css` keeps the console's own names but carries Torad's values (the provider hues are each provider's own), and
  lists `temple` with `night`, so a console part inside a Temple band wears the night palette. `console/` otherwise stays as the console had it.
- `page.html` is the page: head, Torad's bar (its chapters are a native popover under 64rem), the product bar that comes down after
  the first screen, closing band, footer, film window. A line `<!-- band NAME -->`
  is replaced by `bands/NAME.html`, in that order.
- `page.css` and `page.js` hold what every band shares: the type scale, the spacing steps, the grid, the band shell, the
  ground and the drawings. The build appends each band's `bands/NAME.css` and `bands/NAME.js` to make `/site.css` and
  `/site.js`.
- `keep.json` lists every command, path, question, link and control the page must keep. The tests read it.
- `social-card.jpg` is the link preview, served at `/splice-og.jpg`. It is `social-card.html` drawn at 1200 x 630: put the
  html in a built site folder, open it there at that size, and save the screenshot as a JPEG. Its alt text in
  `page.html` and `keep.json` says what it shows.

## The page's story, and a band's tone

The bands run as four acts: the problem and the choice of models (`why`, `same-setup`, `more`, `resume`, `accounts`, `desktop`, `apps`), the
network and team access (`share`, `server`), the team (`dashboard`, `team`, `seats`, `first-turn`), then `trust`,
`fit`, `setup`, `questions` and the closing install band. Order is the order of the `<!-- band NAME -->` lines in `page.html`. A band's ground
is its `data-tone` (`sunk`: Torad's terminal-fill mixed in; `glow`: a jade glow at one corner) or `data-theme="temple"` (Temple ground,
for `why`, `trust` and the close; only bands with no console part in them, whose parts are Torad's). A band starts with its heading. What inside a `data-reveal` carries `data-rise` (and `--i` for its place) arrives in order when the band
scrolls into view; a `data-stagger` parent has its children marked by page.js.

## Writing a band

- The band is `<section class="pg-band" id="ANCHOR" aria-labelledby="PREFIX-h">`, holding `<div class="pg-in pg-split">` (the
  page's one container, on a 12-column grid). `.pg-head` is the head block: an `<h2 class="pg-h2" id="PREFIX-h">` of two to five
  words, one `<p class="pg-line">` and the band's drawing `<div class="pg-art">`; the band's one component is its sibling.
- `.pg-split` puts the head on 4 columns and the component on 8 from 2,200 px, and stacks the head row over the component
  below that. The side follows the band's place on the page in CSS (no per-band class), so a new band keeps the rhythm.
- Every class the band adds starts with its prefix: why `wy-`, same-setup `ss-`, dashboard `db-`, team `tm-`, seats
  `se-`, first-turn `ft1-`, resume `rs-`, accounts `ac-`, desktop `dk-`, setup `su-`, share `sh-`, server `sv-`, apps
  `ap-`, trust `tr-`, fit `ft-`, more `mo-`, questions `qa-`; the page's own parts use `fr-` and `pg-`.
  The console's stylesheet already styles common names (`.bar`, `.sr`, `.row`, `.card` and more), so an unprefixed
  class is a console class, used as the console uses it.
- Product parts are copied from the console's markup and keep its classes. A band names the console page stylesheets
  it needs on its first line, `<!-- console: accounts.css teams.css -->`, and the build links each once in the head.
- Widths: `main` is a size container named `pg`. A band answers to it, never to the viewport: `@container pg (max-width:
  1800px)` for the 1440 sizes, `(max-width: 640px)` for phones, `(min-width: 2200px)` for the split. Leave the band's top and
  bottom padding, the head's margin and the component's top margin to the shell.
- Type and space: every size comes from the page's six type steps `--pg-t-1` to `--pg-t-6` and every gap from the spacing
  steps `--pg-sp-1` to `--pg-sp-7` (both at the top of `page.css`). The heading and the line are the shell's; a band does not
  set their size.
- Drawings: a band's own drawing is a `.pg-fig` (the `.pg-art` drawings inside the console's bands stay hidden, the product stands there) holding one `<svg>` of splice's own things, line only, in the quiet ink. It uses the
  sprite's symbols (`pg-m-tower`, `-laptop`, `-term`, `-gpu`, `-router`, `-monitor`) and the classes `pg-cab` (a cable),
  `pg-flow` (a dot travelling a cable, `pathLength="100"`), `pg-lamp`, `pg-fan` and `pg-caret`. A drawing's motion runs only
  while `page.js` has marked it `pg-on` (on screen) and stops under reduced motion. Provider colour goes on a dot only.
- Reveal: give an element `data-reveal` and `page.js` adds `is-seen` once, the first time it scrolls into view. Write
  the "before" state under `.pg-js` inside `@media (prefers-reduced-motion: no-preference)`, so a visitor without
  scripts, or who asks for less motion, sees everything at rest. Loops (lamps and cables) stop under reduced motion
  and while their band is off screen.
- Tabs and steps are radio inputs with labels, rows that open are `<details>`, and a copy button is
  `<button type="button" class="act" data-copy="TEXT">Copy</button>`, which `page.js` handles. A band that needs more
  writes `bands/NAME.js`, touching only its own elements.
- A control the picture draws but the page cannot run (Allow, Deny, Save, a preset, a field, a tool button) carries
  `data-drawn` and `tabindex="-1"`. `page.css` takes the pointer off it, so it never looks pressable and the Tab key
  skips it. The tests fail on any other button or field that does nothing.
- A copy button the page draws with both words, as the install band's does, holds `<span data-copy-label>` (Copy) and
  `<span data-copied-label aria-hidden="true">` (Copied) and starts `hidden`; `page.js` keeps the markup and adds
  `is-copied` for 1.6 s, and the page's css slides the labels. A plain button's text is replaced by Copied. When
  the browser refuses the clipboard, `page.js` selects the `<code>` beside the button that shows the same text, and the button says Selected.
- The frame (`fr-`) owns what stands outside `<main>`: Torad's bar and its popover menu (`[data-menu]`), the product bar, the footer and
  the film window (`<dialog id="fr-film">`, opened by `[data-film]` links), and the first screen inside it. Those answer to the viewport
  (`@media`), not to `@container pg`, and take the container as `.fr-wrap` (the same widths as `.pg-in`). Its anchors
  `#console`, `#teams`, `#desktop`, `#server`, `#trust`, `#questions` and `#setup-install` are the ids bands give
  their sections. `main` and the
  footer sit at `z-index: 1`, above the console's wall (body's grain and light shaft).
- The bar's day or night button is `data-theme-choice="toggle"`; the footer keeps Auto, Daylight and Candlelight.
- Names and figures are made up. No real address, key, token or machine path goes on the page; the tests check.
- A fact about splice itself is not made up: the page states what the release does. Where splice's source defines the
  number, write it as `{{name}}` and the build fills it from that source: `{{tested-claude-code}}`,
  `{{newer-claude-code}}` (above it, for the "is newer than" status line) and `{{history-days}}` (how long a fresh
  install keeps prompts and answers). A name the build does not know fails it; add new ones to `facts` in `build.ts`.
- Files on this host: the console's under `/console/` (for example `/console/brand/splice-horizontal-night.svg`), the
  film's under `/landing/products/splice/assets/`.
