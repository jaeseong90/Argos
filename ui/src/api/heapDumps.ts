// SPDX-License-Identifier: Apache-2.0
//
// Heap dumps of an instance (F-A39, ADR-0010 C-282 (3), SEC-94, docs/14 §4.10) through the
// generated client: the list with the storage figures, deletion, and the download link. A heap
// dump is requested as the `heap_dump` command (api/commands.ts); its record then moves through
// requested → dumping → uploading (with progress) → available, or ends failed / too_large, and is
// polled every two seconds while it is not final. Administrators only (the server answers 403
// otherwise).
//
// The download is a plain link to the server (same-origin cookie, GET): the file streams to disk
// without passing through the page's memory (a heap dump can be gigabytes).
import {
  useMutation,
  useQuery,
  useQueryClient,
  type UseMutationResult,
  type UseQueryResult,
} from '@tanstack/react-query';

import { api, unwrap, type EnvelopeOf } from './client';
import { isApiError } from './errors';
import type { components } from './generated/schema';

export type HeapDump = components['schemas']['HeapDump'];
export type HeapDumpList = components['schemas']['HeapDumpList'];

/** Heap dump states (server HeapDumpRepository). */
export const HEAP_DUMP_STATUSES = [
  'requested',
  'dumping',
  'uploading',
  'available',
  'too_large',
  'failed',
  'deleted',
  'expired',
] as const;
export type HeapDumpStatus = (typeof HEAP_DUMP_STATUSES)[number];

/** States that still change (the list is polled while one is shown). */
const RUNNING: ReadonlySet<string> = new Set(['requested', 'dumping', 'uploading']);

/** States whose stored file and record an administrator may delete. */
const DELETABLE: ReadonlySet<string> = new Set(['available', 'too_large', 'failed']);

/** Why a heap dump failed (server `error_code`); others show as `unknown`. */
export const HEAP_DUMP_ERRORS = [
  'disabled',
  'unsupported',
  'insufficient_space',
  'rejected',
  'cooldown',
  'agent_failed',
  'agent_expired',
  'ttl',
  'timeout',
  'session_ended',
  'invalid_result',
  'no_upload',
  'dump_failed',
  'upload_failed',
  'upload_timeout',
  'storage_full',
  'too_large_for_server',
  'invalid_upload',
  'server_restarted',
] as const;
export type HeapDumpError = (typeof HEAP_DUMP_ERRORS)[number] | 'unknown';

/** Poll interval while a heap dump runs. */
export const HEAP_DUMP_POLL_MS = 2_000;

/** Heap dumps listed. */
export const HEAP_DUMP_LIST_LIMIT = 20;

export function isHeapDumpStatus(value: string): value is HeapDumpStatus {
  return (HEAP_DUMP_STATUSES as readonly string[]).includes(value);
}

export function isRunningHeapDump(dump: Pick<HeapDump, 'status'>): boolean {
  return RUNNING.has(dump.status);
}

export function isDeletableHeapDump(dump: Pick<HeapDump, 'status'>): boolean {
  return DELETABLE.has(dump.status);
}

/** The failure code of a failed heap dump (`unknown` for a code this UI does not know). */
export function heapDumpError(code: string | null | undefined): HeapDumpError | null {
  if (code === null || code === undefined || code === '') {
    return null;
  }
  return (HEAP_DUMP_ERRORS as readonly string[]).includes(code)
    ? (code as HeapDumpError)
    : 'unknown';
}

/** The same-origin download path of an available heap dump (an `<a download>` target). */
export function heapDumpDownloadHref(commandId: string): string {
  return `/api/v1/heap-dumps/${encodeURIComponent(commandId)}/download`;
}

export const heapDumpKeys = {
  instance: (instanceId: number) => ['heap-dumps', 'instance', instanceId] as const,
} as const;

/** `GET /instances/{instanceId}/heap-dumps` (administrators). */
export async function listHeapDumps(
  instanceId: number,
  signal?: AbortSignal,
): Promise<HeapDumpList> {
  const result = await unwrap<EnvelopeOf<'/api/v1/instances/{instanceId}/heap-dumps', 'get'>>(
    api().client.GET('/api/v1/instances/{instanceId}/heap-dumps', {
      params: { path: { instanceId }, query: { limit: HEAP_DUMP_LIST_LIMIT } },
      ...(signal === undefined ? {} : { signal }),
    }),
  );
  return result.data;
}

/** `DELETE /heap-dumps/{commandId}` (administrators): the file and its key are destroyed. */
export async function deleteHeapDump(commandId: string): Promise<HeapDump> {
  const result = await unwrap<EnvelopeOf<'/api/v1/heap-dumps/{commandId}', 'delete'>>(
    api().client.DELETE('/api/v1/heap-dumps/{commandId}', {
      params: { path: { commandId } },
    }),
  );
  return result.data;
}

function retryOnce(failureCount: number, error: Error): boolean {
  return failureCount < 1 && isApiError(error) && (error.kind === 'network' || error.status >= 502);
}

/** The heap dumps of an instance, polled while one of them runs. */
export function useHeapDumps(instanceId: number, enabled = true): UseQueryResult<HeapDumpList> {
  return useQuery({
    queryKey: heapDumpKeys.instance(instanceId),
    queryFn: ({ signal }) => listHeapDumps(instanceId, signal),
    enabled,
    retry: retryOnce,
    refetchInterval: (query) =>
      (query.state.data?.items ?? []).some(isRunningHeapDump) ? HEAP_DUMP_POLL_MS : false,
  });
}

/** Deletes a heap dump; success or failure refreshes the instance's list. */
export function useDeleteHeapDump(
  instanceId: number,
): UseMutationResult<HeapDump, unknown, string> {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (commandId: string) => deleteHeapDump(commandId),
    onSettled: () => client.invalidateQueries({ queryKey: heapDumpKeys.instance(instanceId) }),
  });
}
