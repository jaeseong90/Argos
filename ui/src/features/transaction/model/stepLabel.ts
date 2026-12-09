// SPDX-License-Identifier: Apache-2.0
//
// The label of a step type badge (docs/15 §8, ADR-0010 C-279 (9)). The step type decides the
// badge's tone; an outgoing call whose host names its protocol shows that protocol instead of the
// type: a Redis command (an outgoing-call step, host redis://…) reads "Redis", not "HTTP", and a
// Kafka send (a MESSAGE step, host kafka://…) "Kafka"; any other MESSAGE step stays "Message".
// A MongoDB command (an outgoing-call step, host mongodb://…) reads "MongoDB" and a RabbitMQ send
// (a MESSAGE step, host amqp://…) "RabbitMQ" (ADR-0010 C-281 (1), (2)). A gRPC client call (an
// outgoing-call step, host grpc://…) reads "gRPC" (C-281 (3)).
// The trace labels its rows the same way: an external node by its host, and the call to a
// transaction the agent named after a Kafka topic or a RabbitMQ queue (a consumer, service
// kafka:<topic> or rabbitmq:<queue>) as a Kafka or RabbitMQ message, and the call to a gRPC server
// transaction (service GRPC /<package>.<Service>/<Method>) as a gRPC call.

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
  'jdbc_issue',
] as const;

/** The i18n key part of a step type (`tx:stepType.<key>`); also the tone of its badge. */
export type StepTypeKey = (typeof STEP_TYPES)[number] | 'unknown';

/** The i18n key part of a badge label (`tx:stepType.<key>`): the type or the call's protocol. */
export type StepLabelKey = StepTypeKey | 'redis' | 'kafka' | 'mongodb' | 'rabbitmq' | 'grpc';

/** Hosts of Redis commands (`redis://host:port`, `rediss://` with TLS). */
const REDIS_HOST = /^rediss?:\/\//i;
/** Hosts of Kafka sends (`kafka://<first bootstrap host:port>`). */
const KAFKA_HOST = /^kafka:\/\//i;
/** Service names of Kafka listener transactions (`kafka:<topic>`). */
const KAFKA_SERVICE = /^kafka:/i;
/** Hosts of MongoDB commands (`mongodb://host:port`, a `mongodb+srv` name). */
const MONGODB_HOST = /^mongodb(\+srv)?:\/\//i;
/** Hosts of RabbitMQ sends (`amqp://host:port`, `amqps://` with TLS). */
const AMQP_HOST = /^amqps?:\/\//i;
/** Service names of RabbitMQ listener transactions (`rabbitmq:<queue>`). */
const RABBITMQ_SERVICE = /^rabbitmq:/i;
/** Hosts of gRPC client calls (`grpc://<authority>`). */
const GRPC_HOST = /^grpc:\/\//i;
/** Service names of gRPC server transactions (`GRPC /<package>.<Service>/<Method>`). */
const GRPC_SERVICE = /^GRPC \//;

/** The i18n key part of a step type. */
export function stepTypeKey(type: string): StepTypeKey {
  const lower = type.toLowerCase();
  return STEP_TYPES.find((known) => known === lower) ?? 'unknown';
}

/**
 * The label of a step's badge: "Redis" or "MongoDB" for an outgoing call (HTTP step) to a
 * `redis://` or `mongodb://` host, "Kafka" or "RabbitMQ" for a MESSAGE step to a `kafka://` or
 * `amqp://` host, the step type otherwise.
 */
export function stepLabelKey(type: string, host?: string | null): StepLabelKey {
  const key = stepTypeKey(type);
  const value = host?.trimStart() ?? '';
  if (key === 'http' && REDIS_HOST.test(value)) {
    return 'redis';
  }
  if (key === 'http' && MONGODB_HOST.test(value)) {
    return 'mongodb';
  }
  if (key === 'http' && GRPC_HOST.test(value)) {
    return 'grpc';
  }
  if (key === 'message' && KAFKA_HOST.test(value)) {
    return 'kafka';
  }
  if (key === 'message' && AMQP_HOST.test(value)) {
    return 'rabbitmq';
  }
  return key;
}

/**
 * The badge of a trace external node (key `row.<key>` of the trace namespace): Redis, Kafka,
 * MongoDB, RabbitMQ, gRPC or External.
 */
export function externalLabelKey(
  host: string | null,
): 'redis' | 'kafka' | 'mongodb' | 'rabbitmq' | 'grpc' | 'external' {
  const value = host?.trimStart() ?? '';
  if (REDIS_HOST.test(value)) {
    return 'redis';
  }
  if (KAFKA_HOST.test(value)) {
    return 'kafka';
  }
  if (MONGODB_HOST.test(value)) {
    return 'mongodb';
  }
  if (AMQP_HOST.test(value)) {
    return 'rabbitmq';
  }
  if (GRPC_HOST.test(value)) {
    return 'grpc';
  }
  return 'external';
}

/**
 * The label of a trace call row (key `row.<key>` of the trace namespace): a Kafka or RabbitMQ
 * message when the callee is a Kafka or RabbitMQ listener transaction (service `kafka:<topic>`,
 * `rabbitmq:<queue>`), a gRPC call when it is a gRPC server transaction (service `GRPC /…`), an
 * HTTP call otherwise.
 */
export function callLabelKey(
  calleeService: string | null,
): 'call' | 'callKafka' | 'callRabbitmq' | 'callGrpc' {
  const value = calleeService?.trimStart() ?? '';
  if (KAFKA_SERVICE.test(value)) {
    return 'callKafka';
  }
  if (GRPC_SERVICE.test(value)) {
    return 'callGrpc';
  }
  return RABBITMQ_SERVICE.test(value) ? 'callRabbitmq' : 'call';
}
