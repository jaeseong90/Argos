// SPDX-License-Identifier: Apache-2.0
//
// The facilities overview (`/network/facility`, docs/25 §3, §5, ADR-0011 C-322): the tree of sites
// and rooms with their state and counts, and the selected room's floor plan (`?room=`, the first
// room with a problem by default) with the way to the room screen. Operators add sites and rooms
// and import rack positions from CSV (dry run, then apply). Refreshes every 15 seconds.
import { useQueryClient } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  createFacilityRoom,
  createFacilitySite,
  deleteFacilitySite,
  facilityKeys,
  importFacility,
  updateFacilitySite,
  useFacilityRoom,
  useFacilitySites,
  type FacilitySite,
} from '../../api/facility';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useCan } from '../../state/permissions';
import { useUrlState } from '../../state/useUrlState';
import { FacilityQ } from '../../state/viewsUrlState';
import { NetworkSections } from '../network/NetworkSections';
import { FACILITY_PATH, facilityRoomPath } from '../network/paths';

import { FacilityFind } from './FacilityFind';
import { FacilityForm, type FormValues } from './FacilityForm';
import { FacilityImport } from './FacilityImport';
import { SiteTree, type TreeSite } from './FacilityParts';
import { FloorPlan } from './FloorPlan';
import { siteValues } from './formValues';
import { useRackDescriber } from './labels';
import { healthOf, worseHealth } from './model/floor';
import { toFloor } from './model/wire';
import { toFormOutcome } from './outcome';

import './facility.css';

/** The tree of the answer. */
export function toTree(sites: readonly FacilitySite[]): TreeSite[] {
  return sites.map((site) => ({
    id: site.id,
    name: site.name,
    rooms: site.rooms.map((room) => ({
      id: room.id,
      name: room.name,
      health: healthOf(room.status),
      racks: room.racks,
      down: room.counts.down,
      warning: room.counts.warning,
    })),
  }));
}

/** The room shown when none is chosen: the first with the worst state, else the first. */
export function defaultRoom(tree: readonly TreeSite[]): string | null {
  let best: { id: string; health: ReturnType<typeof healthOf> } | null = null;
  for (const site of tree) {
    for (const room of site.rooms) {
      if (best === null || worseHealth(room.health, best.health) !== best.health) {
        best = { id: room.id, health: room.health };
      }
    }
  }
  return best?.id ?? null;
}

function RoomPreview({ roomId }: { readonly roomId: string }) {
  const { t } = useTranslation(['common', 'topology']);
  const navigate = useNavigate();
  const describeRack = useRackDescriber();
  const query = useFacilityRoom(roomId);
  const floor = useMemo(
    () => (query.data === undefined ? null : toFloor(query.data.data)),
    [query.data],
  );
  if (query.data === undefined || floor === null) {
    return query.isError ? (
      <ErrorState
        error={errorInfo(query.error)}
        onRetry={() => {
          void query.refetch();
        }}
      />
    ) : (
      <LoadingState variant="block" />
    );
  }
  const room = query.data.data;
  return (
    <div className="facility-preview" data-testid="facility-preview">
      <div className="facility-toolbar">
        <h2 className="topo-panel__title">
          <SafeText value={room.name} />
        </h2>
        <span className="topo-toolbar__meta">
          {t('topology:facility.page.counts', {
            down: room.counts.down,
            warning: room.counts.warning,
            ok: room.counts.ok,
          })}
        </span>
        <span className="topo-toolbar__spacer" />
        <Link
          className="control-button control-button--primary"
          to={facilityRoomPath(roomId)}
          data-testid="facility-open-room"
        >
          {t('topology:facility.page.openRoom')}
        </Link>
      </div>
      <FloorPlan
        room={floor.room}
        items={floor.items}
        label={t('topology:facility.page.floorPlanLabel')}
        describeRack={describeRack}
        onSelect={(item) => {
          if (item.kind === 'rack') {
            void navigate(`${facilityRoomPath(roomId)}?rack=${encodeURIComponent(item.id)}`);
          }
        }}
      />
    </div>
  );
}

type Dialog =
  | { readonly kind: 'site'; readonly site: FacilitySite | null }
  | { readonly kind: 'room'; readonly site: FacilitySite }
  | { readonly kind: 'import' }
  | null;

