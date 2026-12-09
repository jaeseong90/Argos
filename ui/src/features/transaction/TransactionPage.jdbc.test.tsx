// SPDX-License-Identifier: Apache-2.0
//
// T-UI-382 (docs/15 §9.4, ADR-0011 C-310): a transaction with JDBC resource issues shows one
// warning pill with the kind names in its header, a JDBC_ISSUE row in the timeline named by kind
// and pool (or statement), and the step panel with the kind, the count and the acquisition stack;
// a transaction without issues shows no pill. The pool and frames are collected text.
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { untrusted } from '../../api/untrusted';
import enCommon from '../../locales/en/common.json';

import {
  FIXTURE_TS,
  FIXTURE_TX_ID,
  profileFixture,
  stepFixture,
  transactionDetailFixture,
} from './data/testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-310' };

const DETAIL = `GET /api/v1/transactions/${FIXTURE_TX_ID}`;
const PATH = `/apps/3/transactions/${FIXTURE_TX_ID}?ts=${FIXTURE_TS}`;
const FIND = { timeout: 5000 };
/** Whole tests on a loaded machine (several routed renders and clicks each). */
const TEST_TIMEOUT_MS = 20_000;
const FRAMES = [
  'com.zaxxer.hikari.HikariDataSource.getConnection(HikariDataSource.java:128)',
  'com.shop.OrderRepository.load(OrderRepository.java:42)',
];

let stub: ApiStub;

beforeAll(async () => {
  await preloadRoutes();
  await import('./TransactionPage');
}, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  signedIn(stub);
});

afterEach(() => {
  uninstallApiStub();
});

function withIssues() {
  const base = transactionDetailFixture();
  return transactionDetailFixture({
    flags: { ...base.flags, jdbc_issues: ['connection_not_closed', 'connection_held_long'] },
    profile: profileFixture({
      steps: [
        stepFixture({
          seq: 2,
          type: 'JDBC_ISSUE',
          start_offset_ms: 5,
          elapsed_ms: 5_000,
          name: untrusted('HikariPool-1'),
          rows: 1,
          jdbc_issue: 'connection_not_closed',
          frames: FRAMES.map(untrusted),
        }),
      ],
    }),
  });
}

async function loaded() {
  const app = renderApp(PATH);
  const section = await screen.findByTestId('transaction-page', {}, FIND);
  await waitFor(
    () => {
      expect(section).toHaveAttribute('data-state', 'success');
    },
    { timeout: 8000 },
  );
  return app;
}

describe(
  'JDBC resource issues in the transaction detail (docs/15 §9.4, C-310)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-382 the header pill names the kinds; the step row and panel show kind, count and stack', async () => {
      const user = userEvent.setup();
      stub.on(DETAIL, () => envelope(withIssues()));
      await loaded();
      const pill = screen.getByTestId('transaction-jdbc-issues');
      expect(pill).toHaveAttribute('data-kinds', 'connection_not_closed,connection_held_long');
      expect(pill).toHaveTextContent(enCommon.term.jdbcIssue.kind.connection_not_closed);
      expect(pill).toHaveTextContent(enCommon.term.jdbcIssue.kind.connection_held_long);

      const timeline = screen.getByTestId('transaction-timeline');
      const row = within(timeline)
        .getAllByTestId('virtual-row')
        .find((element) => element.querySelector('[data-jdbc-issue]') !== null);
      expect(row).toBeDefined();
      expect(row).toHaveTextContent(enCommon.term.jdbcIssue.kind.connection_not_closed);
      expect(row).toHaveTextContent('HikariPool-1');
      await user.click(row as HTMLElement);
      const panel = await screen.findByTestId('transaction-step-panel', {}, FIND);
      expect(within(panel).getByTestId('transaction-step-panel-jdbc-kind')).toHaveAttribute(
        'data-kind',
        'connection_not_closed',
      );
      expect(within(panel).getByTestId('transaction-step-panel-jdbc-count')).toHaveTextContent('1');
      const stack = within(panel).getByTestId('transaction-step-panel-jdbc-stack');
      expect(stack).toHaveAttribute('data-count', String(FRAMES.length));
      expect(stack).toHaveTextContent('com.shop.OrderRepository.load');
    });

    it('T-UI-382 a transaction without issues has no pill', async () => {
      stub.on(DETAIL, () => envelope(transactionDetailFixture()));
      await loaded();
      expect(screen.queryByTestId('transaction-jdbc-issues')).toBeNull();
    });
  },
);
