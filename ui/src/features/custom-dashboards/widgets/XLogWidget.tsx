// SPDX-License-Identifier: Apache-2.0
//
// XLog widget (docs/15 §9.14 "XLog(앱 하나)"): the scatter plot of one application's transactions
// over the global range, drawn by the shared XLogCanvas from its own XLogBuffer (`GET /apps/{appId}/
// xlog`, at most 20,000 points so that several widgets stay inside the tab heap budget of docs/15
// §14). With the application variable it shows the first chosen application and says so. The
// screen's own XLog (selection, list, live stream) is one click away.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { SafeText } from '../../../components/SafeText';
import { XLogBuffer } from '../../../xlog/XLogBuffer';
import { XLogCanvas } from '../../../xlog/XLogCanvas';
import { useXLogPoints } from '../../xlog/data/useXLogPoints';
import type { XLogRequestQuery } from '../../xlog/data/xlogQuery';
import { APPS_VARIABLE, resolveApps, type AppRef } from '../definition';

import type { WidgetEnv } from './data';
import { WidgetEmpty, WidgetError, WidgetLoading } from './states';

/** Points one XLog widget loads at most. */
export const XLOG_WIDGET_POINTS = 20_000;

export interface XLogWidgetProps {
  readonly app: AppRef;
  readonly env: WidgetEnv;
  readonly height: number;
}

export function XLogWidget({ app, env, height }: XLogWidgetProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const appId = resolveApps(app, env.variables)[0] ?? null;
  const buffer = useMemo(() => new XLogBuffer(XLOG_WIDGET_POINTS), []);
  const query = useMemo<XLogRequestQuery | null>(() => {
    if (appId === null) {
      return null;
    }
    const q: XLogRequestQuery = {
      from: new Date(env.range.from).toISOString(),
      to: new Date(env.range.to).toISOString(),
      limit: XLOG_WIDGET_POINTS,
    };
    if (env.kind !== 'HTTP') {
      q.kind = env.kind;
    }
    return q;
  }, [appId, env.range.from, env.range.to, env.kind]);
  const [attempt, setAttempt] = useState(0);
  const data = useXLogPoints({ appId: appId ?? 0, query, buffer, attempt });
  if (appId === null) {
    return <WidgetEmpty reason="noApp" />;
  }
  if (data.range === null) {
    return data.status === 'error' ? (
      <WidgetError
        error={data.error}
        onRetry={() => {
          setAttempt((n) => n + 1);
        }}
      />
    ) : (
      <WidgetLoading variant="chart" />
    );
  }
  const name = env.appsById.get(appId)?.name;
  const xlogPath = `/apps/${String(appId)}/xlog${env.carried === '' ? '' : `?${env.carried}`}`;
  return (
    <div className="cdash-xlog" data-testid="cdash-widget-xlog">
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
        <Link to={xlogPath} className="cdash-link">
          {t('dashboards:widget.openXlog')}
        </Link>
      </div>
      <XLogCanvas
        buffer={buffer}
        dictionary={data.dictionary}
        from={data.range.from}
        to={data.range.to}
        threshold={data.meta?.slow_threshold_ms ?? null}
        height={Math.max(80, height - 48)}
        framed={false}
      />
    </div>
  );
}
