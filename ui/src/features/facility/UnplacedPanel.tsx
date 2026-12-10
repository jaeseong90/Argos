// SPDX-License-Identifier: Apache-2.0
//
// Unplaced equipment (docs/26 4.6, ADR-0011 C-328): the monitored network devices, hosts and
// databases no rack holds (`GET /facility/unplaced`, by name, 200 a page, "Load more" while the
// server has more), searched by name or address and filtered by kind. An entry is dragged onto a
// unit of the rack elevation, or placed from the keyboard: "Place" opens the unit, size and face
// choice (only units where it fits are offered) and adds it to the rack's draft. Entities already
// placed in this session are left out. Names and addresses are collected text: SafeText only.
import { useEffect, useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  listUnplacedEntities,
  type FacilityEntityKind,
  type FacilityUnplacedEntity,
} from '../../api/facility';
import { SafeText } from '../../components/SafeText';

import { healthOf } from './model/floor';
import { FACES, freeStarts, ITEM_U_MAX, type Face, type Rack, type RackItem } from './model/rack';

interface UnplacedPage {
  readonly key: string;
  readonly entries: readonly FacilityUnplacedEntity[];
  readonly cursor: string | null;
  readonly failed: boolean;
}

const NO_ENTRIES: readonly FacilityUnplacedEntity[] = [];

/** The drag payload type of the facility editors. */
export const FACILITY_DRAG_TYPE = 'application/x-argos-facility';

export interface UnplacedPanelProps {
  readonly rack: Rack;
  readonly items: readonly RackItem[];
  /** Entity ids already placed in this session's draft. */
  readonly placed: ReadonlySet<string>;
  readonly onPlace: (
    entity: FacilityUnplacedEntity,
    uStart: number,
    uSize: number,
    face: Face,
  ) => void;
  /** The entries the panel holds (a drop names its entity by id only). */
  readonly onSeen?: (entries: readonly FacilityUnplacedEntity[]) => void;
}

const KINDS: readonly (FacilityEntityKind | 'all')[] = [
  'all',
  'network_device',
  'host',
  'database',
];
const DEBOUNCE_MS = 250;

export function UnplacedPanel({ rack, items, placed, onPlace, onSeen }: UnplacedPanelProps) {
  const { t } = useTranslation(['common', 'topology']);
  const ids = useId();
  const [kind, setKind] = useState<FacilityEntityKind | 'all'>('all');
  const [text, setText] = useState('');
  const [q, setQ] = useState('');
  // The page of the current search (kind and text); another search's page counts as loading.
  const key = `${kind}\n${q}`;
  const [page, setPage] = useState<UnplacedPage | null>(null);
  const [loadingMore, setLoadingMore] = useState(false);
  const [placing, setPlacing] = useState<string | null>(null);

  useEffect(() => {
    const timer = setTimeout(() => {
      setQ(text.trim());
    }, DEBOUNCE_MS);
    return () => {
      clearTimeout(timer);
    };
  }, [text]);

  useEffect(() => {
    const controller = new AbortController();
    listUnplacedEntities({ kind: kind === 'all' ? null : kind, q }, controller.signal).then(
      (answer) => {
        setPage({
          key,
          entries: answer.data,
          cursor: answer.meta.next_cursor ?? null,
          failed: false,
        });
      },
      () => {
        if (!controller.signal.aborted) setPage({ key, entries: [], cursor: null, failed: true });
      },
    );
    return () => {
      controller.abort();
    };
  }, [kind, q, key]);

  const current = page !== null && page.key === key ? page : null;
  const entries = current?.entries ?? NO_ENTRIES;
  const cursor = current?.cursor ?? null;
  const state: 'loading' | 'ready' | 'failed' =
    current === null || loadingMore ? 'loading' : current.failed ? 'failed' : 'ready';

  const more = (): void => {
    if (cursor === null) return;
    setLoadingMore(true);
    listUnplacedEntities({ kind: kind === 'all' ? null : kind, q, cursor }).then(
      (answer) => {
        setPage((p) =>
          p === null || p.key !== key
            ? p
            : {
                ...p,
                entries: [...p.entries, ...answer.data],
                cursor: answer.meta.next_cursor ?? null,
              },
        );
        setLoadingMore(false);
      },
      () => {
        setPage((p) => (p === null || p.key !== key ? p : { ...p, failed: true }));
        setLoadingMore(false);
      },
    );
  };

  useEffect(() => {
    onSeen?.(entries);
  }, [entries, onSeen]);

  const shown = entries.filter((e) => !placed.has(e.entity.id));

  return (
    <section
      className="facility-unplaced"
      aria-labelledby={`${ids}-title`}
      data-testid="facility-unplaced"
    >
      <h3 id={`${ids}-title`} className="facility-props__title">
        {t('topology:facilityEditor.unplaced.title')}
      </h3>
      <p className="ndm-muted facility-props__hint">{t('topology:facilityEditor.unplaced.hint')}</p>
      <div className="facility-unplaced__filters">
        <label className="visually-hidden" htmlFor={`${ids}-q`}>
          {t('topology:facilityEditor.unplaced.search')}
        </label>
        <input
          id={`${ids}-q`}
          className="ndm-input"
          type="search"
          maxLength={64}
          placeholder={t('topology:facilityEditor.unplaced.search')}
          value={text}
          onChange={(event) => {
            setText(event.target.value);
          }}
          data-testid="facility-unplaced-search"
        />
        <label className="visually-hidden" htmlFor={`${ids}-kind`}>
          {t('topology:facilityEditor.unplaced.kindLabel')}
        </label>
        <select
          id={`${ids}-kind`}
          className="ndm-input"
          value={kind}
          onChange={(event) => {
            setKind(event.target.value as FacilityEntityKind | 'all');
          }}
          data-testid="facility-unplaced-kind"
        >
          {KINDS.map((k) => (
            <option key={k} value={k}>
              {t(`topology:facilityEditor.unplaced.kind.${k}`)}
            </option>
          ))}
        </select>
      </div>
      {state === 'failed' ? (
        <p className="ndm-muted" role="status">
          {t('topology:facilityEditor.unplaced.failed')}
        </p>
      ) : null}
      {state === 'ready' && shown.length === 0 ? (
        <p className="ndm-muted" data-testid="facility-unplaced-none">
          {t('topology:facilityEditor.unplaced.none')}
        </p>
      ) : null}
      <ul className="facility-unplaced__list">
        {shown.map((entry) => (
          <li
            key={entry.entity.id}
            className="facility-unplaced__entry"
            data-testid="facility-unplaced-entry"
            data-id={entry.entity.id}
          >
            {/* The mouse drag handle; the Place button is the keyboard way. */}
            <div
              className="facility-unplaced__drag"
              role="presentation"
              draggable
              onDragStart={(event) => {
                event.dataTransfer.setData(
                  FACILITY_DRAG_TYPE,
                  JSON.stringify({ type: 'entity', id: entry.entity.id }),
                );
                event.dataTransfer.effectAllowed = 'copy';
              }}
              data-testid="facility-unplaced-drag"
            >
              <span
                className={`facility-health facility-health--${healthOf(entry.status)}`}
                aria-hidden="true"
              />
              <span className="facility-unplaced__name">
                <SafeText value={entry.entity.name} />
                <span className="ndm-muted">
                  {' · '}
                  {t(`topology:facilityEditor.unplaced.kind.${entry.entity.kind}`)}
                  {entry.entity.address === null ? null : (
                    <>
                      {' · '}
                      <SafeText value={entry.entity.address} mono />
                    </>
                  )}
                </span>
              </span>
            </div>
            <button
              type="button"
              className="control-button control-button--dense"
              aria-expanded={placing === entry.entity.id}
              onClick={() => {
                setPlacing(placing === entry.entity.id ? null : entry.entity.id);
              }}
              data-testid="facility-unplaced-place"
            >
              {t('topology:facilityEditor.unplaced.place')}
            </button>
            {placing === entry.entity.id ? (
              <PlaceForm
                rack={rack}
                items={items}
                onPlace={(uStart, uSize, face) => {
                  setPlacing(null);
                  onPlace(entry, uStart, uSize, face);
                }}
              />
            ) : null}
          </li>
        ))}
      </ul>
      {state === 'loading' ? (
        <p className="ndm-muted" role="status">
          {t('topology:facilityEditor.unplaced.loading')}
        </p>
      ) : null}
      {cursor !== null && state === 'ready' ? (
        <button
          type="button"
          className="control-button"
          onClick={more}
          data-testid="facility-unplaced-more"
        >
          {t('topology:facilityEditor.unplaced.more')}
        </button>
      ) : null}
    </section>
  );
}

