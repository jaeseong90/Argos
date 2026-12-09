// SPDX-License-Identifier: Apache-2.0
//
// The E2E stack's memory budget (docs/18 §13: at most 5 GiB per run): the sum of the limits of
// every container one run starts (stack, seeded targets, the Playwright container of e2e:docker),
// and the ClickHouse RAM variables of its limit.
import { describe, expect, it } from 'vitest';

import { DBM_TARGET_MEMORY_BYTES } from './seed/dbmTarget';
import { DEVICES, SNMPSIM_MEMORY_BYTES, TRAPPER_MEMORY_BYTES } from './seed/ndmDevices';
import {
  CLICKHOUSE_MEMORY_BYTES,
  clickHouseMemoryEnv,
  PLAYWRIGHT_MEMORY_BYTES,
  POSTGRES_MEMORY_BYTES,
  SERVER_MEMORY_BYTES,
  STACK_MEMORY_BYTES,
} from './stack';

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
