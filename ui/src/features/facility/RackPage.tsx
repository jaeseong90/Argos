// SPDX-License-Identifier: Apache-2.0
//
// One rack (`/network/facility/racks/:rackId`, docs/25 §3.2, §3.3, ADR-0011 C-322): where it is
// (site / room links), its elevation (both faces, or one), the selected item's panel (what it is
// monitored as, units, side, key figures, notes, the ports of a network device) and, for operators,
// the editor: mount equipment (search) or a labelled item, drag an item by units (saved at once
// with its version), item and rack settings, remove. Refreshes every 15 seconds; a failed refresh
// keeps the last data under a stale band.
import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router';

import { listEntities } from '../../api/entities';
import { errorInfo, isApiError } from '../../api/errors';
import {
  createFacilityItem,
  deleteFacilityItem,
  deleteFacilityRack,
  facilityKeys,
  updateFacilityItem,
  updateFacilityRack,
  useFacilityRack,
  type FacilityRack,
} from '../../api/facility';
import { listNetworkDevices, useNetworkInterfaces } from '../../api/network';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { useUrlState } from '../../state/useUrlState';
import { FacilityRackQ, RACK_FACES, VIEW_UUID } from '../../state/viewsUrlState';
import { NetworkSections } from '../network/NetworkSections';
import { FACILITY_PATH, facilityRoomPath } from '../network/paths';

import { FacilityForm, type EntityChoice, type FormValues } from './FacilityForm';
import { HealthMark, ItemPanel } from './FacilityParts';
import { entityChoiceOf, itemValues, rackValues } from './formValues';
import { useFigureLabels } from './labels';
import { healthOf } from './model/floor';
import { freeStarts, ITEM_KINDS, type RackItem } from './model/rack';
import { toRack } from './model/wire';
import { toFormOutcome } from './outcome';
import { PortPanel } from './PortPanel';
import { RackElevation } from './RackElevation';

import './facility.css';

/** The equipment search of the mount dialog: devices, hosts and databases by name or address. */
export async function searchEquipment(q: string): Promise<EntityChoice[]> {
  const [devices, hosts, databases] = await Promise.all([
    listNetworkDevices({ q, limit: 10 }).then(
      (r) => r.data,
      () => [],
    ),
    listEntities({ kind: 'host', q, limit: 10 }).then(
      (r) => r.items,
      () => [],
    ),
    listEntities({ kind: 'database', q, limit: 10 }).then(
      (r) => r.items,
      () => [],
    ),
  ]);
  return [
    ...devices.map((d): EntityChoice => ({
      id: d.entity_id,
      kind: 'network_device',
      name: d.name,
      detail: null,
    })),
    ...hosts.map((h): EntityChoice => ({
      id: h.id,
      kind: 'host',
      name: h.name,
      detail: h.identityKey,
    })),
    ...databases.map((d): EntityChoice => ({
      id: d.id,
      kind: 'database',
      name: d.name,
      detail: d.identityKey,
    })),
  ];
}

function DevicePorts({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'topology']);
  const query = useNetworkInterfaces(entityId, { monitored: 'all' });
  if (query.data === undefined) {
    return (
      <p className="ndm-muted" role="status">
        {query.isError
          ? t('topology:facility.item.portsFailed')
          : t('topology:facility.item.portsLoading')}
      </p>
    );
  }
  return (
    <PortPanel
      ports={query.data.data.map((i) => ({
        ifIndex: i.if_index,
        entityId: i.entity_id,
        status: i.status,
        monitored: i.monitored,
        name: i.if_name ?? i.name,
      }))}
    />
  );
}

type Dialog =
  | { readonly kind: 'mount' }
  | { readonly kind: 'item'; readonly item: RackItem }
  | { readonly kind: 'rack' }
  | null;

