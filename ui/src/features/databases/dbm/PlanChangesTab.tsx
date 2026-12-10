// SPDX-License-Identifier: Apache-2.0
//
// Plan changes of a database (docs/26 §2.2 tab 5, ADR-0011 C-326; it replaces the plans tab):
// first the queries whose plan changed in the range (PlanChangeList: when, the plan before and
// after, the average latency and cost before and after, the plan cost change event), then the
// plan picker of any query (PlansTab: its plans and the chosen plan's tree), which is where a
// change opens.
import type { DbmRange } from '../../../api/dbm';

import { PlanChangeList } from './PlanChangeList';
import { PlansTab } from './QueryTabs';

export function PlanChangesTab({
  entityId,
  range,
  queryHref,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly queryHref: (signature: string) => string;
}) {
  return (
    <div className="dbm-panel" data-testid="dbm-plan-changes">
      <PlanChangeList entityId={entityId} range={range} queryHref={queryHref} />
      <PlansTab entityId={entityId} range={range} queryHref={queryHref} />
    </div>
  );
}
