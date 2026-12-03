// SPDX-License-Identifier: Apache-2.0
//
// Active bars widget (docs/15 §9.14 "액티브 막대(앱 하나)"): the running transactions of one
// application per instance in the four elapsed bands, the shared InstanceBars of the active
// transactions screen over the 5-second REST snapshot (`GET /apps/{appId}/active`, the screen's own
// cache key). A bar opens the active transactions screen; the instance name opens its detail.
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { useActiveQuery } from '../../../api/active';
import { SafeText } from '../../../components/SafeText';
import { InstanceBars } from '../../active/InstanceBars';
import { DEFAULT_THRESHOLDS, instanceBands, type InstanceBands } from '../../active/model';
import { APPS_VARIABLE, resolveApps, type AppRef } from '../definition';

import type { WidgetEnv } from './data';
import { WidgetEmpty, WidgetError, WidgetLoading } from './states';

// The bars' styles live with the active transactions screen (prefixed .active-*).
import '../../active/activePage.css';

const NO_SELECTION: ReadonlySet<string> = new Set();

export interface ActiveWidgetProps {
  readonly app: AppRef;
  readonly env: WidgetEnv;
}

export function ActiveWidget({ app, env }: ActiveWidgetProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const navigate = useNavigate();
  const appId = resolveApps(app, env.variables)[0] ?? null;
  const query = useActiveQuery(appId, true);
  if (appId === null) {
    return <WidgetEmpty reason="noApp" />;
  }
  if (query.data === undefined) {
    return query.isError ? (
      <WidgetError
        error={query.error}
        onRetry={() => {
          void query.refetch();
        }}
      />
    ) : (
      <WidgetLoading />
    );
  }
  const snapshot = query.data.data;
  const suffix = env.carried === '' ? '' : `?${env.carried}`;
  const activePath = `/apps/${String(appId)}/active${suffix}`;
  if (snapshot.per_instance.length === 0) {
    return <WidgetEmpty reason="noData" />;
  }
  const bands = new Map<number, InstanceBands>(
    snapshot.per_instance.map((instance) => [
      instance.instance_id,
      instanceBands(instance, snapshot.items, DEFAULT_THRESHOLDS),
    ]),
  );
  const name = env.appsById.get(appId)?.name;
  return (
    <div className="cdash-active" data-testid="cdash-widget-active">
      <div className="cdash-xlog__meta">
        {app === APPS_VARIABLE ? (
          <span className="cdash-muted">
            {t('dashboards:widget.firstApp')}{' '}
            {name === undefined ? (
              t('dashboards:widget.unknownApp', { id: appId })
            ) : (
              <SafeText value={name} />
            )}
          </span>
        ) : null}
        <Link to={activePath} className="cdash-link">
          {t('dashboards:widget.openActive')}
        </Link>
      </div>
      <InstanceBars
        instances={snapshot.per_instance}
        bands={bands}
        thresholds={DEFAULT_THRESHOLDS}
        selected={NO_SELECTION}
        onToggle={() => {
          void navigate(activePath);
        }}
        instanceHref={(instanceId) =>
          `/apps/${String(appId)}/instances/${String(instanceId)}${suffix}`
        }
      />
    </div>
  );
}
