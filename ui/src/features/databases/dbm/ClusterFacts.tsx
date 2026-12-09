// SPDX-License-Identifier: Apache-2.0
//
// The cluster part of a database's facts line (docs/21 §8 (2), ADR-0011 C-323): the instance's
// replication role (writer, reader, primary, replica), its cluster with every member and their
// roles (each member a link, the open one in bold), and the newest role change (failover) of the
// cluster, called out when it is less than a day old and opening the events tab on role changes.
// An instance in no cluster shows its role only; a server that does not offer the read, or a read
// that fails, leaves the facts line as it was (the tabs still work).
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DatabaseEntity } from '../../../api/databases';
import { getDbmCluster, useDbmRead, type DbmEvent } from '../../../api/dbm';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';

import { isWriterRole, RECENT_ROLE_CHANGE_MS, sortMembers } from './clusters';
import { databasePath } from './paths';

/** Members listed in the facts line; the rest are on the cluster's own page. */
const MEMBERS_SHOWN = 6;

export function useRoleLabel(): (role: string | null) => string {
  const { t, i18n } = useTranslation(['common', 'dbm']);
  return (role) =>
    role === null ? '—' : i18n.exists(`dbm:role.${role}`) ? t(`dbm:role.${role}` as never) : role;
}

export function ClusterFacts({
  database,
  now,
  hrefOf,
  onOpenRoleChanges,
}: {
  readonly database: DatabaseEntity;
  readonly now: number;
  /** A database page link that keeps the screen state (time range). */
  readonly hrefOf: (path: string) => string;
  readonly onOpenRoleChanges: () => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const roleLabel = useRoleLabel();
  const cluster = useDbmRead(database.id, 'cluster', {}, (id, signal) => getDbmCluster(id, signal));
  const data = cluster.data?.data;
  if (data === undefined) {
    return null;
  }
  const own = data.members.find((m) => m.entity_id === database.id) ?? null;
  const role = own?.replication_role ?? null;
  const isCluster = data.cluster_entity_id !== null && data.cluster_entity_id === database.id;
  const members = sortMembers(data.members);
  const shown = members.slice(0, MEMBERS_SHOWN);
  const latest = data.role_changes
    .filter((e) => e.type === 'role_change' && Number.isFinite(e.ts))
    .reduce<DbmEvent | null>((a, e) => (a === null || e.ts > a.ts ? e : a), null);
  const recent = latest !== null && now - latest.ts <= RECENT_ROLE_CHANGE_MS;
  return (
    <>
      {role !== null && !isCluster && (
        <span className="dbm-fact" data-testid="dbm-role-fact">
          <span className="dbm-fact__label">{t('dbm:cluster.role')}</span>
          <span
            className={`dbm-role${isWriterRole(role) ? ' dbm-role--writer' : ''}`}
            data-testid="dbm-role"
            data-role={role}
          >
            {roleLabel(role)}
          </span>
        </span>
      )}
      {data.cluster_entity_id !== null && (
        <span className="dbm-fact dbm-cluster" data-testid="dbm-cluster-fact">
          <span className="dbm-fact__label">{t('dbm:cluster.cluster')}</span>
          {isCluster ? (
            <span>{t('dbm:cluster.members', { count: data.members.length })}</span>
          ) : (
            <Link to={hrefOf(databasePath(data.cluster_entity_id))} data-testid="dbm-cluster-link">
              {data.cluster_name === null ? (
                t('dbm:cluster.unnamed')
              ) : (
                <SafeText value={data.cluster_name} />
              )}
            </Link>
          )}
          <ul className="dbm-cluster__members" aria-label={t('dbm:cluster.memberList')}>
            {shown.map((m) => (
              <li
                key={m.entity_id}
                className="dbm-cluster__member"
                data-testid="dbm-cluster-member"
                data-role={m.replication_role ?? undefined}
                data-current={m.entity_id === database.id ? 'true' : undefined}
              >
                {m.entity_id === database.id ? (
                  <strong aria-current="page">
                    <SafeText value={m.name} />
                  </strong>
                ) : (
                  <Link to={hrefOf(databasePath(m.entity_id))}>
                    <SafeText value={m.name} />
                  </Link>
                )}
                <span
                  className={`dbm-role${isWriterRole(m.replication_role) ? ' dbm-role--writer' : ''}`}
                >
                  {roleLabel(m.replication_role)}
                </span>
              </li>
            ))}
            {members.length > shown.length && (
              <li className="dbm-muted" data-testid="dbm-cluster-more">
                {t('dbm:cluster.more', { count: members.length - shown.length })}
              </li>
            )}
          </ul>
        </span>
      )}
      {latest !== null && (
        <span
          className="dbm-fact"
          data-testid="dbm-role-change"
          data-recent={recent ? 'true' : undefined}
        >
          <span className="dbm-fact__label">{t('dbm:cluster.lastRoleChange')}</span>
          <button
            type="button"
            className={`dbm-text-button${recent ? ' dbm-failover' : ''}`}
            onClick={onOpenRoleChanges}
            data-testid="dbm-role-change-open"
          >
            {t('dbm:cluster.roleChange', {
              from: roleLabel(latest.from_role),
              to: roleLabel(latest.to_role),
              when: format.relative(latest.ts, now),
            })}
          </button>
          {latest.entity_id !== database.id && latest.entity_name !== null && (
            <SafeText value={latest.entity_name} />
          )}
        </span>
      )}
    </>
  );
}
