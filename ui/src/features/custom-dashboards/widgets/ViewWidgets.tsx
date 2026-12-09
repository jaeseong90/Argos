// SPDX-License-Identifier: Apache-2.0
//
// The view widgets of a dashboard (docs/25 §4.1, ADR-0011 C-322): a topology map (every visible
// device or a saved map, compact: fit on resize, no zoom buttons, a node opens the map focused on
// it), a room's floor plan (a rack opens the room with its elevation), up to four rack elevations
// side by side, and a status board of devices, hosts or databases. Each refreshes every 15 seconds
// (a wall display reads them all day); a saved map, room or rack that was deleted shows "Deleted"
// with what to do (a saved map the viewer may not see answers 404 like a deleted one, so its words
// say both).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { useFacilityRack, useFacilityRoom } from '../../../api/facility';
import { useStatusGrid } from '../../../api/statusGrid';
import { useTopology } from '../../../api/topology';
import { EmptyState } from '../../../components/EmptyState';
import { FloorPlan } from '../../facility/FloorPlan';
import { useFigureLabels, useRackDescriber } from '../../facility/labels';
import { toFloor, toRack } from '../../facility/model/wire';
import { RackElevation } from '../../facility/RackElevation';
import {
  entityScreenPath,
  facilityRackPath,
  facilityRoomPath,
  topologyNodePath,
} from '../../network/paths';
import { useTopologyWords } from '../../topology/labels';
import { bundleLinks, problemsOnly } from '../../topology/model/graph';
import { autoLayout, mergePositions } from '../../topology/model/layout';
import { toTopologyModel } from '../../topology/model/wire';
import { TopologyCanvas } from '../../topology/TopologyCanvas';
import {
  ALL_DEVICES_MAP,
  type FacilityRackOptions,
  type NetworkTopologyOptions,
  type StatusGridOptions,
} from '../definition';

import { isNoAccess, WidgetError, WidgetLoading } from './states';
import { deviceTileState, healthTileState, type StatusTile } from './statusGrid';
import { StatusGridBoard } from './StatusGridBoard';

/** How often the view widgets re-read (docs/25 §4.1). */
export const VIEW_REFRESH_MS = 15_000;

function Deleted({ what }: { readonly what: 'map' | 'room' | 'rack' }) {
  const { t } = useTranslation(['common', 'dashboards']);
  return (
    <EmptyState
      compact
      title={t('dashboards:widget.deleted.title')}
      description={t(`dashboards:widget.deleted.${what}`)}
      data-testid={`cdash-widget-deleted-${what}`}
    />
  );
}

export function TopologyWidget({
  options,
  height,
}: {
  readonly options: NetworkTopologyOptions;
  readonly height: number;
}) {
  const { t } = useTranslation(['common', 'dashboards', 'topology']);
  const navigate = useNavigate();
  const words = useTopologyWords();
  const mapId = options.map === ALL_DEVICES_MAP ? null : options.map;
  const query = useTopology(mapId);
  const model = useMemo(
    () => (query.data === undefined ? null : toTopologyModel(query.data.data)),
    [query.data],
  );
  const view = useMemo(() => {
    if (model === null) return null;
    const all = bundleLinks(model.graph.links);
    const auto = autoLayout({
      nodes: model.graph.nodes,
      links: all.map((b) => ({ a: b.a, b: b.b })),
      dependencies: model.graph.dependencies,
    });
    const positions =
      model.map === null || model.map.layoutMode === 'auto'
        ? auto.positions
        : mergePositions(auto.positions, model.map.layout).positions;
    const shown = options.problems_only === true ? problemsOnly(model.graph) : model.graph;
    return {
      shown,
      bundles: bundleLinks(shown.links),
      positions,
      blocks: model.map === null || model.map.layoutMode === 'auto' ? auto.blocks : [],
    };
  }, [model, options.problems_only]);
  if (query.isError && model === null) {
    return mapId !== null && isNoAccess(query.error) ? (
      <Deleted what="map" />
    ) : (
      <WidgetError
        error={query.error}
        onRetry={() => {
          void query.refetch();
        }}
      />
    );
  }
  if (view === null) return <WidgetLoading />;
  return (
    <div className="cdash-view" style={{ height }} data-testid="cdash-topology">
      <TopologyCanvas
        nodes={view.shown.nodes}
        bundles={view.bundles}
        dependencies={view.shown.dependencies}
        positions={view.positions}
        blocks={view.blocks}
        selection={null}
        onSelect={(selection) => {
          if (selection?.kind === 'node') {
            void navigate(topologyNodePath(selection.id, mapId));
          }
        }}
        labels={options.labels ?? 'auto'}
        fitKey={`${options.map}|${String(options.problems_only === true)}`}
        compact
        label={t('topology:page.label')}
        describeNode={words.describeNode}
        describeBundle={words.describeBundle}
        data-testid="cdash-topology-canvas"
      />
    </div>
  );
}

