// SPDX-License-Identifier: Apache-2.0
//
// The E2E stack's memory budget (docs/18 §13: at most 5 GiB per run): the sum of the limits of
// every container one run starts (stack, seeded targets, the Playwright container of e2e:docker),
// and the ClickHouse RAM variables of its limit; the server's fixed host ports, which
// restart-server keeps.
import { describe, expect, it } from 'vitest';

import { DBM_TARGET_MEMORY_BYTES } from './seed/dbmTarget';
import { DEVICES, SNMPSIM_MEMORY_BYTES, TRAPPER_MEMORY_BYTES } from './seed/ndmDevices';
import {
  CLICKHOUSE_MEMORY_BYTES,
  clickHouseMemoryEnv,
  PLAYWRIGHT_MEMORY_BYTES,
  POSTGRES_MEMORY_BYTES,
  SERVER_MEMORY_BYTES,
  serverPortArgs,
  STACK_MEMORY_BYTES,
} from './stack';
import { freePorts } from './wait';

const GIB = 1024 * 1024 * 1024;

describe('the memory budget of a run', () => {
  it('sums every container limit and stays at 5 GiB or below', () => {
    expect(STACK_MEMORY_BYTES).toBe(
      CLICKHOUSE_MEMORY_BYTES +
        POSTGRES_MEMORY_BYTES +
        SERVER_MEMORY_BYTES +
        DBM_TARGET_MEMORY_BYTES +
        DEVICES.length * SNMPSIM_MEMORY_BYTES +
        TRAPPER_MEMORY_BYTES +
        PLAYWRIGHT_MEMORY_BYTES,
    );
    expect(STACK_MEMORY_BYTES).toBeLessThanOrEqual(5 * GIB);
  });

  it('gives ClickHouse the RAM variables of its limit', () => {
    const env = clickHouseMemoryEnv(CLICKHOUSE_MEMORY_BYTES);
    const server = Number(env.ARGOS_CH_MAX_SERVER_MEMORY_USAGE);
    expect(server).toBeGreaterThan(0);
    expect(server).toBeLessThan(CLICKHOUSE_MEMORY_BYTES);
    expect(Number(env.ARGOS_CH_READER_MAX_MEMORY_USAGE)).toBeLessThan(server);
    expect(Number(env.ARGOS_CH_WRITER_MAX_MEMORY_USAGE)).toBeLessThan(server);
  });
});

describe('the server ports of a run', () => {
  it('publishes the API, management and gRPC ports on fixed 127.0.0.1 host ports, so restart-server keeps them', () => {
    const args = serverPortArgs({ api: 61764, management: 61767, grpc: 61768 });
    expect(args).toEqual([
      '-p',
      '127.0.0.1:61764:61764',
      '-p',
      '127.0.0.1:61767:8081',
      '-p',
      '127.0.0.1:61768:9100',
    ]);
    // No publication leaves the host port to Docker (which picks a new one on every start).
    expect(args.filter((a) => a !== '-p').every((a) => /^127\.0\.0\.1:\d+:\d+$/.test(a))).toBe(
      true,
    );
  });

  it('takes distinct free ports for them', async () => {
    const ports = await freePorts(4);
    expect(new Set(ports).size).toBe(4);
    for (const port of ports) {
      expect(port).toBeGreaterThan(0);
    }
  });
});
