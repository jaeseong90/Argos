// SPDX-License-Identifier: Apache-2.0
//
// One server room (`/network/facility/rooms/:roomId`, docs/25 §3.1, §3.3, ADR-0011 C-322): the
// floor plan with every rack's state, the selected rack's elevation beside it (`?rack=`, with a
// link to the rack screen), the counts of mounted equipment by state, and for operators the
// editor: add a rack (first free place) or a structure, drag or turn them (saved at once with
// their version, the place checked before the server is asked), room, rack and structure
// settings, delete. Refreshes every 15 seconds; a failed refresh keeps the last data under a
// stale band.
import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  createFacilityRack,
  createFacilityStructure,
  deleteFacilityRoom,
  deleteFacilityStructure,
  facilityKeys,
  getFacilityRack,
  updateFacilityRack,
  updateFacilityRoom,
  updateFacilityStructure,
  useFacilityRack,
  useFacilityRoom,
  type FacilityRoom,
} from '../../api/facility';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { useUrlState } from '../../state/useUrlState';
import { FacilityRoomQ, VIEW_UUID } from '../../state/viewsUrlState';
import { NetworkSections } from '../network/NetworkSections';
import { FACILITY_PATH, facilityRackPath } from '../network/paths';

import { FacilityForm, type FormValues } from './FacilityForm';
import { HealthMark } from './FacilityParts';
import { FloorPlan } from './FloorPlan';
import { roomValues, structureValues } from './formValues';
import { useFigureLabels, useRackDescriber } from './labels';
import {
  firstFreeCell,
  healthOf,
  STRUCTURE_KINDS,
  type FloorItem,
  type FloorStructure,
} from './model/floor';
import { toFloor, toRack } from './model/wire';
import { toFormOutcome } from './outcome';
import { RackElevation } from './RackElevation';

import './facility.css';

export function RoomPage() {
  const { t } = useTranslation(['common', 'topology', 'network']);
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const raw = useParams().roomId ?? '';
  const roomId = VIEW_UUID.test(raw) ? raw : null;
  const query = useFacilityRoom(roomId);
  const notFound =
    roomId === null || (query.isError && isApiError(query.error) && query.error.status === 404);
  return (
    <section
      className="facility-page"
      aria-labelledby="facility-room-title"
      data-testid="facility-room-page"
    >
      <PageHeader
        title={t('topology:facility.page.floorPlanLabel')}
        titleId="facility-room-title"
      />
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
        <RoomView
          room={query.data.data}
          updatedAt={query.dataUpdatedAt}
          refreshFailed={query.isError}
          onChanged={() => queryClient.invalidateQueries({ queryKey: facilityKeys.all() })}
          onDeleted={() => {
            void navigate(FACILITY_PATH);
          }}
        />
      )}
    </section>
  );
}

function RackSide({ rackId }: { readonly rackId: string }) {
  const { t } = useTranslation(['common', 'topology']);
  const figureLabels = useFigureLabels();
  const query = useFacilityRack(rackId);
  const model = useMemo(
    () => (query.data === undefined ? null : toRack(query.data.data)),
    [query.data],
  );
  if (model === null) {
    return query.isError ? (
      <p className="ndm-muted" role="status">
        {t('topology:panel.failed')}
      </p>
    ) : (
      <LoadingState variant="block" />
    );
  }
  return (
    <div className="facility-rack-side" data-testid="facility-rack-side">
      <h2 className="topo-panel__title">
        <SafeText value={model.rack.name} />
      </h2>
      <RackElevation
        rack={model.rack}
        items={model.items}
        faces="front"
        unitPx={12}
        columnPx={200}
        figureLabels={figureLabels}
        data-testid="facility-rack-side-elevation"
      />
      <Link
        className="control-button control-button--primary"
        to={facilityRackPath(rackId)}
        data-testid="facility-open-rack"
      >
        {t('topology:facility.page.openRack')}
      </Link>
    </div>
  );
}

type Dialog =
  | { readonly kind: 'room' }
  | { readonly kind: 'rack' }
  | { readonly kind: 'structure'; readonly item: FloorStructure | null }
  | null;