export function RoomWidget({ room, height }: { readonly room: string; readonly height: number }) {
  const { t } = useTranslation(['common', 'dashboards', 'topology']);
  const navigate = useNavigate();
  const describeRack = useRackDescriber();
  const query = useFacilityRoom(room);
  const floor = useMemo(
    () => (query.data === undefined ? null : toFloor(query.data.data)),
    [query.data],
  );
  if (query.isError && floor === null) {
    return isNoAccess(query.error) ? (
      <Deleted what="room" />
    ) : (
      <WidgetError
        error={query.error}
        onRetry={() => {
          void query.refetch();
        }}
      />
    );
  }
  if (floor === null) return <WidgetLoading />;
  return (
    <div className="cdash-view" data-testid="cdash-room">
      <FloorPlan
        room={floor.room}
        items={floor.items}
        maxHeight={height}
        label={t('topology:facility.page.floorPlanLabel')}
        describeRack={describeRack}
        onSelect={(item) => {
          if (item.kind === 'rack') {
            void navigate(`${facilityRoomPath(room)}?rack=${encodeURIComponent(item.id)}`);
          }
        }}
        data-testid="cdash-room-plan"
      />
    </div>
  );
}

function OneRack({
  rackId,
  face,
  unitPx,
}: {
  readonly rackId: string;
  readonly face: 'front' | 'rear' | 'both';
  readonly unitPx: number;
}) {
  const navigate = useNavigate();
  const figureLabels = useFigureLabels();
  const query = useFacilityRack(rackId);
  const model = useMemo(
    () => (query.data === undefined ? null : toRack(query.data.data)),
    [query.data],
  );
  if (query.isError && model === null) {
    return isNoAccess(query.error) ? (
      <Deleted what="rack" />
    ) : (
      <WidgetError
        error={query.error}
        onRetry={() => {
          void query.refetch();
        }}
      />
    );
  }
  if (model === null) return <WidgetLoading />;
  return (
    <RackElevation
      rack={model.rack}
      items={model.items}
      faces={face}
      unitPx={unitPx}
      columnPx={180}
      figureLabels={figureLabels}
      onSelect={(item) => {
        void navigate(facilityRackPath(rackId, item.id));
      }}
      data-testid="cdash-rack-elevation"
    />
  );
}

export function RackWidget({
  options,
  height,
}: {
  readonly options: FacilityRackOptions;
  readonly height: number;
}) {
  const tallest = 42;
  const unitPx = Math.max(6, Math.min(16, Math.floor((height - 40) / tallest)));
  return (
    <div className="cdash-view cdash-view--racks" data-testid="cdash-racks">
      {options.racks.map((rackId) => (
        <div key={rackId} className="cdash-view__rack">
          <OneRack rackId={rackId} face={options.face ?? 'front'} unitPx={unitPx} />
        </div>
      ))}
    </div>
  );
}

export function StatusGridWidget({ options }: { readonly options: StatusGridOptions }) {
  const { t } = useTranslation(['common', 'dashboards']);
  const params = useMemo(
    () => ({
      kind: options.kind,
      team: options.team ?? [],
      namespace: options.namespace ?? [],
      type: options.type ?? [],
      tag: options.tag ?? [],
      sort: options.sort ?? 'problems_first',
    }),
    [options],
  );
  const query = useStatusGrid(params, VIEW_REFRESH_MS);
  const grid = query.data?.data ?? null;
  const tiles = useMemo(
    (): StatusTile[] =>
      grid === null
        ? []
        : grid.tiles.map((tile) => ({
            id: tile.entity_id,
            name: tile.name,
            state:
              tile.kind === 'network_device'
                ? deviceTileState(tile.status)
                : healthTileState(tile.status),
            href: entityScreenPath(tile.kind, tile.entity_id),
          })),
    [grid],
  );
  const alerts = useMemo(
    () =>
      new Map(
        (grid?.tiles ?? [])
          .filter((tile) => (tile.open_alerts ?? 0) > 0)
          .map((tile) => [tile.entity_id, tile.open_alerts ?? 0]),
      ),
    [grid],
  );
  if (grid === null) {
    return query.isError ? (
      <WidgetError
        error={query.error}
        onRetry={() => {
          void query.refetch();
        }}
      />
    ) : (
      <WidgetLoading />
    );
  }
  return (
    <StatusGridBoard
      tiles={tiles}
      sort={params.sort}
      alerts={alerts}
      counts={{ ...grid.counts, disabled: 0 }}
      more={grid.more}
      label={t('dashboards:widget.statusGrid.label', {
        kind: t(`dashboards:panel.view.kinds.${options.kind}`),
      })}
    />
  );
}
