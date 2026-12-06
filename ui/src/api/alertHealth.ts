// SPDX-License-Identifier: Apache-2.0
//
// The count of the side menu's alert health badge (ADR-0010 C-285 (5)): the critical and warn
// findings of `GET /alerts/health` that the user may see. A module of its own so that the shell
// bundle does not carry the alert screens' API.
import { api, unwrap, type EnvelopeOf } from './client';

type HealthEnvelope = EnvelopeOf<'/api/v1/alerts/health', 'get'>;

/** Critical plus warn findings of the alert setup health check. */
export async function countAlertHealthFindings(signal?: AbortSignal): Promise<number> {
  const result = await unwrap<HealthEnvelope>(
    api().client.GET('/api/v1/alerts/health', signal === undefined ? {} : { signal }),
  );
  return result.data.critical + result.data.warn;
}
