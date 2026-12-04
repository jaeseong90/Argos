// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { callLabelKey, externalLabelKey, stepLabelKey, stepTypeKey } from './stepLabel';

describe('stepLabelKey (T-UI-088, ADR-0010 C-279 (9))', () => {
  it('labels an outgoing call to a redis:// host "Redis", not "HTTP"', () => {
    expect(stepLabelKey('HTTP', 'redis://127.0.0.1:6379')).toBe('redis');
    expect(stepLabelKey('http', 'rediss://cache.internal:6380')).toBe('redis');
    expect(stepLabelKey('HTTP', 'REDIS://cache:6379')).toBe('redis');
  });

  it('labels a MESSAGE step to a kafka:// host "Kafka", other MESSAGE steps "Message"', () => {
    expect(stepLabelKey('MESSAGE', 'kafka://broker-1:9092')).toBe('kafka');
    expect(stepLabelKey('MESSAGE', 'amqp://mq:5672')).toBe('message');
    expect(stepLabelKey('MESSAGE', null)).toBe('message');
  });

  it('keeps the step type for web hosts, a missing host and a protocol on the wrong type', () => {
    expect(stepLabelKey('HTTP', 'http://pay.internal:8080')).toBe('http');
    expect(stepLabelKey('HTTP', 'https://api.example.com')).toBe('http');
    expect(stepLabelKey('HTTP', undefined)).toBe('http');
    expect(stepLabelKey('HTTP', 'kafka://broker:9092')).toBe('http');
    expect(stepLabelKey('MESSAGE', 'redis://cache:6379')).toBe('message');
    expect(stepLabelKey('SQL', 'redis://cache:6379')).toBe('sql');
    // A host that only contains the word is no Redis host.
    expect(stepLabelKey('HTTP', 'http://redis.internal:8080')).toBe('http');
  });

  it('maps unknown types to "unknown" and keeps the tone key separate from the label', () => {
    expect(stepTypeKey('HTTP')).toBe('http');
    expect(stepTypeKey('FOO')).toBe('unknown');
    expect(stepLabelKey('FOO', 'redis://cache:6379')).toBe('unknown');
  });
});

describe('trace labels (T-UI-088)', () => {
  it('names an external node by its host: Redis, Kafka or External', () => {
    expect(externalLabelKey('redis://cache:6379')).toBe('redis');
    expect(externalLabelKey('kafka://broker:9092')).toBe('kafka');
    expect(externalLabelKey('http://legacy:8080')).toBe('external');
    expect(externalLabelKey(null)).toBe('external');
  });

  it('labels the call to a Kafka listener transaction (service kafka:<topic>) a Kafka message', () => {
    expect(callLabelKey('kafka:orders')).toBe('callKafka');
    expect(callLabelKey('/api/orders/{id}')).toBe('call');
    expect(callLabelKey('jms:orders.queue')).toBe('call');
    expect(callLabelKey(null)).toBe('call');
  });
});
