// SPDX-License-Identifier: Apache-2.0
//
// The paths of the host and Kafka screens (docs/27 §4, routes/screens.ts) and the screen of an
// entity an incident or alert names (host, Kafka cluster, broker or consumer group, network
// device, database, AWS resource of ADR-0011 C-347).

export const HOSTS_PATH = '/hosts';
export const KAFKA_PATH = '/kafka';
export const AWS_RESOURCES_PATH = '/aws/resources';
export const ADMIN_INTEGRATIONS_PATH = '/admin/integrations';

/** One host, by its entity id. */
export function hostPath(entityId: string): string {
  return `${HOSTS_PATH}/${encodeURIComponent(entityId)}`;
}

/** One Kafka cluster, by its entity id. */
export function kafkaClusterPath(entityId: string): string {
  return `${KAFKA_PATH}/${encodeURIComponent(entityId)}`;
}

/** One consumer group of a cluster. */
export function kafkaGroupPath(clusterEntityId: string, groupEntityId: string): string {
  return `${kafkaClusterPath(clusterEntityId)}/groups/${encodeURIComponent(groupEntityId)}`;
}

/** One AWS resource (an extra metric's resource or a connection's collection), by its entity id. */
export function awsResourcePath(entityId: string): string {
  return `${AWS_RESOURCES_PATH}/${encodeURIComponent(entityId)}`;
}

/** A tab of Administration > Integrations. */
export function integrationsTabPath(tab: 'databases' | 'aws' | 'kafka' | 'hosts'): string {
  return tab === 'databases' ? ADMIN_INTEGRATIONS_PATH : `${ADMIN_INTEGRATIONS_PATH}?tab=${tab}`;
}

/**
 * The screen of an affected entity: a host, a Kafka cluster, a network device or interface or a
 * database by its own id. A broker or consumer group has no address without its cluster (the
 * incident names only the entity), so it opens the Kafka list until its cluster is known
 * (kafkaMemberPath); other kinds have no screen (null).
 */
export function affectedEntityPath(kind: string, entityId: string): string | null {
  switch (kind) {
    case 'host':
      return hostPath(entityId);
    case 'kafka_cluster':
      return kafkaClusterPath(entityId);
    case 'kafka_broker':
    case 'kafka_consumer_group':
      return KAFKA_PATH;
    case 'network_device':
      return `/network/devices/${encodeURIComponent(entityId)}`;
    case 'network_interface':
      return `/network/interfaces/${encodeURIComponent(entityId)}`;
    case 'database':
      return `/databases/${encodeURIComponent(entityId)}`;
    case 'aws_resource':
      return awsResourcePath(entityId);
    default:
      return null;
  }
}

/**
 * The screen of a broker or consumer group once its cluster is known: the cluster page (a broker,
 * whose row is in the brokers table) or the group page.
 */
export function kafkaMemberPath(kind: string, clusterEntityId: string, entityId: string): string {
  return kind === 'kafka_consumer_group'
    ? kafkaGroupPath(clusterEntityId, entityId)
    : kafkaClusterPath(clusterEntityId);
}
