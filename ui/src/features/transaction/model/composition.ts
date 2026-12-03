// SPDX-License-Identifier: Apache-2.0
//
// The time composition of one transaction for the detail header (docs/15 §9.13 "시간 구성 막대",
// ADR-0010 C-265 (3)): SQL execution, external calls and connection wait from the server's totals
// (`sql.time_ms`, `ext.time_ms`, `sql.wait_ms` of docs/14 §4.6, every call of the transaction,
// profiled or not), and the rest of the response time as code. Connection wait is a part only when
// the detail has some. The parts are cut to the response time (overlapping asynchronous calls can
// add up to more), so the bar never claims more time than the request took.
import {
  clampComposition,
  type CompositionInput,
  type CompositionPart,
} from '../../../components/CompositionBar';
import type { TransactionDetail, TransactionStep } from '../data/transactionApi';

/** The parts of the response time: sql, ext, wait (when present) and code. */
export function transactionComposition(detail: TransactionDetail): CompositionPart[] {
  const parts: CompositionInput[] = [
    { key: 'sql', tone: 'sql', ms: detail.sql.time_ms },
    { key: 'ext', tone: 'ext', ms: detail.ext.time_ms },
  ];
  if (detail.sql.wait_ms > 0) {
    parts.push({ key: 'wait', tone: 'wait', ms: detail.sql.wait_ms });
  }
  return clampComposition(detail.elapsed_ms, parts, 'code');
}

/** Distinct SQL statements (`sql_id`) among the profiled steps; null without SQL steps. */
export function distinctStatements(steps: readonly TransactionStep[]): number | null {
  const ids = new Set<string>();
  let sqlSteps = 0;
  for (const step of steps) {
    if (step.type.toUpperCase() !== 'SQL') {
      continue;
    }
    sqlSteps += 1;
    if (step.sql_id !== undefined) {
      ids.add(step.sql_id);
    }
  }
  return sqlSteps === 0 || ids.size === 0 ? null : ids.size;
}
