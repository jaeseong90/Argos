// SPDX-License-Identifier: Apache-2.0
//
// Server calls of Administration > Integrations > Kafka clusters (docs/27 §3.2, §4, ADR-0011
// C-335): the registered Kafka and MSK clusters with the last poll's health (list, create, update,
// delete) and the read-only connection test with unsaved values or a saved cluster's. Generated
// types only (03 §3.3).
//
// Secrets (SEC-52): the SASL password is sent once and never comes back (`password_set` only);
// the form keeps it in component state and nothing here caches or stores it.
import { useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from '../client';
import type { components } from '../generated/schema';

type Schemas = components['schemas'];

export type KafkaClusterConfig = Schemas['ClusterView'];
export type KafkaClusterRequest = Schemas['ClusterRequest'];
export type KafkaWatchedTopicRequest = Schemas['WatchedTopicRequest'];
export type KafkaWatchedTopic = Schemas['WatchedTopicView'];
export type KafkaClusterHealth = Schemas['KafkaClusterHealth'];
export type KafkaClusterTestResult = Schemas['KafkaClusterTestResult'];
export type KafkaClusterTestStep = Schemas['KafkaClusterTestStep'];

/** Most registered clusters (the server's limit_exceeded). */
export const KAFKA_CLUSTERS_MAX = 50;
export const KAFKA_SECURITY_PROTOCOLS = ['plaintext', 'ssl', 'sasl_plaintext', 'sasl_ssl'] as const;
export type KafkaSecurityProtocol = (typeof KAFKA_SECURITY_PROTOCOLS)[number];
export const KAFKA_SASL_MECHANISMS = [
  'scram_sha_512',
  'scram_sha_256',
  'plain',
  'aws_msk_iam',
] as const;
export type KafkaSaslMechanism = (typeof KAFKA_SASL_MECHANISMS)[number];
export const KAFKA_BOOTSTRAP_MAX = 10;
export const KAFKA_WATCHED_TOPICS_MAX = 50;
export const KAFKA_INTERVAL_MIN = 15;
export const KAFKA_INTERVAL_MAX = 300;
export const KAFKA_DEFAULT_INTERVAL = 30;
export const KAFKA_STALL_MIN = 60;
export const KAFKA_STALL_MAX = 3600;
export const KAFKA_DEFAULT_STALL = 300;
export const KAFKA_IDLE_MIN = 60;
export const KAFKA_IDLE_MAX = 86_400;
export const KAFKA_DEFAULT_IDLE = 600;
export const KAFKA_EXPECTED_BROKERS_MAX = 1000;
/** Largest CA bundle the form reads from a file. */
export const KAFKA_CA_BUNDLE_MAX_BYTES = 64 * 1024;

/** Whether the protocol uses TLS (a CA bundle and host name check apply). */
export function usesTls(protocol: KafkaSecurityProtocol): boolean {
  return protocol === 'ssl' || protocol === 'sasl_ssl';
}

/** Whether the protocol signs in with SASL. */
export function usesSasl(protocol: KafkaSecurityProtocol): boolean {
  return protocol === 'sasl_plaintext' || protocol === 'sasl_ssl';
}

/** Whether the mechanism takes a user and a password (MSK IAM signs with AWS credentials). */
export function usesPassword(mechanism: KafkaSaslMechanism): boolean {
  return mechanism !== 'aws_msk_iam';
}

export const kafkaClusterKeys = {
  all: () => ['admin', 'kafka-clusters'] as const,
  list: () => ['admin', 'kafka-clusters', 'list'] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

export async function listKafkaClusterConfigs(
  signal?: AbortSignal,
): Promise<Enveloped<KafkaClusterConfig[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/kafka-clusters', 'get'>>(
    api().client.GET('/api/v1/admin/kafka-clusters', signalOf(signal)),
  );
}

export async function createKafkaCluster(body: KafkaClusterRequest): Promise<KafkaClusterConfig> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/kafka-clusters', 'post'>>(
    api().client.POST('/api/v1/admin/kafka-clusters', { body }),
  );
  return result.data;
}

export async function updateKafkaCluster(
  id: string,
  body: KafkaClusterRequest,
): Promise<KafkaClusterConfig> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/kafka-clusters/{id}', 'put'>>(
    api().client.PUT('/api/v1/admin/kafka-clusters/{id}', { params: { path: { id } }, body }),
  );
  return result.data;
}

export async function deleteKafkaCluster(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/admin/kafka-clusters/{id}', { params: { path: { id } } }),
  );
}

/** Tests unsaved values (read-only Admin API calls; two tests at a time, 429 busy). */
export async function testKafkaCluster(body: KafkaClusterRequest): Promise<KafkaClusterTestResult> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/kafka-clusters/test', 'post'>>(
    api().client.POST('/api/v1/admin/kafka-clusters/test', { body: { cluster: body } }),
  );
  return result.data;
}

/** Tests a saved cluster with these changes (an absent password uses the stored one). */
export async function testSavedKafkaCluster(
  id: string,
  body: KafkaClusterRequest,
): Promise<KafkaClusterTestResult> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/kafka-clusters/{id}/test', 'post'>>(
    api().client.POST('/api/v1/admin/kafka-clusters/{id}/test', {
      params: { path: { id } },
      body: { cluster: body },
    }),
  );
  return result.data;
}

export function useKafkaClusterConfigs(
  enabled = true,
): UseQueryResult<Enveloped<KafkaClusterConfig[]>> {
  return useQuery({
    queryKey: kafkaClusterKeys.list(),
    queryFn: ({ signal }) => listKafkaClusterConfigs(signal),
    enabled,
    refetchInterval: 30_000,
    refetchIntervalInBackground: false,
  });
}
