// SPDX-License-Identifier: Apache-2.0
//
// Visual language v2, round 2 (ADR-0011 C-324, docs/15 §13.2 "2차"): every screen's own panels
// open with the same header band as the shared cards (the title row reaches the panel's edges at
// the band height with a hairline below), the dashboard header keeps its controls on one row, the
// side menu marks the current screen with a rounded bar, and key figures share one type. The CSS
// is read as text (Vitest turns CSS imports into empty modules); layout in a browser is the design
// review capture and the E2E specs.
import { describe, expect, it } from 'vitest';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

/** Reads a stylesheet under src/ as text. */
async function readStyles(path: string): Promise<string> {
  const fsModule = 'node:fs';
  const fs = (await import(/* @vite-ignore */ fsModule)) as {
    readFileSync(path: URL, encoding: 'utf8'): string;
  };
  return fs.readFileSync(new URL(path, import.meta.url), 'utf8');
}

/**
 * The declarations that apply to `selector` from top-level rules (column 0, outside at-rules)
 * whose selector list names it as one entry, merged in source order (later wins).
 */
function style(source: string, selector: string): Map<string, string> {
  const merged = new Map<string, string>();
  const text = source.replace(/\/\*[\s\S]*?\*\//g, '');
  const pattern = /(?:^|\n)([^\s{}@/][^{}@/]*?)\s*\{([^{}]*)\}/g;
  let found = false;
  for (let m = pattern.exec(text); m !== null; m = pattern.exec(text)) {
    const selectors = (m[1] ?? '').split(',').map((entry) => entry.trim());
    if (!selectors.includes(selector)) {
      continue;
    }
    found = true;
    for (const declaration of (m[2] ?? '').split(';')) {
      const colon = declaration.indexOf(':');
      if (colon > 0) {
        merged.set(
          declaration.slice(0, colon).trim(),
          declaration
            .slice(colon + 1)
            .trim()
            .replace(/\s+/g, ' '),
        );
      }
    }
  }
  if (!found) {
    throw new Error(`no rule for ${selector}`);
  }
  return merged;
}

/** Top and side padding of a panel (one, two or three value shorthand). */
function insets(declarations: Map<string, string>): { top: string; x: string } {
  const padding = declarations.get('padding');
  if (padding === undefined) {
    throw new Error('panel has no padding');
  }
  const parts = padding.match(/var\([^)]*\)|calc\([^)]*\)|\S+/g) ?? [];
  const top = parts[0] ?? '0';
  return { top, x: parts[1] ?? top };
}

const files = {
  dashboard: await readStyles('../features/dashboard/dashboardPage.css'),
  shell: await readStyles('../routes/shell.css'),
  xlog: await readStyles('../features/xlog/xlogPage.css'),
  xlogSummary: await readStyles('../features/xlog/summary/summary.css'),
  xlogList: await readStyles('../features/xlog/list/txList.css'),
  transaction: await readStyles('../features/transaction/transaction.css'),
  trace: await readStyles('../features/trace/trace.css'),
  instance: await readStyles('../features/instances/instance.css'),
  commands: await readStyles('../features/instances/commands/commands.css'),
  hub: await readStyles('../features/stats/services/hub/serviceHub.css'),
  rules: await readStyles('../features/alerts/rules/rules.css'),
  admin: await readStyles('../features/admin/common/admin.css'),
  map: await readStyles('../features/map/map.css'),
  network: await readStyles('../features/network/network.css'),
  slos: await readStyles('../features/slos/slos.css'),
  headline: await readStyles('../features/stats/common/headline.css'),
  statsDetail: await readStyles('../features/stats/common/statsDetail.css'),
  active: await readStyles('../features/active/activePage.css'),
  compare: await readStyles('../features/compare/compare.css'),
  reports: await readStyles('../features/reports/reports.css'),
  logs: await readStyles('../features/logs/logs.css'),
  metrics: await readStyles('../features/metrics/metrics.css'),
  incidents: await readStyles('../features/incidents/incidents.css'),
  alerts: await readStyles('../features/alerts/common/alerts.css'),
  dumps: await readStyles('../features/instances/dumps/dumps.css'),
  states: await readStyles('../components/states.css'),
  auth: await readStyles('../features/auth/auth.css'),
  overview: await readStyles('../features/overview/overviewPage.css'),
  dbm: await readStyles('../features/databases/dbm/dbm.css'),
};

