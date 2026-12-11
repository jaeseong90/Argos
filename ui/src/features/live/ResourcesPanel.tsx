// SPDX-License-Identifier: Apache-2.0
//
// Resources of the live console (docs/15 §9.24, ADR-0011 C-329 (2)): CPU, heap in use and the GC
// pause of the latest 5-second `counter` push of each application (the dashboard's topic, so an
// open dashboard shares the subscription). Only the first 5 applications of the console subscribe:
// one WebSocket carries at most 20 subscriptions (docs/14 §5.1) and the console already holds
// `pulse`, the live XLog (one per application, up to 12), the alert sound's `alert` and the drawer's
// `active` (1 + 12 + 1 + 1 + 5 = 20). The others say so. Until a push arrives a row waits ("-").
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';
import { ValueText } from '../../components/ValueText';
import type { PushFrame } from '../../realtime/frames';
import { useTopic } from '../../realtime/hooks';
import { parseCounterPush, type CounterPush } from '../dashboard/live/counterPush';

/** Applications whose resources the console subscribes to (WebSocket budget above). */
export const LIVE_RESOURCE_APPS = 5;

export interface ResourceApp {
  readonly appId: number;
  readonly name: Untrusted | null;
  readonly slot: number;
}

export function ResourcesPanel({
  apps,
  env,
}: {
  readonly apps: readonly ResourceApp[];
  readonly env: string | undefined;
}) {
  const { t } = useTranslation(['common', 'live']);
  const shown = apps.slice(0, LIVE_RESOURCE_APPS);
  const rest = apps.length - shown.length;
  return (
    <div className="live-resources" data-testid="live-resources">
      <table className="live-resources__table">
        <caption className="visually-hidden">{t('live:resources.caption')}</caption>
        <thead>
          <tr>
            <th scope="col">{t('live:resources.app')}</th>
            <th scope="col">{t('live:resources.cpu')}</th>
            <th scope="col">{t('live:resources.heap')}</th>
            <th scope="col">{t('live:resources.gc')}</th>
          </tr>
        </thead>
        <tbody>
          {shown.map((app) => (
            <ResourceRow key={app.appId} app={app} env={env} />
          ))}
        </tbody>
      </table>
      {rest > 0 ? (
        <p className="live-resources__more" data-testid="live-resources-more">
          {t('live:resources.more', { count: rest, max: LIVE_RESOURCE_APPS })}
        </p>
      ) : null}
    </div>
  );
}

function ResourceRow({
  app,
  env,
}: {
  readonly app: ResourceApp;
  readonly env: string | undefined;
}) {
  const [push, setPush] = useState<CounterPush | null>(null);
  useTopic('counter', env === undefined ? { app: app.appId } : { app: app.appId, env }, {
    onData: (frame: PushFrame) => {
      const parsed = parseCounterPush(frame.t, frame.data);
      if (parsed !== null) {
        setPush(parsed);
      }
    },
  });
  const cpu = push?.cpu ?? null;
  return (
    <tr data-testid={`live-resources-${String(app.appId)}`}>
      <th scope="row" className={`live-resources__name live-app--${String(app.slot)}`}>
        <span className="live-swatch" aria-hidden="true" />
        {app.name === null ? String(app.appId) : <SafeText value={app.name} />}
      </th>
      <td>
        <span className="live-meter" aria-hidden="true">
          <span
            className="live-meter__fill"
            style={{ width: `${String(Math.round(Math.min(1, Math.max(0, cpu ?? 0)) * 100))}%` }}
          />
        </span>
        <ValueText
          value={cpu}
          unit="ratio"
          data-testid={`live-resources-cpu-${String(app.appId)}`}
        />
      </td>
      <td>
        <ValueText value={push?.heap_used ?? null} unit="bytes" />
      </td>
      <td>
        <ValueText value={push?.gc_pause_ms ?? null} unit="ms" />
      </td>
    </tr>
  );
}
