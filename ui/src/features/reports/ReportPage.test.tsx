// SPDX-License-Identifier: Apache-2.0
//
// T-UI-082: one report /reports/:reportId (docs/15 §9.17, F-S12, ADR-0010 C-275) over the API stub:
// the stored snapshot's key figures with the docs/15 §13.1 change rules (×N from ten times,
// percentage points for the error rate, no comparison without a basis), the trend labelled in the
// report's time zone, the top lists with new and regressed flags, collected names as text only (no
// element or handler of an XSS payload reaches the DOM), alerts and deploys, "Save as PDF" opening
// the browser's print dialog, a report of all applications with one row per application and no
// p95 or Apdex figure, and the not-found state.
// Requirements (test/README.md §5): { type: 'req', description: 'F-S12' }, { type: 'req', description: 'SEC-61' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import { findInjectedMarkup, xssFired } from '../../components/testing/xssPayloads';
import { useAuthStore } from '../../state/authStore';

import { bodyOf, REPORT_ID, reportBody, reportsApp } from './testing/renderReports';

export const REQ = { type: 'req', description: 'F-S12' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const GET = `GET /api/v1/reports/${REPORT_ID}`;

let stub: ApiStub;

/** The loaded view (the loading section is a different element, so look it up again). */
async function ready(): Promise<HTMLElement> {
  return waitFor(() => {
    const view = screen.getByTestId('report-view');
    expect(view).toHaveAttribute('data-state', 'ready');
    return view;
  }, FIND);
}

beforeEach(() => {
  stub = installApiStub();
  useAuthStore.getState().setSession({
    user: { id: '6f1f0c3e-0000-4000-8000-0000000000aa', username: 'alice' },
    roles: ['viewer'],
    must_change_password: false,
    session_expires_at: '2099-01-01T00:00:00.000Z',
  });
});

afterEach(() => {
  uninstallApiStub();
  useAuthStore.getState().setAnonymous();
  vi.restoreAllMocks();
});

describe('T-UI-082 report view', () => {
  it('shows the stored figures with the change rules and the trend in the report time zone', async () => {
    stub.on(GET, () => envelope(reportBody()));
    render(reportsApp(`/reports/${REPORT_ID}`).element);
    const view = await ready();
    expect(within(view).getByTestId('report-title')).toHaveTextContent(
      'Daily report · shop (prod)',
    );
    expect(within(view).getByTestId('report-period')).toHaveTextContent('2026-12-03');
    expect(within(view).getByTestId('report-period')).toHaveTextContent('Asia/Seoul');

    // 2,400 against 200: twelve times reads as a multiple.
    expect(within(view).getByTestId('report-kpi-change-requests')).toHaveTextContent('×12');
    // 2.00 % against 1.86 %: +0.14pp, worse (error rate up).
    expect(within(view).getByTestId('report-kpi-change-error_rate')).toHaveTextContent('+0.14pp');
    expect(within(view).getByTestId('report-kpi-change-p95_ms')).toHaveTextContent('+16%');
    // 30 minutes of outages against none: no basis to compare with.
    expect(within(view).getByTestId('report-kpi-change-outage_minutes')).toHaveTextContent(
      /no comparison/i,
    );
    expect(within(view).getByTestId('report-kpi-outage_minutes')).toHaveTextContent('30m');

    const requests = within(view).getByTestId('report-trend-requests');
    expect(requests.querySelectorAll('rect')).toHaveLength(2);
    expect(within(requests).getByRole('table')).toHaveTextContent('00');
    expect(within(requests).getByRole('table')).toHaveTextContent('12');
    expect(within(view).getByTestId('report-trend-avg_ms')).toBeInTheDocument();
  });

  it('renders collected names as text: no injected markup, no handler fired', async () => {
    stub.on(GET, () => envelope(reportBody()));
    render(reportsApp(`/reports/${REPORT_ID}`).element);
    const view = await ready();
    expect(within(view).getByTestId('report-top-services')).toHaveTextContent(
      '<img src=x onerror="window.__xss=1">',
    );
    expect(within(view).getByTestId('report-top-sql')).toHaveTextContent('<script>');
    expect(findInjectedMarkup(view)).toEqual([]);
    expect(xssFired()).toBe(false);
    const errors = within(view).getAllByTestId('report-error-row');
    expect(within(errors[0] as HTMLElement).getByTestId('report-flag-new')).toBeInTheDocument();
    expect(
      within(errors[1] as HTMLElement).getByTestId('report-flag-regressed'),
    ).toBeInTheDocument();
    expect(within(view).getByTestId('report-alerts-critical')).toHaveTextContent('1');
    expect(within(view).getByTestId('report-alerts-summary')).toHaveTextContent('1');
    expect(within(view).getByTestId('report-deploys')).toHaveTextContent('2026-12-03 11:00');
    // Links open the statistics of the report's period.
    const link = within(view).getByTestId('report-top-services').querySelector('a');
    expect(link?.getAttribute('href')).toContain(
      '/apps/3/stats/services/18446744073709551615?from=',
    );
  });

  it('"Save as PDF" opens the browser print dialog', async () => {
    stub.on(GET, () => envelope(reportBody()));
    const print = vi.spyOn(window, 'print').mockImplementation(() => undefined);
    render(reportsApp(`/reports/${REPORT_ID}`).element);
    const view = await ready();
    fireEvent.click(within(view).getByTestId('report-print'));
    expect(print).toHaveBeenCalledTimes(1);
  });

  it('a report of all applications lists applications and has no p95 or Apdex', async () => {
    stub.on(GET, () =>
      envelope(
        reportBody(
          bodyOf({
            kind: 'weekly',
            scope: { app_id: null, app_name: null, env: 'prod' },
            apps: [
              {
                app_id: 3,
                app_name: '"><svg/onload=window.__xss=1>',
                env: 'prod',
                requests: { current: 6_000, previous: 3_000 },
                errors: 15,
                error_rate: { current: 0.0025, previous: 0.004 },
                p95_ms: { current: 300, previous: 280 },
                outage_minutes: 0,
                alerts: 2,
              },
            ],
            top_services: [],
            top_sql: [],
            top_errors: [],
            top_hosts: [],
          }),
        ),
      ),
    );
    render(reportsApp(`/reports/${REPORT_ID}`).element);
    const view = await ready();
    expect(view).toHaveAttribute('data-kind', 'weekly');
    expect(within(view).getByTestId('report-title')).toHaveTextContent('All applications');
    expect(within(view).queryByTestId('report-kpi-p95_ms')).toBeNull();
    expect(within(view).queryByTestId('report-kpi-apdex')).toBeNull();
    expect(within(view).getAllByTestId('report-app-row')).toHaveLength(1);
    expect(within(view).queryByTestId('report-top-services')).toBeNull();
    expect(findInjectedMarkup(view)).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('a report that is gone says so', async () => {
    stub.on(GET, () => errorBody(404, 'not_found'));
    render(reportsApp(`/reports/${REPORT_ID}`).element);
    expect(await screen.findByTestId('report-not-found', {}, FIND)).toBeInTheDocument();
  });
});