type File = keyof typeof files;

/**
 * A screen's own header band: the band selector, the panel rule it sits in and the band height.
 * The band's negative margins must equal the panel's padding, so it reaches the panel's edges.
 */
interface Band {
  readonly file: File;
  readonly panel: string;
  readonly band: string;
  readonly height?: string;
}

function expectBand({ file, panel, band, height = 'var(--panel-head-h)' }: Band): void {
  const source = files[file];
  const { top, x } = insets(style(source, panel));
  const block = style(source, band);
  expect(block.get('min-height'), `${band} height`).toBe(height);
  expect(block.get('border-bottom'), `${band} hairline`).toBe('1px solid var(--color-border)');
  const margin = block.get('margin') ?? '';
  expect(margin.startsWith(`calc(-1 * ${top}) calc(-1 * ${x})`), `${band} margin ${margin}`).toBe(
    true,
  );
  expect((block.get('padding') ?? '').endsWith(` ${x}`), `${band} side padding`).toBe(true);
}

describe('visual language v2 round 2: screens (ADR-0011 C-324)', () => {
  it('T-UI-471 the dashboard header has two fixed rows: facts on the first, description and controls on the second', () => {
    const css = files.dashboard;
    expect(style(css, '.dashboard-header.page-header').get('row-gap')).toBe('0');
    const breaker = style(css, '.dashboard-header.page-header::after');
    expect(breaker.get('flex')).toBe('0 0 100%');
    expect(breaker.get('order')).toBe('1');
    expect(
      style(css, '.dashboard-header.page-header > .page-header__description').get('order'),
    ).toBe('2');
    expect(style(css, '.dashboard-header.page-header > .page-header__actions').get('order')).toBe(
      '3',
    );
  });

  it('T-UI-473 the side menu marks the current screen with a rounded accent bar inside the row', () => {
    const css = files.shell;
    const active = style(css, '.side-menu__link--active:hover');
    expect(active.get('background')).toBe('var(--color-ink-active)');
    expect(active.get('box-shadow')).toBeUndefined();
    const bar = style(css, '.side-menu__link--active::before');
    expect(bar.get('background')).toBe('var(--color-ink-accent)');
    expect(bar.get('width')).toBe('3px');
    expect(bar.get('border-radius')).toBe('0 2px 2px 0');
    expect(style(css, '.side-menu__link').get('position')).toBe('relative');
    // High contrast mode keeps the bar visible in the system colour.
    expect(css).toMatch(
      /@media \(forced-colors: active\) \{\s*\.side-menu__link--active::before \{\s*background: Highlight;/,
    );
  });

  it('T-UI-474 the XLog summary and list open with the compact 40 px band (the list row stays above the fold)', () => {
    expectBand({
      file: 'xlog',
      panel: '.xlog-page__panel',
      band: '.xlog-page__panel .xlog-summary > .xlog-summary__header',
      height: '40px',
    });
    expectBand({
      file: 'xlog',
      panel: '.xlog-page__panel',
      band: '.xlog-page__panel .xlog-list > .xlog-list__header',
      height: '40px',
    });
    for (const [file, title] of [
      ['xlogSummary', '.xlog-summary__title'],
      ['xlogList', '.xlog-list__title'],
    ] as const) {
      const block = style(files[file], title);
      expect(block.get('font-size')).toBe('var(--fs-title)');
      expect(block.get('font-weight')).toBe('700');
    }
  });

  it('T-UI-475 the transaction comparison and side panel open with a band; the side panel band stays on top', () => {
    expectBand({
      file: 'transaction',
      panel: '.tx-compare',
      band: '.tx-compare > .tx-compare__head',
    });
    expectBand({ file: 'transaction', panel: '.tx-panel', band: '.tx-panel > .tx-panel__head' });
    const sticky = style(files.transaction, '.tx-panel > .tx-panel__head');
    expect(sticky.get('position')).toBe('sticky');
    expect(sticky.get('top')).toBe('0');
    expect(sticky.get('background')).toBe('var(--color-bg)');
  });

  it('T-UI-476 the trace node panel opens with a band', () => {
    expectBand({
      file: 'trace',
      panel: '.trace-panel',
      band: '.trace-panel > .trace-panel__title',
    });
  });

  it('T-UI-477 instance metric, GC event and environment panels open with a band', () => {
    expectBand({
      file: 'instance',
      panel: '.instance-metrics__panel',
      band: '.instance-metrics__panel > .instance-metrics__title',
    });
    expectBand({
      file: 'instance',
      panel: '.instance-metrics__panel',
      band: '.instance-metrics__panel > .gc-events__header',
    });
    expectBand({
      file: 'instance',
      panel: '.instance-section',
      band: '.instance-section > .instance-section__title',
    });
  });

  it('T-UI-478 command panels are cards on the canvas with a band', () => {
    const panel = style(files.commands, '.cmd-panel');
    expect(panel.get('border-radius')).toBe('var(--radius-card)');
    expect(panel.get('box-shadow')).toBe('var(--shadow-card)');
    expect(style(files.commands, '.cmd-panel__title').get('font-size')).toBe('var(--fs-title)');
    expectBand({ file: 'commands', panel: '.cmd-panel', band: '.cmd-panel > .cmd-panel__title' });
    expectBand({ file: 'commands', panel: '.cmd-panel', band: '.cmd-panel > .cmd-panel__head' });
  });

  it('T-UI-479 service hub cards open with a band', () => {
    expectBand({
      file: 'hub',
      panel: '.hub-card',
      band: '.hub-card > .hub-card__head:first-child',
    });
    expectBand({
      file: 'hub',
      panel: '.hub-card',
      band: '.hub-card > .hub-card__title:first-child',
    });
    // The signal cards keep the same side padding, so their band does not overhang the card.
    expect(insets(style(files.hub, '.hub-signal')).x).toBe('var(--space-4)');
  });

  it('T-UI-480 the alert rule editor sections are cards on the canvas with a band, not grey boxes', () => {
    for (const panel of ['.alert-rule-section', '.alert-rule-editor__side']) {
      const block = style(files.rules, panel);
      expect(block.get('background'), panel).toBe('var(--color-bg)');
      expect(block.get('border-radius'), panel).toBe('var(--radius-card)');
      expect(block.get('box-shadow'), panel).toBe('var(--shadow-card)');
    }
    expectBand({
      file: 'rules',
      panel: '.alert-rule-section',
      band: '.alert-rule-section > .alert-rule-section__title:first-child',
    });
    expectBand({
      file: 'rules',
      panel: '.alert-rule-editor__side',
      band: '.alert-rule-editor__side > .alert-rule-section__title:first-child',
    });
  });

  it('T-UI-481 administration panels open with a band and a table card starts with a band-high toolbar', () => {
    expectBand({
      file: 'admin',
      panel: '.admin-panel',
      band: '.admin-panel > .admin-panel__title:first-child',
    });
    const toolbar = style(
      files.admin,
      '.admin-table-card .data-table__toolbar:not(.data-table__toolbar--embedded)',
    );
    expect(toolbar.get('min-height')).toBe('var(--panel-head-h)');
    // Rendered into a filter row, the table's tools keep that row's height.
    expect(style(files.admin, '.admin-table-card .data-table__toolbar').get('min-height')).toBe(
      '32px',
    );
  });

  it('T-UI-482 the service map side panel opens with a band that stays on top while it scrolls', () => {
    expectBand({ file: 'map', panel: '.map-panel', band: '.map-panel > .map-panel__header' });
    const head = style(files.map, '.map-panel > .map-panel__header');
    expect(head.get('position')).toBe('sticky');
    expect(head.get('background')).toBe('var(--color-bg)');
  });

  it('T-UI-483 key figure labels share one weight (13 px 600) on every screen', () => {
    const labels: [File, string][] = [
      ['active', '.active-kpi__label'],
      ['headline', '.key-figure__label'],
      ['statsDetail', '.stats-kpi__label'],
      ['compare', '.compare-kpi__label'],
      ['reports', '.report-kpi__label'],
      ['network', '.ndm-tile__label'],
      ['slos', '.slo-tile__label'],
      ['incidents', '.incidents-stats__item dt'],
      ['instance', '.instance-vitals__label'],
      ['dbm', '.dbm-kpi__label'],
    ];
    for (const [file, selector] of labels) {
      const block = style(files[file], selector);
      expect(block.get('font-size'), selector).toBe('var(--fs-sm)');
      expect(block.get('font-weight'), selector).toBe('600');
    }
  });

  it('T-UI-484 network summary tiles and SLO tiles are key-figure cards (card radius, shadow, 700 value); incident counts and instance vitals 20 px 700', () => {
    for (const [file, tile, number, size] of [
      ['network', '.ndm-tile', '.ndm-tile__value', 'var(--fs-kpi)'],
      ['slos', '.slo-tile', '.slo-tile__value', 'var(--fs-xl)'],
      ['dbm', '.dbm-kpi', '.dbm-kpi__value', 'var(--fs-xl)'],
    ] as const) {
      const block = style(files[file], tile);
      expect(block.get('border-radius'), tile).toBe('var(--radius-card)');
      expect(block.get('box-shadow'), tile).toBe('var(--shadow-card)');
      const figure = style(files[file], number);
      expect(figure.get('font-size'), number).toBe(size);
      expect(figure.get('font-weight'), number).toBe('700');
    }
    for (const [file, selector] of [
      ['incidents', '.incidents-stats__value'],
      ['instance', '.instance-vitals__value'],
    ] as const) {
      const figure = style(files[file], selector);
      expect(figure.get('font-size'), selector).toBe('var(--fs-xl)');
      expect(figure.get('font-weight'), selector).toBe('700');
    }
    // The pressed filter tile keeps the card shadow under its underline.
    expect(files.network).toMatch(/inset 0 -3px 0 var\(--color-primary\),\s*var\(--shadow-card\);/);
  });

  it('T-UI-485 the Logs screen is panels: filters and levels are strips, the bars and the lines are cards', () => {
    for (const selector of [
      '.logs-page > .logs-filters',
      '.logs-page > .logs-toolbar',
      '.logs-page > .logs-histogram',
      '.logs-page .log-list',
    ]) {
      const block = style(files.logs, selector);
      expect(block.get('background'), selector).toBe('var(--color-bg)');
      expect(block.get('border'), selector).toBe('1px solid var(--color-border)');
      expect(block.get('border-radius'), selector).toBe('var(--radius-card)');
      expect(block.get('box-shadow'), selector).toBe('var(--shadow-card)');
    }
    expect(style(files.logs, '.logs-page > .logs-toolbar').get('min-height')).toBe('40px');
    // The Logs tabs inside the transaction and instance cards keep the plain list.
    expect(style(files.logs, '.log-list').get('border-top')).toBe('1px solid var(--color-border)');
  });

  it('T-UI-486 the metrics explorer editors and chart are cards with the v2 shadow and side padding', () => {
    for (const selector of ['.metrics-editor', '.metrics-card']) {
      const block = style(files.metrics, selector);
      expect(block.get('box-shadow'), selector).toBe('var(--shadow-card)');
      expect(block.get('padding'), selector).toBe('var(--space-3) var(--space-4)');
    }
  });

  it('T-UI-487 one-line bars between the header and the panels are strip panels: alert history and rule filters, compare periods, instance chart options', () => {
    for (const [file, selector, height] of [
      ['alerts', '.alerts-filters', 'var(--panel-head-h)'],
      ['rules', '.alert-rules__filters', 'var(--panel-head-h)'],
      ['instance', '.instance-metrics__toolbar', '40px'],
      ['compare', '.compare-periods', '36px'],
      ['dbm', '.dbm-facts--bar', '40px'],
      ['dbm', '.dbm-tabpanel > .dbm-panel > .dbm-toolbar', 'var(--panel-head-h)'],
    ] as const) {
      const block = style(files[file], selector);
      expect(block.get('min-height'), selector).toBe(height);
      expect(block.get('background'), selector).toBe('var(--color-bg)');
      expect(block.get('border'), selector).toBe('1px solid var(--color-border)');
      expect(block.get('border-radius'), selector).toBe('var(--radius-card)');
      expect(block.get('box-shadow'), selector).toBe('var(--shadow-card)');
      expect(block.get('padding')?.endsWith(' var(--space-4)'), selector).toBe(true);
    }
  });

  it('T-UI-488 empty, error and loading blocks standing on the canvas are cards; the thread dump and crash tabs are cards with a band', () => {
    const state = style(files.states, '.argos-shell__content > * > .state');
    expect(state.get('background')).toBe('var(--color-bg)');
    expect(state.get('border')).toBe('1px solid var(--color-border)');
    expect(state.get('border-radius')).toBe('var(--radius-card)');
    expect(state.get('box-shadow')).toBe('var(--shadow-card)');
    // The skeleton bars keep the card's side padding.
    expect(style(files.states, '.argos-shell__content > * > .state--loading').get('padding')).toBe(
      'var(--space-3) var(--space-4)',
    );
    // A state inside a card keeps no frame: the base rule has none.
    expect(style(files.states, '.state').get('border')).toBeUndefined();
    // The overview's main column holds its states one level deeper: the same card.
    expect(style(files.overview, '.overview-page__main > .state').get('box-shadow')).toBe(
      'var(--shadow-card)',
    );
    const empty = style(files.dashboard, '.dashboard-page__empty');
    expect(empty.get('background')).toBe('var(--color-bg)');
    expect(empty.get('box-shadow')).toBe('var(--shadow-card)');
    for (const panel of ['.dump-tab__list', '.dump-tab__main']) {
      const block = style(files.dumps, panel);
      expect(block.get('background'), panel).toBe('var(--color-bg)');
      expect(block.get('border-radius'), panel).toBe('var(--radius-card)');
      expect(block.get('box-shadow'), panel).toBe('var(--shadow-card)');
    }
    expectBand({
      file: 'dumps',
      panel: '.dump-tab__list',
      band: '.dump-tab__list > .dump-panel__title:first-child',
    });
    expectBand({
      file: 'dumps',
      panel: '.dump-tab__main',
      band: '.dump-tab__main > .dump-viewer > .dump-summary:first-child',
    });
    expectBand({
      file: 'dumps',
      panel: '.dump-tab__main',
      band: '.dump-tab__main > .dump-compare > .dump-panel__title:first-child',
    });
    expect(
      style(files.dumps, '.dump-tab__list > .dump-panel__title:first-child').get('font-size'),
    ).toBe('var(--fs-title)');
    expectBand({
      file: 'instance',
      panel: '.crashes-tab > section',
      band: '.crashes-tab > section > .instance-metrics__title:first-child',
    });
    expect(style(files.instance, '.crashes-tab > section').get('box-shadow')).toBe(
      'var(--shadow-card)',
    );
    // Database screens: findings, each instance's collection status and the sample facets are
    // cards; the instance's facts are its band.
    for (const card of ['.dbm-rec', '.dbm-card', '.dbm-facets']) {
      const block = style(files.dbm, card);
      expect(block.get('background'), card).toBe('var(--color-bg)');
      expect(block.get('border-radius'), card).toBe('var(--radius-card)');
      expect(block.get('box-shadow'), card).toBe('var(--shadow-card)');
    }
    expectBand({ file: 'dbm', panel: '.dbm-card', band: '.dbm-card > .dbm-facts:first-child' });
  });

  it('T-UI-489 the sign-in card opens with a header band and the idle XLog summary title is its band', () => {
    const panel = style(files.auth, '.auth-page__panel');
    expect(panel.get('padding')).toBe('32px');
    const header = style(files.auth, '.auth-page__panel > .auth-page__header:first-child');
    expect(header.get('margin')).toBe('-32px -32px 0');
    expect(header.get('padding')?.endsWith(' 32px var(--space-4)')).toBe(true);
    expect(header.get('border-bottom')).toBe('1px solid var(--color-border)');
    // The footer's hairline above mirrors it.
    expect(style(files.auth, '.auth-page__footer').get('border-top')).toBe(
      '1px solid var(--color-border)',
    );
    expectBand({
      file: 'xlog',
      panel: '.xlog-page__panel',
      band: '.xlog-page__panel .xlog-summary > .xlog-summary__title:first-child',
      height: '40px',
    });
    expect(
      style(files.xlog, '.xlog-page__panel .xlog-summary > .xlog-summary__title:first-child').get(
        'display',
      ),
    ).toBe('flex');
  });
});
