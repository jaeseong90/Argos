// SPDX-License-Identifier: Apache-2.0
//
// The database side of a transaction running SQL (docs/26 §2.4, ADR-0011 C-326): the database it
// runs on and the sessions of that database's latest snapshot (at most a minute old) that are the
// transaction's, matched by the application name the driver reports and by the running query.
// Each match opens the session sample; the database opens its sessions view at that snapshot. A
// database the user may not see is "not known" exactly like one the agent did not report.
// Database and session names are collected text (SafeText).
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { useActiveDbSessions } from '../../api/dbmAnalysis';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { databasePath, databaseSamplePath, withParam } from '../databases/dbm/paths';

/** A matched session's sample page at the snapshot it was matched in. */
function sessionHref(
  entity: string,
  session: { readonly session_id: string; readonly ts: number | string },
): string {
  return withParam(databaseSamplePath(entity, session.session_id), 'ts', String(session.ts));
}

export function ActiveDbSessions({
  appId,
  txId,
  instanceId,
}: {
  readonly appId: number;
  readonly txId: string;
  readonly instanceId: number;
}) {
  const { t } = useTranslation(['common', 'active']);
  const format = useFormat();
  const read = useActiveDbSessions(appId, txId, instanceId);
  if (read.isPending) {
    return null;
  }
  if (read.isError) {
    return (
      <p className="active-muted" data-testid="active-db-sessions" data-status="error">
        {t('active:dbSessions.error')}
      </p>
    );
  }
  const d = read.data.data;
  const entity = d.entity_id;
  const at = d.snapshot_ts;
  const sessionsHref =
    entity === null || at === null
      ? null
      : withParam(withParam(databasePath(entity), 'tab', 'sessions'), 'at', String(at));
  return (
    <div
      className="active-detail__binds"
      data-testid="active-db-sessions"
      data-status={d.status}
      data-entity={entity ?? ''}
    >
      <span className="active-detail__label">{t('active:dbSessions.title')}</span>
      {entity !== null && (
        <Link to={databasePath(entity)} data-testid="active-db-link">
          {d.entity_name === null ? entity : <SafeText value={d.entity_name} />}
        </Link>
      )}
      {d.status === 'ok' ? (
        <ul className="active-detail__bind-list" data-testid="active-db-session-list">
          {d.sessions.map((m) => (
            <li key={String(m.session.session_id)} data-match={m.match}>
              {entity === null ? (
                <SafeText value={m.session.session_id} mono />
              ) : (
                <Link to={sessionHref(entity, m.session)} data-testid="active-db-session">
                  <SafeText value={m.session.session_id} mono />
                </Link>
              )}{' '}
              <span className="cmd-badge">{t(`active:dbSessions.match.${m.match}`)}</span>
            </li>
          ))}
        </ul>
      ) : (
        <span className="active-muted" data-testid="active-db-status">
          {t(`active:dbSessions.status.${d.status}`)}
        </span>
      )}
      {sessionsHref !== null && at !== null && (
        <Link to={sessionsHref} data-testid="active-db-snapshot">
          {t('active:dbSessions.openSnapshot', { at: format.dateTime(at) })}
        </Link>
      )}
    </div>
  );
}
