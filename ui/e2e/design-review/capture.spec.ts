// SPDX-License-Identifier: Apache-2.0
//
// The design review capture (ADR-0010 C-283 (2)): opens every shot of shots.ts against the built UI
// with the example API of mock/ and writes a screenshot, a measurement record (audit.ts) and an
// index per run into build/design-review/<label>/ (git-ignored). Run through
// design-review.config.ts only (`corepack pnpm design-review`, README.md); never part of
// `pnpm test`, the E2E projects or CI.
//
// Environment (all optional):
//   DR_LABEL       output folder name under build/design-review (default "current")
//   DR_VIEWPORTS   comma list of WxH (default 1366x768,1920x1080)
//   DR_THEMES      light,dark (default both)
//   DR_LANGS       en,ko (default en)
//   DR_SHOTS       regular expression on shot ids (default all)
//   DR_FULL=1      full-page screenshots instead of the viewport
//   DR_CONTRAST=0  skip the axe-core contrast scan
import { mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';

import { test, type Page } from '@playwright/test';

import { auditPage, type PageAudit } from './audit';
import { installMock, type MockLog } from './mock/router';
import { NOW } from './mock/world';
import { ALL_SHOTS, type Shot } from './shots';

const env = process.env;
const LABEL = (env.DR_LABEL ?? 'current').replace(/[^A-Za-z0-9_-]/g, '_');
const OUT = resolve(import.meta.dirname, '..', '..', 'build', 'design-review', LABEL);
const FULL = env.DR_FULL === '1';
const CONTRAST = env.DR_CONTRAST !== '0';

interface Variant {
  readonly id: string;
  readonly width: number;
  readonly height: number;
  readonly theme: 'light' | 'dark';
  readonly lang: 'en' | 'ko';
}

function list(value: string | undefined, fallback: string): string[] {
  return (value ?? fallback)
    .split(',')
    .map((s) => s.trim())
    .filter((s) => s !== '');
}

const VARIANTS: Variant[] = [];
for (const size of list(env.DR_VIEWPORTS, '1366x768,1920x1080')) {
  const [w, h] = size.split('x').map((n) => Number.parseInt(n, 10));
  for (const theme of list(env.DR_THEMES, 'light,dark')) {
    for (const lang of list(env.DR_LANGS, 'en')) {
      if (
        w !== undefined &&
        h !== undefined &&
        (theme === 'light' || theme === 'dark') &&
        (lang === 'en' || lang === 'ko')
      ) {
        VARIANTS.push({
          id: `${String(w)}x${String(h)}-${theme}-${lang}`,
          width: w,
          height: h,
          theme,
          lang,
        });
      }
    }
  }
}

const FILTER = env.DR_SHOTS === undefined || env.DR_SHOTS === '' ? null : new RegExp(env.DR_SHOTS);
const SELECTED = ALL_SHOTS.filter((s) => FILTER === null || FILTER.test(s.id));

interface Record {
  readonly shot: string;
  readonly route: string;
  readonly path: string;
  readonly lane: string;
  readonly variant: string;
  readonly file: string;
  readonly unhandled: readonly string[];
  readonly consoleErrors: readonly string[];
  readonly actError: string | null;
  /** ms spent waiting for network idle and for loading states to end. */
  readonly timings: readonly number[];
  readonly audit: PageAudit;
}

/** Waits until the page stops loading: no pending requests, no loading states, fonts ready. */
async function settle(page: Page, log: MockLog, timings: number[] = []): Promise<void> {
  // Quiet API: no request for 700 ms (polling screens never reach Playwright's networkidle).
  let t = Date.now();
  await page.waitForLoadState('load').catch(() => undefined);
  while ((log.answered === 0 || Date.now() - log.lastActivity < 700) && Date.now() - t < 10_000) {
    await page.waitForTimeout(150);
  }
  timings.push(Date.now() - t);
  t = Date.now();
  await page
    .waitForFunction(
      () =>
        document.querySelector(
          '[data-testid="loading-state"], [aria-busy="true"], .skeleton, .loading-state',
        ) === null,
      undefined,
      { timeout: 8_000 },
    )
    .catch(() => undefined);
  timings.push(Date.now() - t);
  await page.evaluate(() => document.fonts.ready.then(() => undefined));
  // Charts and the XLog canvas draw on animation frames after the data arrives.
  await page.waitForTimeout(600);
}

function writeIndex(): void {
  const records: Record[] = [];
  for (const dir of readdirSync(OUT, { withFileTypes: true })) {
    if (!dir.isDirectory()) {
      continue;
    }
    for (const file of readdirSync(join(OUT, dir.name))) {
      if (file.endsWith('.json')) {
        records.push(JSON.parse(readFileSync(join(OUT, dir.name, file), 'utf8')) as Record);
      }
    }
  }
  records.sort((a, b) => a.shot.localeCompare(b.shot) || a.variant.localeCompare(b.variant));
  writeFileSync(join(OUT, 'index.json'), `${JSON.stringify(records, null, 2)}\n`);
  const lines = [
    `# Design review captures (${LABEL})`,
    '',
    `Clock ${new Date(NOW).toISOString()}, time zone Asia/Seoul. Sizes are computed CSS px of visible text;`,
    '"<12" counts text elements below 12px, "=12" at exactly 12px; "clip" counts clipped text; "num" counts',
    'numeric table cells without tabular figures or right alignment; "contrast" counts axe color-contrast nodes.',
    '',
    '| shot | lane | route | variant | file | min | <12 | =12 | clip | num | x-scroll | inner x-scroll | y-scroll | contrast | missing API |',
    '|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|',
  ];
  for (const r of records) {
    const below = Object.entries(r.audit.sizes)
      .filter(([s]) => Number(s) < 12)
      .reduce((n, [, c]) => n + c, 0);
    const at12 = r.audit.sizes['12'] ?? 0;
    lines.push(
      `| ${r.shot} | ${r.lane} | \`${r.route}\` | ${r.variant} | [png](${r.variant}/${r.file}) | ${String(r.audit.minSize ?? '-')} | ${String(below)} | ${String(at12)} | ${String(r.audit.clipped)} | ${String(r.audit.numericCellsMisaligned)} | ${String(r.audit.horizontalOverflow)} | ${((r.audit as Partial<PageAudit>).innerScrollX ?? []).join('; ')} | ${String(r.audit.verticalOverflow)} | ${String(r.audit.contrast.nodes)} | ${r.unhandled.join(', ')}${r.actError === null ? '' : ` (act: ${r.actError})`} |`,
    );
  }
  writeFileSync(join(OUT, 'index.md'), `${lines.join('\n')}\n`);
}

for (const variant of VARIANTS) {
  test.describe(variant.id, () => {
    test.use({
      viewport: { width: variant.width, height: variant.height },
      colorScheme: variant.theme,
      locale: variant.lang === 'ko' ? 'ko-KR' : 'en-US',
      timezoneId: 'Asia/Seoul',
    });

    test.afterAll(() => {
      writeIndex();
    });

    for (const shot of SELECTED) {
      test(shot.id, async ({ page }) => {
        await capture(page, shot, variant);
      });
    }
  });
}

async function capture(page: Page, shot: Shot, variant: Variant): Promise<void> {
  const dir = join(OUT, variant.id);
  mkdirSync(dir, { recursive: true });
  const consoleErrors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error' && consoleErrors.length < 10) {
      consoleErrors.push(message.text().slice(0, 200));
    }
  });
  await page.clock.setFixedTime(NOW);
  await page.addInitScript(
    ([lang, theme]) => {
      try {
        window.localStorage.setItem('argos.ui.lang', lang);
        window.localStorage.setItem('argos.ui.theme', theme);
      } catch {
        // storage unavailable: the browser's language and colour scheme apply
      }
    },
    [variant.lang, variant.theme] as const,
  );
  const log = await installMock(page, shot.scenario);
  await page.goto(shot.path);
  const timings: number[] = [];
  await settle(page, log, timings);
  let actError: string | null = null;
  if (shot.act !== undefined) {
    try {
      await shot.act(page);
      await settle(page, log);
    } catch (error) {
      actError = String(error).split('\n')[0] ?? 'failed';
    }
  }
  const file = `${shot.id}.png`;
  await page.screenshot({
    path: join(dir, file),
    fullPage: FULL,
    animations: 'disabled',
    caret: 'hide',
  });
  const audit = await auditPage(page, CONTRAST);
  const record: Record = {
    shot: shot.id,
    route: shot.route,
    path: shot.path,
    lane: shot.lane,
    variant: variant.id,
    file,
    unhandled: [...new Set(log.unhandled)],
    consoleErrors,
    actError,
    timings,
    audit,
  };
  writeFileSync(join(dir, `${shot.id}.json`), `${JSON.stringify(record, null, 2)}\n`);
}
