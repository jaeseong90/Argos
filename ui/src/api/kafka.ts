// SPDX-License-Identifier: Apache-2.0
//
// Server calls of the Kafka screens (docs/27 §4, ADR-0011 C-335~C-337): the visible Kafka and MSK
// clusters (`GET /kafka/clusters`), one cluster's brokers, topics and consumer groups
// (`GET /kafka/clusters/{entityId}`), one consumer group's lag per topic
// (`GET /kafka/clusters/{entityId}/groups/{groupEntityId}`) and the MSK facts of the AWS
// integration (`GET /aws/msk/clusters/{entityId}`). Generated types only (03 §3.3); cluster,
// topic, group and host names are collected strings (Untrusted, SafeText only).
import { useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

export type KafkaClusterList = Schemas['ClusterList'];
export type KafkaClusterRow = Schemas['ClusterRow'];
export type KafkaClusterDetail = Schemas['ClusterDetail'];
export type KafkaBroker = Schemas['BrokerRow'];
export type KafkaTopic = Schemas['TopicRow'];
export type KafkaGroup = Schemas['GroupRow'];
export type KafkaGroupDetail = Schemas['GroupDetail'];
export type KafkaGroupTopic = Schemas['GroupTopicRow'];
export type MskCluster = Schemas['MskClusterView'];

/** Refresh of the Kafka screens (the poll interval is 60 seconds by default). */
export const KAFKA_REFRESH_MS = 30_000;

/** Cluster states of the list (docs/27 §4). */
export const KAFKA_CLUSTER_STATES = ['down', 'pending', 'unknown', 'up', 'disabled'] as const;

export const kafkaKeys = {
  all: () => ['kafka'] as const,
  list: () => ['kafka', 'list'] as const,
  cluster: (entityId: string) => ['kafka', 'cluster', entityId] as const,
  group: (entityId: string, groupEntityId: string) =>
    ['kafka', 'group', entityId, groupEntityId] as const,
  msk: (entityId: string) => ['kafka', 'msk', entityId] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

export async function listKafkaClusters(
  signal?: AbortSignal,
): Promise<Enveloped<KafkaClusterList>> {
  return unwrap<EnvelopeOf<'/api/v1/kafka/clusters', 'get'>>(
    api().client.GET('/api/v1/kafka/clusters', signalOf(signal)),
  );
}

export async function getKafkaCluster(
  entityId: string,
  signal?: AbortSignal,
): Promise<KafkaClusterDetail> {
  const result = await unwrap<EnvelopeOf<'/api/v1/kafka/clusters/{entityId}', 'get'>>(
    api().client.GET('/api/v1/kafka/clusters/{entityId}', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

export async function getKafkaGroup(
  entityId: string,
  groupEntityId: string,
  signal?: AbortSignal,
): Promise<KafkaGroupDetail> {
  const result = await unwrap<
    EnvelopeOf<'/api/v1/kafka/clusters/{entityId}/groups/{groupEntityId}', 'get'>
  >(
    api().client.GET('/api/v1/kafka/clusters/{entityId}/groups/{groupEntityId}', {
      params: { path: { entityId, groupEntityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/** The MSK facts of a kafka_cluster entity (404 when it is not an MSK cluster). */
export async function getMskCluster(entityId: string, signal?: AbortSignal): Promise<MskCluster> {
  const result = await unwrap<EnvelopeOf<'/api/v1/aws/msk/clusters/{entityId}', 'get'>>(
    api().client.GET('/api/v1/aws/msk/clusters/{entityId}', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

export function useKafkaClusters(): UseQueryResult<Enveloped<KafkaClusterList>> {
  return useQuery({
    queryKey: kafkaKeys.list(),
    queryFn: ({ signal }) => listKafkaClusters(signal),
    refetchInterval: KAFKA_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useKafkaCluster(entityId: string | null): UseQueryResult<KafkaClusterDetail> {
  return useQuery({
    queryKey: kafkaKeys.cluster(entityId ?? ''),
    queryFn: ({ signal }) => getKafkaCluster(entityId ?? '', signal),
    enabled: entityId !== null,
    refetchInterval: KAFKA_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useKafkaGroup(
  entityId: string | null,
  groupEntityId: string | null,
): UseQueryResult<KafkaGroupDetail> {
  return useQuery({
    queryKey: kafkaKeys.group(entityId ?? '', groupEntityId ?? ''),
    queryFn: ({ signal }) => getKafkaGroup(entityId ?? '', groupEntityId ?? '', signal),
    enabled: entityId !== null && groupEntityId !== null,
    refetchInterval: KAFKA_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useMskCluster(entityId: string, enabled: boolean): UseQueryResult<MskCluster> {
  return useQuery({
    queryKey: kafkaKeys.msk(entityId),
    queryFn: ({ signal }) => getMskCluster(entityId, signal),
    enabled,
    retry: false,
    refetchInterval: KAFKA_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

/** True for the kind string of a Kafka cluster (not in the generated entity kind union). */
function isKafkaCluster(kind: string): boolean {
  return kind === 'kafka_cluster';
}

/** Entity kinds of a Kafka cluster's members (brokers and consumer groups). */
export const KAFKA_MEMBER_KINDS = ['kafka_broker', 'kafka_consumer_group'] as const;

/**
 * The Kafka cluster a broker or consumer group belongs to (its `member_of` relation), or null.
 * Read through the generated client: the entity kinds of the generated relation type stop at the
 * network kinds, so the cluster is recognised by its kind string.
 */
export async function getKafkaClusterOf(
  entityId: string,
  signal?: AbortSignal,
): Promise<string | null> {
  const result = await unwrap<EnvelopeOf<'/api/v1/entities/{entityId}/relations', 'get'>>(
    api().client.GET('/api/v1/entities/{entityId}/relations', {
      params: { path: { entityId } },
      ...(signal === undefined ? {} : { signal }),
    }),
  );
  const cluster = result.data.find(
    (r) => r.relation === 'member_of' && r.direction === 'out' && isKafkaCluster(r.entity.kind),
  );
  return cluster === undefined ? null : cluster.entity.id;
}

export function useKafkaClusterOf(
  entityId: string,
  enabled: boolean,
): UseQueryResult<string | null> {
  return useQuery({
    queryKey: [...kafkaKeys.all(), 'member-of', entityId],
    queryFn: ({ signal }) => getKafkaClusterOf(entityId, signal),
    enabled,
    staleTime: 5 * 60_000,
    retry: false,
  });
}
