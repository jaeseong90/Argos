// SPDX-License-Identifier: Apache-2.0
//
// Maintenance windows (ADR-0010 C-285 (2), docs/14 §4.13 `/alerts/maintenance*`) through the
// generated client: list (with the server's status per window), create, change, end now, delete.
// While a window covers an alert the server keeps evaluating and recording it and holds only its
// notifications; at the end the alerts still firing get one "still firing after maintenance" notice.
import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

export type MaintenanceWindow = components['schemas']['MaintenanceWindow'];
export type MaintenanceWindowRequest = components['schemas']['MaintenanceWindowRequest'];
export type MaintenanceStatus = MaintenanceWindow['status'];

/** Windows at most (the server's limit). */
export const MAINTENANCE_MAX = 200;
/** Characters of a name at most. */
export const MAINTENANCE_NAME_MAX = 100;
/** Characters of a reason at most. */
export const MAINTENANCE_REASON_MAX = 512;
/** Days of a one-off window at most. */
export const MAINTENANCE_MAX_DAYS = 30;
/** Entries of each scope list at most. */
export const MAINTENANCE_LIST_MAX = 50;
/** Weekdays in the API's order. */
export const WEEKDAYS = ['mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'] as const;
export type Weekday = (typeof WEEKDAYS)[number];

type ListEnvelope = EnvelopeOf<'/api/v1/alerts/maintenance', 'get'>;
type CreateEnvelope = EnvelopeOf<'/api/v1/alerts/maintenance', 'post'>;
type UpdateEnvelope = EnvelopeOf<'/api/v1/alerts/maintenance/{windowId}', 'put'>;
type EndEnvelope = EnvelopeOf<'/api/v1/alerts/maintenance/{windowId}/end', 'post'>;

/** Every window the user may see. */
export async function listMaintenance(
  signal?: AbortSignal,
): Promise<Enveloped<MaintenanceWindow[]>> {
  return unwrap<ListEnvelope>(
    api().client.GET('/api/v1/alerts/maintenance', signal === undefined ? {} : { signal }),
  );
}

/** Creates a window. */
export async function createMaintenance(
  request: MaintenanceWindowRequest,
): Promise<MaintenanceWindow> {
  const result = await unwrap<CreateEnvelope>(
    api().client.POST('/api/v1/alerts/maintenance', { body: request }),
  );
  return result.data;
}

/** Changes a window (409 when its version moved). */
export async function updateMaintenance(
  windowId: string,
  request: MaintenanceWindowRequest,
): Promise<MaintenanceWindow> {
  const result = await unwrap<UpdateEnvelope>(
    api().client.PUT('/api/v1/alerts/maintenance/{windowId}', {
      params: { path: { windowId } },
      body: request,
    }),
  );
  return result.data;
}

/** Ends an active window now (409 when it is not active). */
export async function endMaintenance(windowId: string): Promise<MaintenanceWindow> {
  const result = await unwrap<EndEnvelope>(
    api().client.POST('/api/v1/alerts/maintenance/{windowId}/end', {
      params: { path: { windowId } },
    }),
  );
  return result.data;
}

/** Deletes a window. */
export async function deleteMaintenance(windowId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/alerts/maintenance/{windowId}', {
      params: { path: { windowId } },
    }),
  );
}
