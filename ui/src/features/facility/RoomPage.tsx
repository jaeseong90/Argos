// SPDX-License-Identifier: Apache-2.0
//
// One server room (`/network/facility/rooms/:roomId`, docs/25 §3.1, §3.3, docs/26 4, ADR-0011
// C-322, C-328): the floor plan with every rack's state, the selected rack's elevation beside it
// (`?rack=`, with a link to the rack screen), the counts of mounted equipment by state, find in the
// facility (a hit chosen elsewhere is pointed out here) and, for operators, the edit session
// (RoomEditor: a draft saved as one batch). Refreshes every 15 seconds; a failed refresh keeps the
// last data under a stale band.
import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useLocation, useNavigate, useParams } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  facilityKeys,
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

import { FacilityFind, foundOf } from './FacilityFind';
import { HealthMark } from './FacilityParts';
import { FloorPlan } from './FloorPlan';
import { useFigureLabels, useRackDescriber } from './labels';
import { healthOf } from './model/floor';
import { toFloor, toRack } from './model/wire';
import { RackElevation } from './RackElevation';
import { RoomEditor } from './RoomEditor';

import './facility.css';

/** Marks the found rack's notice (the plan marks the rack with a ring and a word too). */
const FOUND_GLYPH = '◎';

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

function RackSide({
  rackId,
  foundItemId,
}: {
  readonly rackId: string;
  readonly foundItemId: string | null;
}) {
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
        foundId={foundItemId}
        data-testid="facility-rack-side-elevation"
      />
      <Link
        className="control-button control-button--primary"
        to={facilityRackPath(rackId, foundItemId)}
        data-testid="facility-open-rack"
      >
        {t('topology:facility.page.openRack')}
      </Link>
    </div>
  );
}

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
  const location = useLocation();
  const describeRack = useRackDescriber();
  const canEdit = useCan('facility.edit');
  const { state, set } = useUrlState(FacilityRoomQ);
  const floor = useMemo(() => toFloor(room), [room]);
  const [editing, setEditing] = useState(false);
  const found = foundOf(location.state);
  const foundRack =
    found !== null && floor.items.some((i) => i.kind === 'rack' && i.id === found.rackId)
      ? found.rackId
      : null;
  const urlRack = state.rack ?? null;
  const rackSelected =
    urlRack !== null && floor.items.some((i) => i.kind === 'rack' && i.id === urlRack)
      ? urlRack
      : null;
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
      {editing ? (
        <RoomEditor
          room={room}
          onClose={() => {
            setEditing(false);
          }}
          onSaved={onChanged}
          onRoomDeleted={onDeleted}
          describeRack={describeRack}
          foundKey={foundRack}
        />
      ) : (
        <>
          <div className="facility-toolbar">
            <FacilityFind data-testid="facility-find" />
            <span className="topo-toolbar__spacer" />
            {canEdit ? (
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setEditing(true);
                }}
                data-testid="facility-edit"
              >
                {t('topology:facilityEditor.action.edit')}
              </button>
            ) : null}
          </div>
          {foundRack === null ? null : (
            <p className="facility-found" role="status" data-testid="facility-found">
              <span aria-hidden="true">{FOUND_GLYPH} </span>
              {t('topology:facilityEditor.find.shown')}
            </p>
          )}
          <div
            className={`facility-body${rackSelected === null ? ' facility-body--plan' : ' facility-body--room'}`}
          >
            <div className="facility-card">
              <FloorPlan
                room={floor.room}
                items={floor.items}
                selectedId={rackSelected}
                foundId={foundRack}
                onSelect={(item) => {
                  if (item.kind === 'rack') {
                    set({ rack: item.id }, { replace: true });
                  }
                }}
                label={t('topology:facility.page.floorPlanLabel')}
                describeRack={describeRack}
              />
            </div>
            {rackSelected === null ? null : (
              <aside className="facility-card" aria-label={t('topology:facility.page.rackLabel')}>
                <RackSide
                  rackId={rackSelected}
                  foundItemId={
                    found !== null && found.rackId === rackSelected ? found.itemId : null
                  }
                />
              </aside>
            )}
          </div>
        </>
      )}
    </div>
  );
}