function RoomView({
  room,
  updatedAt,
  refreshFailed,
  onChanged,
  onDeleted,
}: {
  readonly room: FacilityRoom;
  readonly updatedAt: number;
  readonly refreshFailed: boolean;
  readonly onChanged: () => Promise<void>;
  readonly onDeleted: () => void;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const format = useFormat();
  const describeRack = useRackDescriber();
  const canEdit = useCan('facility.edit');
  const { state, set } = useUrlState(FacilityRoomQ);
  const floor = useMemo(() => toFloor(room), [room]);
  const [editing, setEditing] = useState(false);
  const [dialog, setDialog] = useState<Dialog>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const urlRack = state.rack ?? null;
  const [selected, setSelected] = useState<string | null>(urlRack);
  const rackSelected =
    urlRack !== null && floor.items.some((i) => i.kind === 'rack' && i.id === urlRack)
      ? urlRack
      : null;

  const place = async (item: FloorItem) => {
    try {
      if (item.kind === 'rack') {
        // A rack is replaced whole: its numbering and notes come from the rack itself (the floor
        // plan has neither), the place and the version from what the user moved.
        const rack = (await getFacilityRack(item.id)).data;
        await updateFacilityRack(item.id, {
          room_id: room.id,
          name: String(rack.name),
          u_height: rack.u_height,
          numbering: rack.numbering,
          notes: rack.notes === null ? null : String(rack.notes),
          x: item.x,
          y: item.y,
          w: item.w,
          h: item.h,
          facing: item.facing,
          version: item.version,
        });
      } else {
        await updateFacilityStructure(item.id, {
          room_id: room.id,
          kind: item.structure,
          label: String(item.label) === '' ? null : String(item.label),
          x: item.x,
          y: item.y,
          w: item.w,
          h: item.h,
          version: item.version,
        });
      }
      setNotice(null);
    } catch (error) {
      setNotice(
        toFormOutcome(error).kind === 'conflict'
          ? t('topology:facility.edit.conflict')
          : t('topology:facility.edit.failed'),
      );
    }
    await onChanged();
  };

  const free =
    firstFreeCell(floor.room, floor.items, 1, 2) ?? firstFreeCell(floor.room, floor.items, 1, 1);
  const counts = room.counts;

  return (
    <div className="facility-room" data-testid="facility-room">
      <div className="facility-head">
        <p className="facility-crumbs" aria-label={t('topology:facility.page.breadcrumb')}>
          <SafeText value={room.site_name} />
          {' / '}
          <strong data-testid="facility-room-name">
            <SafeText value={room.name} />
          </strong>
        </p>
        <HealthMark health={healthOf(room.status)} data-testid="facility-room-state" />
        <span className="topo-toolbar__meta" data-testid="facility-room-counts">
          {t('topology:facility.page.counts', {
            down: counts.down,
            warning: counts.warning,
            ok: counts.ok,
          })}
        </span>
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
      {counts.hidden > 0 ? (
        <Notice tone="muted">
          {t('topology:facility.page.hiddenItems', { count: counts.hidden })}
        </Notice>
      ) : null}
      {canEdit ? (
        <div className="facility-toolbar">
          {editing ? (
            <>
              <button
                type="button"
                className="control-button"
                disabled={free === null}
                title={free === null ? t('topology:facility.edit.noSpace') : undefined}
                onClick={() => {
                  setDialog({ kind: 'rack' });
                }}
                data-testid="facility-add-rack"
              >
                {t('topology:facility.edit.addRack')}
              </button>
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setDialog({ kind: 'structure', item: null });
                }}
                data-testid="facility-add-structure"
              >
                {t('topology:facility.edit.addStructure')}
              </button>
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setDialog({ kind: 'room' });
                }}
                data-testid="facility-room-settings"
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
          )}
        </div>
      ) : null}
      {editing ? <Notice tone="info">{t('topology:facility.edit.hint')}</Notice> : null}
      {notice === null ? null : (
        <Notice tone="warn" live="assertive" data-testid="facility-notice">
          {notice}
        </Notice>
      )}
      <div
        className={`facility-body${rackSelected === null ? ' facility-body--plan' : ' facility-body--room'}`}
      >
        <div className="facility-card">
          <FloorPlan
            room={floor.room}
            items={floor.items}
            selectedId={editing ? selected : rackSelected}
            onSelect={(item) => {
              setSelected(item.id);
              if (item.kind === 'rack') {
                set({ rack: item.id }, { replace: true });
              } else if (editing) {
                setDialog({ kind: 'structure', item });
              }
            }}
            editable={editing}
            onChange={(item) => {
              void place(item);
            }}
            onRefused={(reason) => {
              setNotice(t(`topology:facility.edit.refused.${reason}`));
            }}
            label={t('topology:facility.page.floorPlanLabel')}
            describeRack={describeRack}
          />
        </div>
        {rackSelected === null ? null : (
          <aside className="facility-card" aria-label={t('topology:facility.page.rackLabel')}>
            <RackSide rackId={rackSelected} />
          </aside>
        )}
      </div>
      <FacilityForm
        open={dialog?.kind === 'room'}
        title={t('topology:facility.edit.rename')}
        fields={[
          {
            key: 'name',
            kind: 'text',
            label: t('topology:facility.form.name'),
            required: true,
            maxChars: 64,
          },
          {
            key: 'grid_cols',
            kind: 'int',
            label: t('topology:facility.form.cols'),
            min: 4,
            max: 60,
          },
          {
            key: 'grid_rows',
            kind: 'int',
            label: t('topology:facility.form.rows'),
            min: 4,
            max: 40,
          },
          {
            key: 'notes',
            kind: 'textarea',
            label: t('topology:facility.form.notes'),
            maxChars: 256,
          },
        ]}
        initial={roomValues(room)}
        onSubmit={async (values: FormValues) => {
          try {
            await updateFacilityRoom(room.id, {
              site_id: room.site_id,
              name: values.name ?? '',
              grid_cols: Number(values.grid_cols),
              grid_rows: Number(values.grid_rows),
              notes: values.notes?.trim() === '' ? null : (values.notes ?? null),
              version: room.version,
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
        deleteName={<SafeText value={room.name} />}
        deleteText={t('topology:facility.edit.deleteRoomConfirm')}
        onDelete={async () => {
          try {
            await deleteFacilityRoom(room.id, room.version);
            onDeleted();
            return { kind: 'saved' };
          } catch (error) {
            return toFormOutcome(error);
          }
        }}
        onClose={() => {
          setDialog(null);
        }}
        data-testid="facility-room-form"
      />
      <FacilityForm
        open={dialog?.kind === 'rack'}
        title={t('topology:facility.edit.addRack')}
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
            key: 'facing',
            kind: 'select',
            label: t('topology:facility.form.facing'),
            options: (['N', 'E', 'S', 'W'] as const).map((f) => ({
              value: f,
              label: t(`topology:facility.form.facings.${f}`),
            })),
          },
        ]}
        initial={{ name: '', u_height: '42', facing: 'S' }}
        onSubmit={async (values: FormValues) => {
          if (free === null) return { kind: 'failed' };
          const h = firstFreeCell(floor.room, floor.items, 1, 2) === null ? 1 : 2;
          try {
            await createFacilityRack({
              room_id: room.id,
              name: values.name ?? '',
              u_height: Number(values.u_height),
              x: free.x,
              y: free.y,
              w: 1,
              h,
              facing: values.facing as 'N' | 'E' | 'S' | 'W',
              version: null,
            });
            await onChanged();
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
      {dialog?.kind === 'structure' ? (
        <FacilityForm
          open
          title={
            dialog.item === null
              ? t('topology:facility.edit.addStructure')
              : t('topology:facility.edit.rename')
          }
          fields={[
            {
              key: 'kind',
              kind: 'select',
              label: t('topology:facility.form.kind'),
              options: STRUCTURE_KINDS.map((k) => ({
                value: k,
                label: t(`topology:facility.structure.${k}`),
              })),
            },
            { key: 'label', kind: 'text', label: t('topology:facility.form.label'), maxChars: 32 },
            {
              key: 'w',
              kind: 'int',
              label: t('topology:facility.form.width'),
              min: 1,
              max: room.grid_cols,
            },
            {
              key: 'h',
              kind: 'int',
              label: t('topology:facility.form.depth'),
              min: 1,
              max: room.grid_rows,
            },
          ]}
          initial={structureValues(dialog.item)}
          onSubmit={async (values: FormValues) => {
            const w = Number(values.w);
            const h = Number(values.h);
            const others = floor.items.filter((i) => i.id !== dialog.item?.id);
            const at =
              dialog.item === null
                ? firstFreeCell(floor.room, others, w, h)
                : { x: dialog.item.x, y: dialog.item.y };
            if (at === null) return { kind: 'field', field: 'w', reason: 'no_space' };
            const body = {
              room_id: room.id,
              kind: values.kind as FloorStructure['structure'],
              label: values.label?.trim() === '' ? null : (values.label ?? null),
              x: at.x,
              y: at.y,
              w,
              h,
              version: dialog.item?.version ?? null,
            };
            try {
              if (dialog.item === null) await createFacilityStructure(body);
              else await updateFacilityStructure(dialog.item.id, body);
              await onChanged();
              return { kind: 'saved' };
            } catch (error) {
              return toFormOutcome(error);
            }
          }}
          onReload={() => {
            void onChanged();
          }}
          {...(dialog.item === null
            ? {}
            : {
                deleteText: t('topology:facility.edit.deleteStructureConfirm'),
                onDelete: async () => {
                  if (dialog.item === null) return { kind: 'failed' } as const;
                  try {
                    await deleteFacilityStructure(dialog.item.id, dialog.item.version);
                    await onChanged();
                    return { kind: 'saved' } as const;
                  } catch (error) {
                    return toFormOutcome(error);
                  }
                },
              })}
          onClose={() => {
            setDialog(null);
          }}
          data-testid="facility-structure-form"
        />
      ) : null}
    </div>
  );
}
