// SPDX-License-Identifier: Apache-2.0
//
// The outcome of a facility or topology write as the forms show it (docs/25 §3.3, ADR-0011 C-322):
// 409 version_conflict (someone else changed it: nothing was overwritten), a field refusal
// (400 with a field detail, 409 with a name detail), or a failure.
import { isApiError } from '../../api/errors';

import type { FormOutcome } from './FacilityForm';

export function toFormOutcome(error: unknown): FormOutcome {
  if (!isApiError(error)) return { kind: 'failed' };
  if (error.status === 409 && error.code === 'version_conflict') return { kind: 'conflict' };
  const detail = error.details.find((d) => d.field !== null);
  if ((error.status === 400 || error.status === 409 || error.status === 422) && detail?.field) {
    return { kind: 'field', field: detail.field, reason: detail.reason };
  }
  return { kind: 'failed' };
}