export function RackPage() {
  const { t } = useTranslation(['common', 'topology', 'network']);
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const raw = useParams().rackId ?? '';
  const rackId = VIEW_UUID.test(raw) ? raw : null;
  const query = useFacilityRack(rackId);
  const notFound =
    rackId === null || (query.isError && isApiError(query.error) && query.error.status === 404);
  return (
    <section
      className="facility-page"
      aria-labelledby="facility-rack-title"
      data-testid="facility-rack-page"
    >
      <PageHeader title={t('topology:facility.page.rackLabel')} titleId="facility-rack-title" />
      <NetworkSections current="facility" />
      {notFound ? (
        <EmptyState
          title={t('topology:facility.page.notFound.title')}
          description={t('topology:facility.page.notFound.description')}
          actions={[
            {
              label: t('topology:facility.page.notFound.back'),
              primary: true,
              onClick: () => {
                void navigate(FACILITY_PATH);
              },
            },
          ]}
          data-testid="facility-not-found"
        />
      ) : query.data === undefined ? (
        query.isPending ? (
          <LoadingState variant="block" slowHint="wait" />
        ) : (
          <ErrorState
            error={errorInfo(query.error)}
            onRetry={() => {
              void query.refetch();
            }}
          />
        )
      ) : (
        <RackView
          rack={query.data.data}
          updatedAt={query.dataUpdatedAt}
          refreshFailed={query.isError}
          onChanged={() => queryClient.invalidateQueries({ queryKey: facilityKeys.all() })}
          onDeleted={(roomId) => {
            void navigate(facilityRoomPath(roomId));
          }}
        />
      )}
    </section>
  );
}

