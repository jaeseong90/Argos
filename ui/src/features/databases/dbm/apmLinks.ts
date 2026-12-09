// SPDX-License-Identifier: Apache-2.0
//
// APM -> database monitoring links (docs/21 §8 "APM 연결", ADR-0011 C-306): the DB query page of
// each SQL statement of an application that database monitoring knows. Only statements with a link
// get one (no dead links); a server without the link reader, or a failed read, gives none and says
// nothing (the APM screen stays as it was). The labels are the calling screen's own texts.
import { useMemo } from 'react';

import { useDbmLinks } from '../../../api/dbm';
import { hrefWithState } from '../../../routes/navigation';
import type { CommonState } from '../../../state/urlState';

import { databaseQueryPath } from './paths';

/** sql_id -> the DB query page, carrying the global keys of `state` (time range). */
export function useDbmQueryHrefs(
  appId: number | null,
  sqlIds: readonly (string | null | undefined)[],
  state: Partial<CommonState>,
): ReadonlyMap<string, string> {
  const ids = useMemo(
    () => sqlIds.filter((id): id is string => typeof id === 'string' && id !== ''),
    [sqlIds],
  );
  const links = useDbmLinks(appId, ids);
  return useMemo(() => {
    const out = new Map<string, string>();
    for (const link of links.data?.data ?? []) {
      if (link.signature !== '0' && !out.has(link.sql_id)) {
        out.set(
          link.sql_id,
          hrefWithState(databaseQueryPath(link.entity_id, link.signature), state),
        );
      }
    }
    return out;
  }, [links.data, state]);
}
