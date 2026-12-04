// SPDX-License-Identifier: Apache-2.0
//
// The label of a step type badge (docs/15 §8, ADR-0010 C-279 (9)). The step type decides the
// badge's tone; an outgoing call whose host names its protocol shows that protocol instead of the
// type: a Redis command (an outgoing-call step, host redis://…) reads "Redis", not "HTTP", and a
// Kafka send (a MESSAGE step, host kafka://…) "Kafka"; any other MESSAGE step stays "Message".
// The trace labels its rows the same way: an external node by its host, and the call to a
// transaction the agent named after a Kafka topic (a consumer, service kafka:<topic>) as a Kafka
// message.

/** Step types with a label of their own (others show "Other"). */
const STEP_TYPES = [
  'sql',
  'dbc',
  'commit',
  'rollback',
  'http',
  'method',
  'async',
  'error',
  'stack',
  'message',
  'summary',
] as const;

/** The i18n key part of a step type (`tx:stepType.<key>`); also the tone of its badge. */
export type StepTypeKey = (typeof STEP_TYPES)[number] | 'unknown';

/** The i18n key part of a badge label (`tx:stepType.<key>`): the type or the call's protocol. */
export type StepLabelKey = StepTypeKey | 'redis' | 'kafka';

/** Hosts of Redis commands (`redis://host:port`, `rediss://` with TLS). */
const REDIS_HOST = /^rediss?:\/\//i;
/** Hosts of Kafka sends (`kafka://<first bootstrap host:port>`). */
const KAFKA_HOST = /^kafka:\/\//i;
/** Service names of Kafka listener transactions (`kafka:<topic>`). */
const KAFKA_SERVICE = /^kafka:/i;

/** The i18n key part of a step type. */
export function stepTypeKey(type: string): StepTypeKey {
  const lower = type.toLowerCase();
  return STEP_TYPES.find((known) => known === lower) ?? 'unknown';
}

/**
 * The label of a step's badge: "Redis" for an outgoing call (HTTP step) to a `redis://` host,
 * "Kafka" for a MESSAGE step to a `kafka://` host, the step type otherwise.
 */
export function stepLabelKey(type: string, host?: string | null): StepLabelKey {
  const key = stepTypeKey(type);
  const value = host?.trimStart() ?? '';
  if (key === 'http' && REDIS_HOST.test(value)) {
    return 'redis';
  }
  if (key === 'message' && KAFKA_HOST.test(value)) {
    return 'kafka';
  }
  return key;
}

/** The badge of a trace external node (`trace:row.<key>`): Redis, Kafka or External. */
export function externalLabelKey(host: string | null): 'redis' | 'kafka' | 'external' {
  const value = host?.trimStart() ?? '';
  if (REDIS_HOST.test(value)) {
    return 'redis';
  }
  if (KAFKA_HOST.test(value)) {
    return 'kafka';
  }
  return 'external';
}

/**
 * The label of a trace call row (`trace:row.<key>`): a Kafka message when the callee is a Kafka
 * listener transaction (service `kafka:<topic>`), an HTTP call otherwise.
 */
export function callLabelKey(calleeService: string | null): 'call' | 'callKafka' {
  return KAFKA_SERVICE.test(calleeService?.trimStart() ?? '') ? 'callKafka' : 'call';
}
