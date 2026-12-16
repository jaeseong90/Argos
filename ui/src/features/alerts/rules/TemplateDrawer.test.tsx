// SPDX-License-Identifier: Apache-2.0
//
// T-UI-644~645: the "Create from template" drawer groups the server's templates by their key prefix
// (docs/27 §2.3, ADR-0011 C-338): application, database (db_), host (host_, nginx_), EC2 (ec2_),
// Kafka (kafka_), MSK (msk_), network (ndm_); each group keeps the server's order and an empty group
// is left out. Choosing a template of any group fills the editor as before.
// Requirements (test/README.md §5): { type: 'req', description: 'C-338' }, { type: 'req', description: 'F-U09' }
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import type { AlertTemplate } from '../../../api/alertRules';
import { untrusted } from '../../../api/untrusted';
import enAlerts from '../../../locales/en/alerts.json';

import { groupTemplates, TEMPLATE_GROUPS, templateGroup } from './TemplateDrawer';
import { stubReads, TEMPLATES } from './testing/fixtures';

// uPlot reads matchMedia when it is imported (the preview chart): install the stand-ins first.
await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});
const { rulesApp } = await import('./testing/renderRules');

const FIND = { timeout: 5000 };

let stub: ApiStub;

/** The first fixture template under another key and name. */
function templateAs(key: string, name: string): AlertTemplate {
  const base = TEMPLATES[0] as AlertTemplate;
  return {
    ...base,
    key,
    name,
    defaults: base.defaults.map((part) => ({
      ...part,
      rule: { ...part.rule, name: untrusted(name) },
    })),
  };
}

const MIXED: AlertTemplate[] = [
  templateAs('kafka_consumer_stalled', 'Consumer group stalled'),
  templateAs('host_down', 'Host down'),
  ...TEMPLATES,
  templateAs('msk_disk_used', 'MSK disk used'),
  templateAs('nginx_down', 'nginx down'),
  templateAs('ec2_status_check_failed', 'EC2 status check failed'),
  templateAs('kafka_broker_down', 'Kafka broker down'),
  templateAs('db_connections', 'Database connections'),
];

beforeEach(() => {
  stub = installApiStub();
  stubReads(stub);
  stub.on('GET /api/v1/alerts/templates', () => envelope(MIXED));
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-644 template groups by key prefix', () => {
  it('T-UI-644 maps every key prefix to its group and the rest to application', () => {
    expect(templateGroup('host_down')).toBe('host');
    expect(templateGroup('nginx_down')).toBe('host');
    expect(templateGroup('ec2_status_check_failed')).toBe('ec2');
    expect(templateGroup('kafka_consumer_stalled')).toBe('kafka');
    expect(templateGroup('msk_disk_used')).toBe('msk');
    expect(templateGroup('db_connections')).toBe('database');
    expect(templateGroup('ndm_device_down')).toBe('network');
    expect(templateGroup('error_rate')).toBe('application');
    // A prefix inside a key is not a prefix.
    expect(templateGroup('response_kafka_lag')).toBe('application');
    const groups = groupTemplates(MIXED);
    expect(groups.map((g) => g.group)).toEqual([
      'application',
      'database',
      'host',
      'ec2',
      'kafka',
      'msk',
    ]);
    expect(groups.find((g) => g.group === 'kafka')?.templates.map((t) => t.key)).toEqual([
      'kafka_consumer_stalled',
      'kafka_broker_down',
    ]);
    expect(groups.flatMap((g) => g.templates)).toHaveLength(MIXED.length);
    // Seven groups and the AWS account collection (aws_, ADR-0011 C-347, T-UI-759).
    expect(TEMPLATE_GROUPS).toHaveLength(8);
  });

  it('T-UI-645 the drawer shows one titled section per group and a Kafka template fills the form', async () => {
    const app = rulesApp('/alerts/rules/new?app=1', { state: { templates: true } });
    render(app.element);
    const drawer = await screen.findByTestId('alert-rule-template-drawer', {}, FIND);
    await within(drawer).findByTestId('alert-rule-template-group-kafka', {}, FIND);
    const sections = [...drawer.querySelectorAll('[data-testid^="alert-rule-template-group-"]')];
    expect(sections.map((s) => s.getAttribute('data-testid'))).toEqual([
      'alert-rule-template-group-application',
      'alert-rule-template-group-database',
      'alert-rule-template-group-host',
      'alert-rule-template-group-ec2',
      'alert-rule-template-group-kafka',
      'alert-rule-template-group-msk',
    ]);
    const kafka = within(drawer).getByTestId('alert-rule-template-group-kafka');
    expect(within(kafka).getByRole('heading')).toHaveTextContent(
      enAlerts.rules.templates.group.kafka,
    );
    const host = within(drawer).getByTestId('alert-rule-template-group-host');
    expect(within(host).getByTestId('alert-rule-template-host_down')).toBeInTheDocument();
    expect(within(host).getByTestId('alert-rule-template-nginx_down')).toBeInTheDocument();
    fireEvent.click(within(kafka).getByTestId('alert-rule-template-kafka_broker_down-choose'));
    await waitFor(() => {
      expect(screen.queryByTestId('alert-rule-template-drawer')).toBeNull();
    }, FIND);
    expect(new URLSearchParams(app.url().split('?')[1]).get('template')).toBe('kafka_broker_down');
  });
});
