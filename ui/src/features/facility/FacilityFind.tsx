// SPDX-License-Identifier: Apache-2.0
//
// Find in the facility (docs/26 3.1.6, ADR-0011 C-328): a device's name or address, an item's
// label or a rack's name (1 to 64 characters, `GET /facility/search`, at most 50 hits) with where
// it is: site / room / rack and its units. Choosing a hit opens the room with that rack selected
// and pointed out on the floor plan, and the item's units pointed out on the rack's elevation (the
// hit travels in the router's location state: no new address keys). Names, labels and addresses
// are operator or collected text: SafeText only (SEC-131).
import { useEffect, useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { FACILITY_SEARCH_MAX, useFacilitySearch, type FacilitySearchHit } from '../../api/facility';
import { SafeText } from '../../components/SafeText';
import { facilityRoomPath } from '../network/paths';

import './facility.css';

/** What a chosen hit points out (router location state of the room and rack screens). */
export interface FacilityFound {
  readonly rackId: string;
  readonly itemId: string | null;
}

/** The pointed-out rack and item of a location state, if any. */
export function foundOf(state: unknown): FacilityFound | null {
  if (typeof state !== 'object' || state === null) return null;
  const found = (state as { facilityFound?: unknown }).facilityFound;
  if (typeof found !== 'object' || found === null) return null;
  const { rackId, itemId } = found as { rackId?: unknown; itemId?: unknown };
  if (typeof rackId !== 'string') return null;
  return { rackId, itemId: typeof itemId === 'string' ? itemId : null };
}

const DEBOUNCE_MS = 250;

export function FacilityFind({
  'data-testid': testId = 'facility-find',
}: {
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const navigate = useNavigate();
  const id = useId();
  const [text, setText] = useState('');
  const [q, setQ] = useState('');
  useEffect(() => {
    const timer = setTimeout(() => {
      setQ(text.trim());
    }, DEBOUNCE_MS);
    return () => {
      clearTimeout(timer);
    };
  }, [text]);
  const query = useFacilitySearch(q);
  const hits = q === '' ? [] : (query.data?.data ?? []);

  const open = (hit: FacilitySearchHit): void => {
    const found: FacilityFound = { rackId: hit.rack_id, itemId: hit.item_id };
    void navigate(`${facilityRoomPath(hit.room_id)}?rack=${encodeURIComponent(hit.rack_id)}`, {
      state: { facilityFound: found },
    });
  };

  return (
    <div className="facility-find" role="search" data-testid={testId}>
      <label className="visually-hidden" htmlFor={`${id}-q`}>
        {t('topology:facilityEditor.find.label')}
      </label>
      <input
        id={`${id}-q`}
        className="ndm-input facility-find__input"
        type="search"
        maxLength={FACILITY_SEARCH_MAX}
        placeholder={t('topology:facilityEditor.find.placeholder')}
        value={text}
        onChange={(event) => {
          setText(event.target.value);
        }}
        onKeyDown={(event) => {
          if (event.key === 'Enter') {
            event.preventDefault();
            setQ(text.trim());
          } else if (event.key === 'Escape') {
            setText('');
            setQ('');
          }
        }}
        aria-describedby={`${id}-status`}
        data-testid={`${testId}-input`}
      />
      <p id={`${id}-status`} className="visually-hidden" role="status">
        {q === ''
          ? ''
          : query.isFetching && query.data === undefined
            ? t('topology:facilityEditor.find.searching')
            : t('topology:facilityEditor.find.count', { count: hits.length })}
      </p>
      {q === '' ? null : (
        <div className="facility-find__results" data-testid={`${testId}-results`}>
          {query.isError ? (
            <p className="ndm-muted">{t('topology:facilityEditor.find.failed')}</p>
          ) : hits.length === 0 && !query.isFetching ? (
            <p className="ndm-muted" data-testid={`${testId}-none`}>
              {t('topology:facilityEditor.find.none')}
            </p>
          ) : (
            <ul>
              {hits.map((hit, i) => (
                <li key={`${hit.rack_id}-${hit.item_id ?? 'rack'}-${String(i)}`}>
                  <button
                    type="button"
                    className="facility-find__hit"
                    onClick={() => {
                      open(hit);
                    }}
                    data-testid={`${testId}-hit`}
                    data-rack={hit.rack_id}
                    data-item={hit.item_id ?? ''}
                  >
                    <span className="facility-find__what">
                      <span className="ndm-muted">
                        {t(`topology:facilityEditor.find.match.${hit.match}`)}
                      </span>{' '}
                      <strong>
                        <SafeText
                          value={
                            hit.match === 'rack'
                              ? hit.rack
                              : hit.match === 'label'
                                ? (hit.label ?? '')
                                : (hit.entity?.name ?? hit.label ?? '')
                          }
                        />
                      </strong>
                      {hit.match === 'entity' && (hit.entity?.address ?? '') !== '' ? (
                        <span className="ndm-muted">
                          {' '}
                          <SafeText value={hit.entity?.address ?? ''} mono />
                        </span>
                      ) : null}
                    </span>
                    <span className="facility-find__where">
                      <SafeText value={hit.site} />
                      {' / '}
                      <SafeText value={hit.room} />
                      {' / '}
                      <SafeText value={hit.rack} />
                      {hit.u_start === null || hit.u_size === null
                        ? null
                        : ` · ${t('topology:rack.units', {
                            start: hit.u_start,
                            end: hit.u_start + hit.u_size - 1,
                          })}`}
                    </span>
                  </button>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}
    </div>
  );
}
