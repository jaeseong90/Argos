// SPDX-License-Identifier: Apache-2.0
//
// T-UI-dbm-22: APM screens link to the database query page only when database monitoring knows the
// statement (docs/21 §8 (1) "APM 화면 연결", ADR-0011 C-306): the SQL statistics list asks the links
// of its rows once (GET /apps/{appId}/sql/dbm-links?sql_ids=) and shows the link column only when
// at least one row has a page; the "other" signature and an answer for another statement give no
// link; a server without the read shows the list unchanged. The whole app runs with the HTTP
// boundary stubbed.
// Requirements (test/README.md §5): { type: 'req', description: 'C-306' }
import { screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import { RANGE_QUERY, sqlRows } from '../../stats/testing/fixtures';

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/apps/1/sql/stats';
const LINKS = 'GET /api/v1/apps/1/sql/dbm-links';

let stub: ApiStub;

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on(LIST, () => envelope(sqlRows()));
});

afterEach(() => {
  uninstallApiStub();
});

async function openSqlList() {
  signedIn(stub);
  renderApp(`/apps/1/stats/sql?${RANGE_QUERY}&kind=ALL&limit=10`);
  const page = await screen.findByTestId('stats-sql', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
}

function row(key: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(
    `[data-table-id="stats-sql"] [data-row-key="${key}"]`,
  );
  if (element === null) {
    throw new Error(`no row ${key}`);
  }
  return element;
}

describe('T-UI-dbm-22 APM links to the database query page', () => {
  it('T-UI-dbm-22 the SQL list links the statements database monitoring knows, only those', async () => {
    stub.on(LINKS, () =>
      envelope([
        { sql_id: '21', entity_id: '42', signature: '1001' },
        // The "other" bucket has no page; a statement not on the page is ignored.
        { sql_id: '22', entity_id: '42', signature: '0' },
        { sql_id: '99', entity_id: '42', signature: '7' },
      ]),
    );
    await openSqlList();
    const link = await within(row('21')).findByTestId('stats-sql-dbm-link', {}, FIND);
    expect(link).toHaveAttribute('href', expect.stringContaining('/databases/42/queries/1001'));
    expect(within(row('22')).queryByTestId('stats-sql-dbm-link')).toBeNull();
    expect(screen.getAllByTestId('stats-sql-dbm-link')).toHaveLength(1);
    // One read with the page's statement ids.
    const ids = (stub.calls(LINKS)[0]?.query.get('sql_ids') ?? '').split(',').sort();
    expect(ids).toEqual(['21', '22']);
  });

  it('T-UI-dbm-22 no link for any row, or a server without the read: no link column', async () => {
    stub.on(LINKS, () => envelope([]));
    await openSqlList();
    await waitFor(() => {
      expect(stub.calls(LINKS).length).toBeGreaterThan(0);
    }, FIND);
    expect(screen.queryByTestId('stats-sql-dbm-link')).toBeNull();
    expect(document.querySelector('[data-table-id="stats-sql"] [data-column="dbm"]')).toBeNull();
  });
});
