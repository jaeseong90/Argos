// SPDX-License-Identifier: Apache-2.0
//
// Saved topology maps (docs/25 §2.4, ADR-0011 C-322): the list of maps with how each is arranged,
// and for operators the form of a map (name, description, scope: teams, namespaces, device types,
// tags and devices, unmanaged neighbours, dependencies, the high-utilisation threshold) and its
// deletion. A map is replaced whole with the version read (409 version_conflict: nothing is
// overwritten); its layout is kept as it is (the map screen arranges it).
import { useEffect, useId, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { listNetworkDevices } from '../../api/network';
import {
  annotationsRequest,
  createTopologyMap,
  deleteTopologyMap,
  getTopologyMap,
  updateTopologyMap,
  type TopologyMapDetail,
  type TopologyMapRequest,
} from '../../api/topology';
import type { Untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';
import { hasControlCharacter } from '../../state/urlState';
import { Dialog } from '../custom-dashboards/Dialog';
import { toFormOutcome } from '../facility/outcome';
import { splitList } from '../network/model';

import { MAP_DEVICE_TYPES } from './labels';

import '../custom-dashboards/customDashboards.css';

/** Most devices a map names (the server's limit). */
const MAX_SCOPE_DEVICES = 500;
const MAX_NAME = 64;
const MAX_DESCRIPTION = 256;

interface ScopeDevice {
  readonly id: string;
  readonly name: Untrusted | string;
}

interface Draft {
  readonly name: string;
  readonly description: string;
  readonly teams: string;
  readonly namespaces: string;
  readonly tags: string;
  readonly types: readonly string[];
  readonly devices: readonly ScopeDevice[];
  readonly includeUnmanaged: boolean;
  readonly includeDependencies: boolean;
  readonly utilThreshold: string;
}

function draftOf(detail: TopologyMapDetail | null, names: ReadonlyMap<string, Untrusted>): Draft {
  if (detail === null) {
    return {
      name: '',
      description: '',
      teams: '',
      namespaces: '',
      tags: '',
      types: [],
      devices: [],
      includeUnmanaged: true,
      includeDependencies: true,
      utilThreshold: '80',
    };
  }
  const scope = detail.scope;
  return {
    name: String(detail.name),
    description: detail.description === null ? '' : String(detail.description),
    teams: scope.teams.map(String).join(', '),
    namespaces: scope.namespaces.join(', '),
    tags: scope.tags.map(String).join(', '),
    types: scope.device_types,
    devices: scope.devices.map((id) => ({ id, name: names.get(id) ?? id })),
    includeUnmanaged: scope.include_unmanaged,
    includeDependencies: scope.include_dependencies,
    utilThreshold: String(scope.util_threshold),
  };
}

type Problem = 'name' | 'nameLong' | 'description' | 'control' | 'threshold';

function problemOf(draft: Draft): Problem | null {
  if (draft.name.trim() === '') return 'name';
  if (Array.from(draft.name).length > MAX_NAME) return 'nameLong';
  if (Array.from(draft.description).length > MAX_DESCRIPTION) return 'description';
  if (
    hasControlCharacter(draft.name) ||
    hasControlCharacter(draft.description.replace(/[\n\t]/g, '')) ||
    [draft.teams, draft.namespaces, draft.tags].some(hasControlCharacter)
  ) {
    return 'control';
  }
  const threshold = Number(draft.utilThreshold);
  if (!Number.isInteger(threshold) || threshold < 50 || threshold > 99) return 'threshold';
  return null;
}

/** The values of a comma-separated list, each once. */
function valuesOf(text: string): string[] {
  return [...new Set(splitList(text))];
}

function requestOf(draft: Draft, detail: TopologyMapDetail | null): TopologyMapRequest {
  const kept = detail === null ? null : annotationsRequest(detail.annotations);
  return {
    name: draft.name.trim(),
    ...(draft.description.trim() === '' ? {} : { description: draft.description }),
    scope: {
      teams: valuesOf(draft.teams),
      namespaces: valuesOf(draft.namespaces),
      device_types: [...draft.types],
      tags: valuesOf(draft.tags),
      devices: draft.devices.map((d) => d.id),
      include_unmanaged: draft.includeUnmanaged,
      include_dependencies: draft.includeDependencies,
      util_threshold: Number(draft.utilThreshold),
    },
    // The layout and the annotations stay as they are: the map screen arranges them (the request
    // replaces the map whole, so annotations left out would be none).
    layout_mode: detail?.layout_mode ?? 'auto',
    layout: detail?.layout ?? {},
    ...(detail === null ? {} : { version: detail.version }),
    ...(kept === null ? {} : { annotations: kept }),
  };
}

function DeviceScope({
  devices,
  onChange,
}: {
  readonly devices: readonly ScopeDevice[];
  readonly onChange: (devices: readonly ScopeDevice[]) => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const id = useId();
  const [q, setQ] = useState('');
  const [found, setFound] = useState<readonly ScopeDevice[] | null>(null);
  const query = q.trim();
  useEffect(() => {
    if (query.length < 2) return undefined;
    let live = true;
    const timer = setTimeout(() => {
      listNetworkDevices({ q: query, limit: 10 }).then(
        (rows) => {
          if (live) setFound(rows.data.map((r) => ({ id: r.entity_id, name: r.name })));
        },
        () => {
          if (live) setFound([]);
        },
      );
    }, 250);
    return () => {
      live = false;
      clearTimeout(timer);
    };
  }, [query]);
  const chosen = new Set(devices.map((d) => d.id));
  return (
    <div className="cdash-field">
      <label className="cdash-field__label" htmlFor={id}>
        {t('topology:maps.devices')}
      </label>
      {devices.length === 0 ? null : (
        <ul className="topo-map-devices" data-testid="topo-map-devices">
          {devices.map((d) => (
            <li key={d.id}>
              <SafeText value={d.name} />{' '}
              <button
                type="button"
                className="control-button control-button--ghost"
                onClick={() => {
                  onChange(devices.filter((x) => x.id !== d.id));
                }}
                data-testid="topo-map-device-remove"
              >
                {t('topology:maps.deviceRemove')}
                <span className="visually-hidden">
                  {' '}
                  <SafeText value={d.name} />
                </span>
              </button>
            </li>
          ))}
        </ul>
      )}
      <input
        id={id}
        type="search"
        className="ndm-input"
        value={q}
        maxLength={200}
        disabled={devices.length >= MAX_SCOPE_DEVICES}
        placeholder={t('topology:maps.deviceSearch')}
        onChange={(event) => {
          setQ(event.target.value);
        }}
        data-testid="topo-map-device-search"
      />
      {query.length < 2 || found === null ? null : found.length === 0 ? (
        <p className="ndm-muted" role="status">
          {t('topology:maps.deviceNone')}
        </p>
      ) : (
        <ul className="facility-entity__results" data-testid="topo-map-device-results">
          {found.map((d) => (
            <li key={d.id}>
              <button
                type="button"
                className="facility-entity__choice"
                disabled={chosen.has(d.id)}
                onClick={() => {
                  onChange([...devices, d]);
                  setQ('');
                  setFound(null);
                }}
                data-testid="topo-map-device-choice"
                data-id={d.id}
              >
                <SafeText value={d.name} />
              </button>
            </li>
          ))}
        </ul>
      )}
      <span className="ndm-muted">{t('topology:maps.devicesHint')}</span>
    </div>
  );
}

export interface TopologyMapFormProps {
  /** The map to change, or null for a new one. */
  readonly mapId: string | null;
  /** Names of nodes the screen knows (the scope's devices are ids). */
  readonly names: ReadonlyMap<string, Untrusted>;
  readonly onSaved: (mapId: string) => void;
  readonly onDeleted: () => void;
  readonly onClose: () => void;
}

/** The form of a new map or of `mapId` (read first: its scope, layout and version). */
export function TopologyMapForm({
  mapId,
  names,
  onSaved,
  onDeleted,
  onClose,
}: TopologyMapFormProps) {
  const [detail, setDetail] = useState<TopologyMapDetail | null | 'loading' | 'failed'>(
    mapId === null ? null : 'loading',
  );
  useEffect(() => {
    if (mapId === null) return undefined;
    let live = true;
    getTopologyMap(mapId).then(
      (answer) => {
        if (live) setDetail(answer.data);
      },
      () => {
        if (live) setDetail('failed');
      },
    );
    return () => {
      live = false;
    };
  }, [mapId]);
  if (detail === 'loading' || detail === 'failed') {
    return <MapFormShell failed={detail === 'failed'} onClose={onClose} />;
  }
  return (
    <MapFormBody
      key={detail === null ? 'new' : `${detail.id}:${String(detail.version)}`}
      detail={detail}
      names={names}
      onSaved={onSaved}
      onDeleted={onDeleted}
      onClose={onClose}
      onReload={() => {
        if (mapId !== null) {
          setDetail('loading');
          getTopologyMap(mapId).then(
            (answer) => {
              setDetail(answer.data);
            },
            () => {
              setDetail('failed');
            },
          );
        }
      }}
    />
  );
}

function MapFormShell({
  failed,
  onClose,
}: {
  readonly failed: boolean;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  return (
    <Dialog
      open
      title={t('topology:maps.edit')}
      onClose={onClose}
      size="narrow"
      data-testid="topo-map-form"
    >
      <p className={failed ? 'cdash-field__error' : 'ndm-muted'} role={failed ? 'alert' : 'status'}>
        {failed ? t('topology:maps.loadFailed') : t('topology:maps.loading')}
      </p>
    </Dialog>
  );
}

function MapFormBody({
  detail,
  names,
  onSaved,
  onDeleted,
  onClose,
  onReload,
}: {
  readonly detail: TopologyMapDetail | null;
  readonly names: ReadonlyMap<string, Untrusted>;
  readonly onSaved: (mapId: string) => void;
  readonly onDeleted: () => void;
  readonly onClose: () => void;
  readonly onReload: () => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const ids = useId();
  const [draft, setDraft] = useState<Draft>(() => draftOf(detail, names));
  const [touched, setTouched] = useState(false);
  const [busy, setBusy] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [server, setServer] = useState<'conflict' | 'nameTaken' | 'failed' | null>(null);
  const problem = problemOf(draft);
  const set = (patch: Partial<Draft>) => {
    setDraft((d) => ({ ...d, ...patch }));
    setServer(null);
  };
  const save = async () => {
    setTouched(true);
    if (problem !== null) return;
    setBusy(true);
    try {
      const body = requestOf(draft, detail);
      const answer =
        detail === null ? await createTopologyMap(body) : await updateTopologyMap(detail.id, body);
      onSaved(answer.data.id);
    } catch (error) {
      const outcome = toFormOutcome(error);
      setServer(
        outcome.kind === 'conflict'
          ? 'conflict'
          : outcome.kind === 'field' && outcome.field === 'name'
            ? 'nameTaken'
            : 'failed',
      );
    } finally {
      setBusy(false);
    }
  };
  const remove = async () => {
    if (detail === null) return;
    setBusy(true);
    try {
      await deleteTopologyMap(detail.id, detail.version);
      onDeleted();
    } catch (error) {
      setServer(toFormOutcome(error).kind === 'conflict' ? 'conflict' : 'failed');
      setConfirmDelete(false);
    } finally {
      setBusy(false);
    }
  };
  const problemText: Record<Problem, string> = {
    name: t('topology:facility.form.required'),
    nameLong: t('topology:facility.form.tooLong', { max: MAX_NAME }),
    description: t('topology:facility.form.tooLong', { max: MAX_DESCRIPTION }),
    control: t('topology:facility.form.control'),
    threshold: t('topology:facility.form.range', { min: 50, max: 99 }),
  };
  return (
    <Dialog
      open
      title={detail === null ? t('topology:maps.create') : t('topology:maps.edit')}
      onClose={onClose}
      size="narrow"
      data-testid="topo-map-form"
      footer={
        <>
          {detail === null ? null : confirmDelete ? (
            <button
              type="button"
              className="control-button cdash-danger"
              disabled={busy}
              onClick={() => {
                void remove();
              }}
              data-testid="topo-map-delete-confirm"
            >
              {t('topology:maps.delete')}
            </button>
          ) : (
            <button
              type="button"
              className="control-button cdash-danger"
              disabled={busy}
              onClick={() => {
                setConfirmDelete(true);
              }}
              data-testid="topo-map-delete"
            >
              {t('topology:maps.delete')}
            </button>
          )}
          <button type="button" className="control-button" onClick={onClose} disabled={busy}>
            {t('topology:maps.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={busy}
            onClick={() => {
              void save();
            }}
            data-testid="topo-map-save"
          >
            {t('topology:maps.save')}
          </button>
        </>
      }
    >
      {confirmDelete ? (
        <p className="cdash-field__error" role="alert" data-testid="topo-map-delete-warning">
          {t('topology:maps.deleteConfirm')}
        </p>
      ) : null}
      {server === null ? null : (
        <p className="cdash-field__error" role="alert" data-testid={`topo-map-${server}`}>
          {server === 'conflict'
            ? t('topology:facility.edit.conflict')
            : server === 'nameTaken'
              ? t('topology:maps.nameTaken')
              : t('topology:maps.failed')}{' '}
          {server === 'conflict' ? (
            <button type="button" className="control-button" onClick={onReload}>
              {t('topology:facility.edit.reload')}
            </button>
          ) : null}
        </p>
      )}
      {touched && problem !== null ? (
        <p className="cdash-field__error" role="alert" data-testid="topo-map-problem">
          {problemText[problem]}
        </p>
      ) : null}
      <Field htmlFor={`${ids}-name`} label={t('topology:maps.name')}>
        <input
          id={`${ids}-name`}
          type="text"
          className="ndm-input"
          value={draft.name}
          aria-invalid={
            touched && (problem === 'name' || problem === 'nameLong') ? true : undefined
          }
          onChange={(event) => {
            set({ name: event.target.value });
          }}
          data-testid="topo-map-name"
        />
      </Field>
      <Field htmlFor={`${ids}-description`} label={t('topology:maps.description')}>
        <textarea
          id={`${ids}-description`}
          className="ndm-input"
          rows={2}
          value={draft.description}
          onChange={(event) => {
            set({ description: event.target.value });
          }}
          data-testid="topo-map-description"
        />
      </Field>
      <Field
        htmlFor={`${ids}-teams`}
        label={t('topology:maps.teams')}
        hint={t('topology:maps.listHint')}
      >
        <input
          id={`${ids}-teams`}
          type="text"
          className="ndm-input"
          value={draft.teams}
          onChange={(event) => {
            set({ teams: event.target.value });
          }}
          data-testid="topo-map-teams"
        />
      </Field>
      <Field htmlFor={`${ids}-namespaces`} label={t('topology:maps.namespaces')}>
        <input
          id={`${ids}-namespaces`}
          type="text"
          className="ndm-input"
          value={draft.namespaces}
          onChange={(event) => {
            set({ namespaces: event.target.value });
          }}
          data-testid="topo-map-namespaces"
        />
      </Field>
      <Field htmlFor={`${ids}-tags`} label={t('topology:maps.tags')}>
        <input
          id={`${ids}-tags`}
          type="text"
          className="ndm-input"
          value={draft.tags}
          onChange={(event) => {
            set({ tags: event.target.value });
          }}
          data-testid="topo-map-tags"
        />
      </Field>
      <fieldset className="cdash-field topo-map-types">
        <legend className="cdash-field__label">{t('topology:maps.deviceTypes')}</legend>
        {MAP_DEVICE_TYPES.map((type) => (
          <label key={type} className="topo-toolbar__check">
            <input
              type="checkbox"
              checked={draft.types.includes(type)}
              onChange={(event) => {
                set({
                  types: event.target.checked
                    ? [...draft.types, type]
                    : draft.types.filter((x) => x !== type),
                });
              }}
              data-testid={`topo-map-type-${type}`}
            />{' '}
            {t(`topology:type.${type}`)}
          </label>
        ))}
      </fieldset>
      <DeviceScope
        devices={draft.devices}
        onChange={(devices) => {
          set({ devices });
        }}
      />
      <label className="topo-toolbar__check">
        <input
          type="checkbox"
          checked={draft.includeUnmanaged}
          onChange={(event) => {
            set({ includeUnmanaged: event.target.checked });
          }}
          data-testid="topo-map-unmanaged"
        />{' '}
        {t('topology:maps.includeUnmanaged')}
      </label>
      <label className="topo-toolbar__check">
        <input
          type="checkbox"
          checked={draft.includeDependencies}
          onChange={(event) => {
            set({ includeDependencies: event.target.checked });
          }}
          data-testid="topo-map-dependencies"
        />{' '}
        {t('topology:maps.includeDependencies')}
      </label>
      <Field htmlFor={`${ids}-threshold`} label={t('topology:maps.utilThreshold')}>
        <input
          id={`${ids}-threshold`}
          type="number"
          inputMode="numeric"
          min={50}
          max={99}
          step={1}
          className="ndm-input"
          value={draft.utilThreshold}
          aria-invalid={touched && problem === 'threshold' ? true : undefined}
          onChange={(event) => {
            set({ utilThreshold: event.target.value });
          }}
          data-testid="topo-map-threshold"
        />
      </Field>
    </Dialog>
  );
}

/** One labelled field of the map form. */
function Field({
  htmlFor,
  label,
  hint,
  children,
}: {
  readonly htmlFor: string;
  readonly label: string;
  readonly hint?: string;
  readonly children: ReactNode;
}) {
  return (
    <div className="cdash-field">
      <label className="cdash-field__label" htmlFor={htmlFor}>
        {label}
      </label>
      {children}
      {hint === undefined ? null : <span className="ndm-muted">{hint}</span>}
    </div>
  );
}
