// SPDX-License-Identifier: Apache-2.0
//
// Short names of database and host nodes (docs/15 §9.15, ADR-0010 C-271): without the scheme,
// without the port when that is enough, then cut in the middle keeping the database; the server's
// `<unknown:hash>` marker passes unchanged.
import { describe, expect, it } from 'vitest';

import type { Untrusted } from '../../../api/untrusted';

import {
  chars,
  middleEllipsis,
  NODE_NAME_MAX,
  nodeShortName,
  shortDbName,
  shortHostName,
  withoutScheme,
} from './nodeLabel';

export const REQ = { type: 'req', description: 'F-U11' };

describe('node short names (docs/15 §9.15)', () => {
  it('drops the scheme of hosts and JDBC URLs', () => {
    expect(withoutScheme('https://psp.example:443')).toBe('psp.example:443');
    expect(withoutScheme('psp.example')).toBe('psp.example');
    expect(shortHostName('https://psp.example:443')).toBe('psp.example:443');
    expect(shortDbName('jdbc:postgresql://db-app-01:5432/main')).toBe('db-app-01:5432/main');
  });

  it('keeps a scheme that says what the host is (Redis, Kafka; C-279 A)', () => {
    expect(withoutScheme('http://api.example:80')).toBe('api.example:80');
    expect(withoutScheme('redis://cache-1:6379')).toBe('redis://cache-1:6379');
    expect(shortHostName('kafka://broker-1:9092')).toBe('kafka://broker-1:9092');
    expect(
      chars(shortHostName('redis://session-cache.internal.example:6379')).length,
    ).toBeLessThanOrEqual(NODE_NAME_MAX);
  });

  it('drops the port first, then keeps the database and cuts the host', () => {
    expect(shortDbName('jdbc:postgresql://db-app-01-ro:5432/main')).toBe('db-app-01-ro:5432/main');
    expect(shortDbName('jdbc:postgresql://db-app-01-replica:5432/main')).toBe(
      'db-app-01-replica/main',
    );
    const long = shortDbName('jdbc:postgresql://orders-primary.db.internal.example:5432/orders');
    expect(chars(long).length).toBeLessThanOrEqual(NODE_NAME_MAX);
    expect(long.endsWith('…/orders')).toBe(true);
    expect(long.startsWith('orders-primary')).toBe(true);
  });

  it('cuts long hosts in the middle', () => {
    const host = shortHostName('https://api-10.partner-gateway.example.com:8443');
    expect(chars(host).length).toBeLessThanOrEqual(NODE_NAME_MAX);
    expect(host.startsWith('api-10.')).toBe(true);
    expect(host.endsWith('.com')).toBe(true);
    expect(host).toContain('…');
    expect(middleEllipsis('short')).toBe('short');
  });

  it('keeps the unresolved-name marker for SafeText', () => {
    const marker = '<unknown:4106491601234>' as Untrusted;
    expect(nodeShortName('external', marker)).toBe(marker);
  });
});