function RackView({
  rack,
  updatedAt,
  refreshFailed,
  onChanged,
  onDeleted,
}: {
  readonly rack: FacilityRack;
  readonly updatedAt: number;
  readonly refreshFailed: boolean;
  readonly onChanged: () => Promise<void>;
  readonly onDeleted: (roomId: string) => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const format = useFormat();
  const figureLabels = useFigureLabels();
  const canEdit = useCan('facility.edit');
  const { state, set } = useUrlState(FacilityRackQ);
  const model = useMemo(() => toRack(rack), [rack]);
  const [editing, setEditing] = useState(false);
  const [dialog, setDialog] = useState<Dialog>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const itemId = state.item ?? null;
  const selected = model.items.find((i) => i.id === itemId) ?? null;
  const unitsText = (item: RackItem): string => {
    const first = item.uStart;
    const last = item.uStart + item.uSize - 1;
    return t('topology:rack.units', { start: first, end: last });
  };

  const move = async (item: RackItem, uStart: number) => {
    try {
      await updateFacilityItem(item.id, {
        rack_id: rack.id,
        u_start: uStart,
        u_size: item.uSize,
        face: item.face,
        kind: item.kind,
        entity_id: item.entity?.id ?? null,
        label: item.label === null ? null : String(item.label),
        notes: item.notes === null ? null : String(item.notes),
        version: item.version,
      });
      setNotice('saved');
    } catch (error) {
      const outcome = toFormOutcome(error);
      setNotice(outcome.kind === 'conflict' ? 'conflict' : 'failed');
    }
    await onChanged();
  };

  const itemFields = (forEntity: boolean) => [
    {
      key: 'kind',
      kind: 'select' as const,
      label: t('topology:facility.form.kind'),
      options: ITEM_KINDS.map((k) => ({ value: k, label: t(`topology:rack.kind.${k}`) })),
    },
    ...(forEntity
      ? [
          {
            key: 'entity_id',
            kind: 'entity' as const,
            label: t('topology:facility.form.entity'),
            search: searchEquipment,
          },
        ]
      : []),
    { key: 'label', kind: 'text' as const, label: t('topology:facility.form.label'), maxChars: 64 },
    {
      key: 'u_start',
      kind: 'int' as const,
      label: t('topology:facility.form.uStart'),
      min: 1,
      max: rack.u_height,
    },
    {
      key: 'u_size',
      kind: 'int' as const,
      label: t('topology:facility.form.uSize'),
      min: 1,
      max: 20,
    },
    {
      key: 'face',
      kind: 'select' as const,
      label: t('topology:facility.form.face'),
      options: (['front', 'rear', 'full'] as const).map((f) => ({
        value: f,
        label: t(`topology:rack.face.${f}`),
      })),
    },
    {
      key: 'notes',
      kind: 'textarea' as const,
      label: t('topology:facility.form.notes'),
      maxChars: 256,
    },
  ];

  const itemBody = (values: FormValues, version: number | null) => ({
    rack_id: rack.id,
    u_start: Number(values.u_start),
    u_size: Number(values.u_size),
    face: values.face as 'front' | 'rear' | 'full',
    kind: values.kind as RackItem['kind'],
    entity_id: values.entity_id === undefined || values.entity_id === '' ? null : values.entity_id,
    label: values.label?.trim() === '' ? null : (values.label ?? null),
    notes: values.notes?.trim() === '' ? null : (values.notes ?? null),
    version,
  });

  const firstFree = freeStarts(model.rack, model.items, 'front', 1)[0] ?? 1;

  return (
    <div className="facility-rack" data-testid="facility-rack">
      <div className="facility-head">
        <p className="facility-crumbs" aria-label={t('topology:facility.page.breadcrumb')}>
          <SafeText value={rack.site_name} />
          {' / '}
          <Link to={facilityRoomPath(rack.room_id)} data-testid="facility-rack-room">
            <SafeText value={rack.room_name} />
          </Link>
          {' / '}
          <strong data-testid="facility-rack-name">
            <SafeText value={rack.name} />
          </strong>
        </p>
        <HealthMark health={healthOf(rack.status)} data-testid="facility-rack-state" />
        <span className="topo-toolbar__meta">
          {t('topology:facility.page.updated', { time: format.time(updatedAt) })}
        </span>
      </div>
      {refreshFailed ? (
        <p className="topo-stale" role="status" data-testid="facility-stale">
          <span aria-hidden="true">!</span>{' '}
          {t('topology:facility.page.stale', { time: format.time(updatedAt) })}
        </p>
      ) : null}
      <div className="facility-toolbar">
        <Segmented
          ariaLabel={t('topology:facility.item.face')}
          value={state.face}
          options={RACK_FACES.map((f) => ({
            value: f,
            label:
              f === 'both'
                ? `${t('topology:rack.side.front')} + ${t('topology:rack.side.rear')}`
                : t(`topology:rack.side.${f}`),
          }))}
          onChange={(face) => {
            set({ face }, { replace: true });
          }}
          data-testid="facility-rack-face"
        />
        <span className="topo-toolbar__spacer" />
        {canEdit ? (
          editing ? (
            <>
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setDialog({ kind: 'mount' });
                }}
                data-testid="facility-add-item"
              >
                {t('topology:facility.edit.addItem')}
              </button>
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setDialog({ kind: 'rack' });
                }}
                data-testid="facility-rack-settings"
              >
                {t('topology:facility.edit.rename')}
              </button>
              <button
                type="button"
                className="control-button control-button--primary"
                onClick={() => {
                  setEditing(false);
                  setNotice(null);
                }}
                data-testid="facility-edit-done"
              >
                {t('topology:facility.edit.done')}
              </button>
            </>
          ) : (
            <button
              type="button"
              className="control-button"
              onClick={() => {
                setEditing(true);
              }}
              data-testid="facility-edit"
            >
              {t('topology:facility.edit.start')}
            </button>
          )
        ) : null}
      </div>
      {editing ? <Notice tone="info">{t('topology:facility.edit.rackHint')}</Notice> : null}
      {notice === 'conflict' ? (
        <Notice tone="error" live="assertive" data-testid="facility-conflict">
          {t('topology:facility.edit.conflict')}
        </Notice>
      ) : notice === 'failed' ? (
        <Notice tone="error" live="assertive" data-testid="facility-failed">
          {t('topology:facility.edit.failed')}
        </Notice>
      ) : notice !== null && notice !== 'saved' ? (
        <Notice tone="warn" live="polite" data-testid="facility-refused">
          {notice}
        </Notice>
      ) : null}
      <div className="facility-body facility-body--room">
        <div className="facility-card">
          <RackElevation
            rack={model.rack}
            items={model.items}
            faces={state.face}
            selectedId={itemId}
            onSelect={(item) => {
              set({ item: item.id }, { replace: true });
            }}
            editable={editing}
            onMove={(item, uStart) => {
              void move(item, uStart);
            }}
            onRefused={(reason) => {
              setNotice(t(`topology:facility.edit.refused.${reason}`));
            }}
            figureLabels={figureLabels}
          />
        </div>
        <aside className="facility-card" aria-label={t('topology:facility.item.title')}>
          {selected === null ? (
            <p className="ndm-muted">{t('topology:facility.item.none')}</p>
          ) : (
            <ItemPanel
              item={selected}
              units={unitsText(selected)}
              ports={
                selected.entity !== null && selected.entity.kind === 'network_device' ? (
                  <DevicePorts entityId={selected.entity.id} />
                ) : null
              }
              actions={
                editing && !selected.hidden ? (
                  <button
                    type="button"
                    className="control-button"
                    onClick={() => {
                      setDialog({ kind: 'item', item: selected });
                    }}
                    data-testid="facility-item-settings"
                  >
                    {t('topology:facility.edit.rename')}
                  </button>
                ) : null
              }
            />
          )}
        </aside>
      </div>
      <FacilityForm
        open={dialog?.kind === 'mount'}
        title={t('topology:facility.edit.addItem')}
        fields={itemFields(true)}
        initial={{
          kind: 'device',
          entity_id: '',
          label: '',
          u_start: String(firstFree),
          u_size: '1',
          face: 'front',
          notes: '',
        }}
        onSubmit={async (values) => {
          try {
            await createFacilityItem(itemBody(values, null));
            await onChanged();
            return { kind: 'saved' };
          } catch (error) {
            return toFormOutcome(error);
          }
        }}
        onClose={() => {
          setDialog(null);
        }}
        data-testid="facility-item-form"
      />
      {dialog?.kind === 'item' ? (
        <FacilityForm
          open
          title={t('topology:facility.edit.rename')}
          fields={itemFields(dialog.item.entity !== null)}
          initial={itemValues(dialog.item)}
          initialEntity={entityChoiceOf(dialog.item.entity)}
          onSubmit={async (values) => {
            try {
              await updateFacilityItem(dialog.item.id, itemBody(values, dialog.item.version));
              await onChanged();
              return { kind: 'saved' };
            } catch (error) {
              return toFormOutcome(error);
            }
          }}
          onReload={() => {
            void onChanged();
          }}
          deleteText={t('topology:facility.edit.deleteItemConfirm')}
          onDelete={async () => {
            try {
              await deleteFacilityItem(dialog.item.id, dialog.item.version);
              set({ item: undefined }, { replace: true });
              await onChanged();
              return { kind: 'saved' };
            } catch (error) {
              return toFormOutcome(error);
            }
          }}
          onClose={() => {
            setDialog(null);
          }}
          data-testid="facility-item-form"
        />
      ) : null}
      <FacilityForm
        open={dialog?.kind === 'rack'}
        title={t('topology:facility.edit.rename')}
        fields={[
          {
            key: 'name',
            kind: 'text',
            label: t('topology:facility.form.name'),
            required: true,
            maxChars: 32,
          },
          {
            key: 'u_height',
            kind: 'int',
            label: t('topology:facility.form.uHeight'),
            min: 1,
            max: 60,
          },
          {
            key: 'numbering',
            kind: 'select',
            label: t('topology:facility.form.numbering'),
            options: (['bottom_up', 'top_down'] as const).map((n) => ({
              value: n,
              label: t(`topology:facility.form.numberings.${n}`),
            })),
          },
          {
            key: 'facing',
            kind: 'select',
            label: t('topology:facility.form.facing'),
            options: (['N', 'E', 'S', 'W'] as const).map((f) => ({
              value: f,
              label: t(`topology:facility.form.facings.${f}`),
            })),
          },
          {
            key: 'notes',
            kind: 'textarea',
            label: t('topology:facility.form.notes'),
            maxChars: 256,
          },
        ]}
        initial={rackValues(rack)}
        onSubmit={async (values) => {
          try {
            await updateFacilityRack(rack.id, {
              room_id: rack.room_id,
              name: values.name ?? '',
              u_height: Number(values.u_height),
              numbering: values.numbering as 'bottom_up' | 'top_down',
              x: rack.x,
              y: rack.y,
              w: rack.w,
              h: rack.h,
              facing: values.facing as 'N' | 'E' | 'S' | 'W',
              notes: values.notes?.trim() === '' ? null : (values.notes ?? null),
              version: rack.version,
            });
            await onChanged();
            return { kind: 'saved' };
          } catch (error) {
            return toFormOutcome(error);
          }
        }}
        onReload={() => {
          void onChanged();
        }}
        deleteName={<SafeText value={rack.name} />}
        deleteText={t('topology:facility.edit.deleteRackConfirm')}
        onDelete={async () => {
          try {
            await deleteFacilityRack(rack.id, rack.version);
            onDeleted(rack.room_id);
            return { kind: 'saved' };
          } catch (error) {
            return toFormOutcome(error);
          }
        }}
        onClose={() => {
          setDialog(null);
        }}
        data-testid="facility-rack-form"
      />
    </div>
  );
}
