// SPDX-License-Identifier: Apache-2.0
//
// The group of a metric query alert in the alert history (ADR-0011 C-295 (3)): the transition
// table's application and target cell says "Metric query" instead of the server and lists the
// group's keys with their values as text (collected text, SEC-61), in the rule's group-by order.
import { render, screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import type { AlertEvent } from '../../../api/alerts';
import { untrusted } from '../../../api/untrusted';
import { XSS_PAYLOADS, xssFired } from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n/createI18n';
import { createFormatter } from '../../../i18n/format';
import { GroupValues } from '../common/GroupValues';

import { eventColumns } from './eventColumns';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-292' };

const PAYLOAD = XSS_PAYLOADS[0] ?? '<img src=x onerror="window.__xss=1">';

function metricEvent(group: Record<string, string> | null): AlertEvent {
  return {
    event_id: '1b2c0000-0000-4000-8000-000000000001',
    ts: '2026-12-07T01:00:00Z',
    app: null,
    env: null,
    target: { type: 'metric', id: null, name: untrusted('db_instance=postgresql://db1:5432') },
    rule: {
      id: '9c4d0000-0000-4000-8000-0000000000aa',
      name: untrusted('DB status'),
      metric: 'metric_query',
      unit: 'number',
    },
    severity: 'critical',
    state: 'FIRING',
    from_state: 'PENDING',
    reason: 'condition',
    value: 2,
    threshold: 2,
    duration_s: 0,
    deliveries: [],
    acked_by: null,
    acked_at: null,
    note: null,
    deeplink: '/alerts/events?alert=1',
    inhibited_by: null,
    held_by_maintenance: null,
    ack_expires_at: null,
    group,
  } as unknown as AlertEvent;
}

function appCell(row: AlertEvent) {
  const i18n = createI18n('en');
  const columns = eventColumns({
    t: i18n.getFixedT('en', ['common', 'alerts']),
    format: createFormatter('en'),
    channelNames: new Map(),
    timeLink: (_row: AlertEvent, time) => time,
    sameDay: true,
    actions: () => null,
  });
  const app = columns.find((c) => c.id === 'app');
  if (app?.render === undefined) {
    throw new Error('no app column');
  }
  return render(<div data-testid="cell">{app.render(row)}</div>);
}

describe('metric query groups in the alert history', () => {
  it('T-UI-143 the target cell says metric query and lists the group values as text, in order', () => {
    appCell(metricEvent({ db_instance: 'postgresql://db1:5432', env: PAYLOAD }));
    const cell = screen.getByTestId('cell');
    expect(cell).toHaveTextContent('Metric query');
    expect(cell).not.toHaveTextContent('Argos server');
    const target = within(cell).getByTestId('alerts-target');
    expect(target).toHaveAttribute('data-target-type', 'metric');
    const pairs = within(target).getAllByTestId('alerts-group-pair');
    expect(pairs.map((p) => p.textContent)).toEqual([
      'db_instance=postgresql://db1:5432',
      `env=${PAYLOAD}`,
    ]);
    expect(target.querySelector('img')).toBeNull();
    expect(xssFired()).toBe(false);
  });

  it('T-UI-143 without group values the target name (group text) is shown', () => {
    appCell(metricEvent(null));
    expect(within(screen.getByTestId('alerts-target')).queryByTestId('alerts-group')).toBeNull();
    expect(screen.getByTestId('alerts-target')).toHaveTextContent(
      'db_instance=postgresql://db1:5432',
    );
  });

  it('T-UI-143 GroupValues renders nothing for an empty group', () => {
    const { container } = render(<GroupValues group={{}} />);
    expect(container).toBeEmptyDOMElement();
  });
});
