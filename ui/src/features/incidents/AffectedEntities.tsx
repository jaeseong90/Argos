// SPDX-License-Identifier: Apache-2.0
//
// The affected entities and owning teams of an incident (ADR-0011 C-337): an incident opened by an
// infrastructure alert names no application but the host, Kafka cluster, broker, consumer group,
// network device or database it is about. Each entity is a link to its screen; a broker or a
// consumer group opens its cluster (or the group page) once its `member_of` cluster is read, the
// Kafka list until then. Names are collected data: text only.
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { KAFKA_MEMBER_KINDS, useKafkaClusterOf } from '../../api/kafka';
import type { Untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';
import { affectedEntityPath, kafkaMemberPath } from '../infra/paths';

export interface AffectedEntity {
  readonly entity_id: string;
  readonly kind: string;
  readonly name: Untrusted;
}

const KINDS = [
  'host',
  'kafka_cluster',
  'kafka_broker',
  'kafka_consumer_group',
  'network_device',
  'network_interface',
  'database',
  'service',
  'instance',
] as const;

function isMemberKind(kind: string): boolean {
  return (KAFKA_MEMBER_KINDS as readonly string[]).includes(kind);
}

function EntityLink({ entity }: { readonly entity: AffectedEntity }) {
  const member = isMemberKind(entity.kind);
  const cluster = useKafkaClusterOf(entity.entity_id, member);
  const path =
    member && typeof cluster.data === 'string'
      ? kafkaMemberPath(entity.kind, cluster.data, entity.entity_id)
      : affectedEntityPath(entity.kind, entity.entity_id);
  if (path === null) {
    return <SafeText value={entity.name} />;
  }
  return (
    <Link to={path} data-testid="incident-affected-link" data-kind={entity.kind}>
      <SafeText value={entity.name} />
    </Link>
  );
}

export function AffectedEntities({ entities }: { readonly entities: readonly AffectedEntity[] }) {
  const { t } = useTranslation(['incidents']);
  if (entities.length === 0) {
    return <span className="incidents-muted">{t('incidents:affected.none')}</span>;
  }
  return (
    <ul className="incident-affected" data-testid="incident-affected-list">
      {entities.map((entity) => {
        const known = (KINDS as readonly string[]).includes(entity.kind)
          ? (entity.kind as (typeof KINDS)[number])
          : null;
        return (
          <li key={entity.entity_id} data-testid="incident-affected-item" data-kind={entity.kind}>
            <span className="incidents-muted">
              {known === null ? entity.kind : t(`incidents:affected.kind.${known}`)}
            </span>{' '}
            <EntityLink entity={entity} />
          </li>
        );
      })}
    </ul>
  );
}

export function IncidentTeams({
  teams,
}: {
  readonly teams: readonly { readonly team_id: string; readonly name: Untrusted }[];
}) {
  const { t } = useTranslation(['incidents']);
  if (teams.length === 0) {
    return <span className="incidents-muted">{t('incidents:affected.noTeams')}</span>;
  }
  return (
    <span data-testid="incident-team-names">
      {teams.map((team, i) => (
        <span key={team.team_id}>
          {i > 0 ? ', ' : null}
          <SafeText value={team.name} />
        </span>
      ))}
    </span>
  );
}