export function FacilityPage() {
  const { t } = useTranslation(['common', 'topology', 'network']);
  const format = useFormat();
  const queryClient = useQueryClient();
  const canEdit = useCan('facility.edit');
  const { state, set } = useUrlState(FacilityQ);
  const query = useFacilitySites();
  const [dialog, setDialog] = useState<Dialog>(null);
  const sites = query.data?.data ?? null;
  const tree = useMemo(() => (sites === null ? [] : toTree(sites)), [sites]);
  const chosen = state.room ?? null;
  const known = chosen !== null && tree.some((s) => s.rooms.some((r) => r.id === chosen));
  const room = known ? chosen : defaultRoom(tree);
  const refresh = () => queryClient.invalidateQueries({ queryKey: facilityKeys.all() });

  return (
    <section className="facility-page" aria-labelledby="facility-title" data-testid="facility-page">
      <PageHeader
        title={t('topology:facility.page.title')}
        titleId="facility-title"
        description={t('topology:facility.page.description')}
      />
      <NetworkSections current="facility" />
      <div className="facility-toolbar">
        <FacilityFind data-testid="facility-find" />
      </div>
      {canEdit ? (
        <div className="facility-toolbar">
          <button
            type="button"
            className="control-button"
            onClick={() => {
              setDialog({ kind: 'site', site: null });
            }}
            data-testid="facility-add-site"
          >
            {t('topology:facility.edit.addSite')}
          </button>
          <button
            type="button"
            className="control-button"
            onClick={() => {
              setDialog({ kind: 'import' });
            }}
            data-testid="facility-import-open"
          >
            {t('topology:facility.import.open')}
          </button>
          {query.dataUpdatedAt > 0 ? (
            <span className="topo-toolbar__meta">
              {t('topology:facility.page.updated', { time: format.time(query.dataUpdatedAt) })}
            </span>
          ) : null}
        </div>
      ) : null}
      {sites === null ? (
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
      ) : sites.length === 0 ? (
        <EmptyState
          title={t('topology:facility.page.noSites.title')}
          description={t('topology:facility.page.noSites.description')}
          data-testid="facility-empty"
        />
      ) : (
        <div className="facility-body">
          <nav className="facility-card" aria-label={t('topology:facility.page.sites')}>
            <SiteTree
              sites={tree}
              selectedRoom={room}
              roomHref={(id) => `${FACILITY_PATH}?room=${encodeURIComponent(id)}`}
              siteActions={
                canEdit
                  ? (site) => {
                      const full = sites.find((s) => s.id === site.id) ?? null;
                      return full === null ? null : (
                        <span className="facility-tree__actions">
                          <button
                            type="button"
                            className="control-button control-button--ghost"
                            onClick={() => {
                              setDialog({ kind: 'room', site: full });
                            }}
                            data-testid="facility-add-room"
                          >
                            {t('topology:facility.edit.addRoom')}
                          </button>
                          <button
                            type="button"
                            className="control-button control-button--ghost"
                            onClick={() => {
                              setDialog({ kind: 'site', site: full });
                            }}
                            data-testid="facility-site-settings"
                          >
                            {t('topology:facility.edit.rename')}
                          </button>
                        </span>
                      );
                    }
                  : undefined
              }
            />
          </nav>
          <div className="facility-card">
            {room === null ? (
              <p className="ndm-muted">{t('topology:facility.page.chooseRoom')}</p>
            ) : (
              <RoomPreview roomId={room} />
            )}
          </div>
        </div>
      )}
      {dialog?.kind === 'site' ? (
        <FacilityForm
          open
          title={
            dialog.site === null
              ? t('topology:facility.edit.addSite')
              : t('topology:facility.edit.rename')
          }
          fields={[
            {
              key: 'name',
              kind: 'text',
              label: t('topology:facility.form.name'),
              required: true,
              maxChars: 64,
            },
            {
              key: 'description',
              kind: 'textarea',
              label: t('topology:facility.form.description'),
              maxChars: 256,
            },
          ]}
          initial={siteValues(dialog.site)}
          onSubmit={async (values: FormValues) => {
            const body = {
              name: values.name ?? '',
              description: values.description?.trim() === '' ? null : (values.description ?? null),
              version: dialog.site?.version ?? null,
            };
            try {
              if (dialog.site === null) await createFacilitySite(body);
              else await updateFacilitySite(dialog.site.id, body);
              await refresh();
              return { kind: 'saved' };
            } catch (error) {
              return toFormOutcome(error);
            }
          }}
          onReload={() => {
            void refresh();
          }}
          {...(dialog.site === null
            ? {}
            : {
                deleteName: <SafeText value={dialog.site.name} />,
                deleteText: t('topology:facility.edit.deleteSiteConfirm'),
                onDelete: async () => {
                  if (dialog.site === null) return { kind: 'failed' } as const;
                  try {
                    await deleteFacilitySite(dialog.site.id, dialog.site.version);
                    await refresh();
                    return { kind: 'saved' } as const;
                  } catch (error) {
                    return toFormOutcome(error);
                  }
                },
              })}
          onClose={() => {
            setDialog(null);
          }}
          data-testid="facility-site-form"
        />
      ) : null}
      {dialog?.kind === 'room' ? (
        <FacilityForm
          open
          title={t('topology:facility.edit.addRoom')}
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
          ]}
          initial={{ name: '', grid_cols: '12', grid_rows: '8' }}
          onSubmit={async (values: FormValues) => {
            try {
              const created = await createFacilityRoom({
                site_id: dialog.site.id,
                name: values.name ?? '',
                grid_cols: Number(values.grid_cols),
                grid_rows: Number(values.grid_rows),
                version: null,
              });
              await refresh();
              set({ room: created.data.id }, { replace: false });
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
      ) : null}
      <FacilityImport
        open={dialog?.kind === 'import'}
        onClose={() => {
          setDialog(null);
          void refresh();
        }}
        onImport={async (csv, dryRun) => {
          const result = (await importFacility(csv, dryRun)).data;
          return {
            dryRun: result.dry_run,
            rows: result.rows,
            created: result.created,
            updated: result.updated,
            failed: result.failed,
            sitesCreated: result.sites_created,
            roomsCreated: result.rooms_created,
            racksCreated: result.racks_created,
            results: result.results.map((r) => ({
              line: r.line,
              action: r.action,
              reason: r.reason ?? null,
            })),
          };
        }}
      />
    </section>
  );
}