/** The keyboard placement of one entry: size, face and a unit where it fits. */
function PlaceForm({
  rack,
  items,
  onPlace,
}: {
  readonly rack: Rack;
  readonly items: readonly RackItem[];
  readonly onPlace: (uStart: number, uSize: number, face: Face) => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const ids = useId();
  const [size, setSize] = useState(1);
  const [face, setFace] = useState<Face>('front');
  const starts = freeStarts(rack, items, face, size);
  const [unit, setUnit] = useState<number | null>(null);
  const chosen = unit !== null && starts.includes(unit) ? unit : (starts[0] ?? null);
  return (
    <div
      className="facility-unplaced__form"
      role="group"
      aria-label={t('topology:facilityEditor.unplaced.place')}
    >
      <label htmlFor={`${ids}-u`}>{t('topology:facilityEditor.unplaced.at')}</label>
      <select
        id={`${ids}-u`}
        className="ndm-input"
        value={chosen === null ? '' : String(chosen)}
        disabled={chosen === null}
        onChange={(event) => {
          setUnit(Number(event.target.value));
        }}
        data-testid="facility-unplaced-unit"
      >
        {starts.map((u) => (
          <option key={u} value={u}>
            {t('topology:rack.units', { start: u, end: u + size - 1 })}
          </option>
        ))}
      </select>
      <label htmlFor={`${ids}-size`}>{t('topology:facilityEditor.field.u_size')}</label>
      <input
        id={`${ids}-size`}
        className="ndm-input"
        type="number"
        min={1}
        max={ITEM_U_MAX}
        value={size}
        onChange={(event) => {
          const n = Number(event.target.value);
          if (Number.isInteger(n) && n >= 1 && n <= ITEM_U_MAX) setSize(n);
        }}
        data-testid="facility-unplaced-size"
      />
      <label htmlFor={`${ids}-face`}>{t('topology:facilityEditor.field.face')}</label>
      <select
        id={`${ids}-face`}
        className="ndm-input"
        value={face}
        onChange={(event) => {
          setFace(event.target.value as Face);
        }}
        data-testid="facility-unplaced-face"
      >
        {FACES.map((f) => (
          <option key={f} value={f}>
            {t(`topology:rack.face.${f}`)}
          </option>
        ))}
      </select>
      <button
        type="button"
        className="control-button control-button--primary control-button--dense"
        disabled={chosen === null}
        onClick={() => {
          if (chosen !== null) onPlace(chosen, size, face);
        }}
        data-testid="facility-unplaced-confirm"
      >
        {chosen === null
          ? t('topology:facilityEditor.unplaced.full')
          : t('topology:facilityEditor.unplaced.confirm')}
      </button>
    </div>
  );
}
