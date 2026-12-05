# Design review captures

A development tool of the design round (ADR-0010 C-283 (2)): it opens every screen of the UI in
one Chromium with an example API answered inside the page, takes screenshots at 1366x768 and
1920x1080 in the light and dark theme (English and, on request, Korean), and records a few
readability measurements next to each screenshot. No Argos server, database or Docker runs. It is
not part of `pnpm test`, the E2E projects, CI or the production bundle; the output lands in the
git-ignored `ui/build/design-review/<label>/`.

## Run

From the repository root, under the work-tree lock (it builds the UI and starts a browser):

```
bash test/lock/argos-lock.sh run server-it --purpose "design review" -- \
  bash -c "cd ui && corepack pnpm design-review"
```

`corepack pnpm design-review` builds the UI into `build/design-review-dist`
(`vite build --mode design-review`, the production bundle; `dist/` is not touched) and runs
`playwright test --config e2e/design-review/design-review.config.ts`. To capture again without
rebuilding, run the second half alone:
`corepack pnpm exec playwright test --config e2e/design-review/design-review.config.ts`.
`DESIGN_REVIEW_SERVER=dev` serves the sources with the Vite dev server instead (no build; for quick
looks while editing styles; CSS order can differ slightly from the build).

Narrow a run with environment variables:

| Variable             | Default              | Meaning                                                                       |
| -------------------- | -------------------- | ----------------------------------------------------------------------------- |
| `DR_LABEL`           | `current`            | output folder under `ui/build/design-review/` (e.g. `before`, `after`)        |
| `DR_VIEWPORTS`       | `1366x768,1920x1080` | comma list of `WxH`                                                           |
| `DR_THEMES`          | `light,dark`         | themes                                                                        |
| `DR_LANGS`           | `en`                 | UI languages (`en`, `ko`)                                                     |
| `DR_SHOTS`           | all                  | regular expression on shot ids (`shots.ts`), e.g. `^overview` or `^stats-sql` |
| `DR_FULL`            | off                  | `1` takes full-page screenshots instead of the viewport                       |
| `DR_CONTRAST`        | on                   | `0` skips the axe-core colour-contrast scan                                   |
| `DESIGN_REVIEW_PORT` | `4329`               | port of the preview or dev server                                             |

## Output

`ui/build/design-review/<label>/<W>x<H>-<theme>-<lang>/<shot>.png` and `<shot>.json`, plus
`index.md` (shot → route, lane, files and measurements) and `index.json`. The measurements
(`audit.ts`) count visible text elements per computed font size (below 12px, at 12px), clipped text,
numeric table cells without tabular figures or right alignment, horizontal and vertical page
overflow and axe `color-contrast` nodes, and list API calls the example world does not answer
("missing API"). They are reference values for the audit list
(`docs/design/readability-audit.md`), not test assertions.

## How it works

- `mock/world.ts` is the example world: twelve applications (one primary, `order-api` prod, with
  six instances), services, long SQL, external hosts, error groups, users and channels, Korean and
  English text. The page clock is fixed at 2026-12-04 14:30 KST and the data is seeded, so two runs
  give the same pictures.
- `mock/apm.ts`, `mock/ops.ts` and `mock/admin.ts` answer the docs/14 endpoints with the generated
  contract types (`src/api/generated/schema.ts`); `mock/router.ts` installs them with `page.route`,
  answers `/ws` with the E2E WebSocket stub (`e2e/fixtures/wsProtocol.ts`) and, like the server,
  writes a CSP nonce into `index.html` so that Ant Design's styles load under the real policy.
  A shot's `scenario` signs out, opens the setup wizard, empties or fails chosen endpoints, or pads
  the overview to 30 applications (the 1366x768 table of T-E2E-090).
- `shots.ts` lists the screens: every route of `e2e/specs/routes.ts`, the tabs of the transaction
  and instance pages, a few drawers and menus, the truncation peek, and empty and error variants.
  Add a shot there when a screen or tab is added; add the endpoint to the mock when the index lists
  it as missing.
