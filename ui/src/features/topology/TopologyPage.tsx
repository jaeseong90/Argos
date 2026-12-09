// SPDX-License-Identifier: Apache-2.0
//
// The topology map screens (`/network/topology` and `/network/topology/:mapId`, docs/25 §2, §5,
// ADR-0011 C-322): reads the graph of every visible device or of a saved map every 15 seconds,
// keeps the last answer while a refresh fails (the stale band), reads the detail of the selected
// link, and writes a manual layout with the map's version (409 version_conflict: nothing is
// overwritten). The address holds the search, "problems only" and the selected node or link, so a
// device's "View on map" link and a shared address open the same view.
import { useQueryClient } from '@tanstack/react-query';
import { useCallback, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate, useParams } from 'react-router';

import { errorInfo, isApiError } from '../../api/errors';
import {
  getTopologyMap,
  layoutRequest,
  topologyKeys,
  updateTopologyMap,
  useTopology,
  useTopologyLink,
  useTopologyMaps,
} from '../../api/topology';
import { untrusted } from '../../api/untrusted';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { PageHeader } from '../../components/PageHeader';
import { useCan } from '../../state/permissions';
import { useUrlState } from '../../state/useUrlState';
import { TopologyQ, VIEW_UUID } from '../../state/viewsUrlState';
import { NetworkSections } from '../network/NetworkSections';
import { topologyMapPath } from '../network/paths';

import { pairKey } from './model/graph';
import { toLinkDetail, toTopologyModel } from './model/wire';
import type { TopoSelection } from './TopologyCanvas';
import { TopologyMapForm } from './TopologyMapDialog';
import type { LinkDetailRead } from './TopologyPanel';
import { TopologyView, type LayoutSave, type SaveOutcome } from './TopologyView';

import './topology.css';

export function TopologyPage() {
  const { t } = useTranslation(['common', 'topology', 'network']);
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const params = useParams();
  const rawMapId = params.mapId ?? null;
  const mapId = rawMapId !== null && VIEW_UUID.test(rawMapId) ? rawMapId : null;
  const badMapId = rawMapId !== null && mapId === null;
  const { state, set } = useUrlState(TopologyQ);
  const canEdit = useCan('topology.edit');
  const canRegister = useCan('network.manage');
  const [mapForm, setMapForm] = useState<'new' | 'edit' | null>(null);

  const query = useTopology(mapId, !badMapId);
  const maps = useTopologyMaps();
  const model = useMemo(
    () => (query.data === undefined ? null : toTopologyModel(query.data.data)),
    [query.data],
  );

  // Selection from the address: a node id, or a link id (the server's id of a node pair).
  const selection: TopoSelection | null = useMemo(() => {
    if (state.node !== undefined) return { kind: 'node', id: state.node };
    if (state.link !== undefined && model !== null) {
      const link = model.graph.links.find((l) => l.id === state.link);
      if (link !== undefined) return { kind: 'link', key: pairKey(link.a.node, link.b.node) };
    }
    return null;
  }, [state.node, state.link, model]);
  const onSelect = useCallback(
    (next: TopoSelection | null) => {
      if (next === null) {
        set({ node: undefined, link: undefined }, { replace: true });
      } else if (next.kind === 'node') {
        set({ node: next.id, link: undefined }, { replace: true });
      } else {
        const link = model?.graph.links.find((l) => pairKey(l.a.node, l.b.node) === next.key);
        set({ node: undefined, link: link?.id }, { replace: true });
      }
    },
    [set, model],
  );

  const linkQuery = useTopologyLink(
    selection?.kind === 'link' ? (state.link ?? null) : null,
    mapId,
  );
  const linkDetail: LinkDetailRead | null =
    selection?.kind !== 'link'
      ? null
      : linkQuery.data !== undefined
        ? { status: 'ready', detail: toLinkDetail(linkQuery.data.data) }
        : linkQuery.isError
          ? { status: 'error' }
          : { status: 'loading' };

  const onSaveLayout = useCallback(
    async (save: LayoutSave): Promise<SaveOutcome> => {
      if (mapId === null) return 'failed';
      try {
        const detail = await getTopologyMap(mapId);
        await updateTopologyMap(
          mapId,
          layoutRequest(detail.data, save.layoutMode, save.layout, save.version),
        );
        await queryClient.invalidateQueries({ queryKey: topologyKeys.all() });
        return 'saved';
      } catch (error) {
        if (isApiError(error) && error.status === 409 && error.code === 'version_conflict') {
          return 'conflict';
        }
        return 'failed';
      }
    },
    [mapId, queryClient],
  );

  const notFound =
    badMapId || (query.isError && isApiError(query.error) && query.error.status === 404);
  const names = useMemo(
    () => new Map((model?.graph.nodes ?? []).map((n) => [n.id, n.name])),
    [model],
  );
  const mapChoices = (maps.data?.data ?? []).map((m) => ({ id: m.id, name: m.name }));
  // What the viewer typed (kept in the address); the search box shows it as its own value.
  const searchText: string = state.q === undefined ? '' : String(state.q);

  return (
    <section className="topo-page" aria-labelledby="topo-title" data-testid="topo-page">
      <PageHeader
        title={t('topology:page.title')}
        titleId="topo-title"
        description={t('topology:page.description')}
      />
      <NetworkSections current="topology" />
      {notFound ? (
        <EmptyState
          title={t('topology:page.mapNotFound.title')}
          description={t('topology:page.mapNotFound.description')}
          actions={[
            {
              label: t('topology:page.mapNotFound.back'),
              primary: true,
              onClick: () => {
                void navigate(topologyMapPath(null));
              },
            },
          ]}
          data-testid="topo-map-not-found"
        />
      ) : model === null ? (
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
        <TopologyView
          graph={model.graph}
          map={model.map}
          maps={mapChoices}
          onMapChange={(id) => {
            void navigate(topologyMapPath(id));
          }}
          q={searchText}
          onQuery={(q) => {
            set({ q: q === '' ? undefined : untrusted(q) }, { replace: true });
          }}
          problems={state.problems}
          onProblems={(on) => {
            set({ problems: on }, { replace: true });
          }}
          selection={selection}
          onSelect={onSelect}
          linkDetail={linkDetail}
          updatedAt={query.dataUpdatedAt > 0 ? query.dataUpdatedAt : null}
          refreshFailed={query.isError}
          canEdit={canEdit}
          canRegister={canRegister}
          onSaveLayout={onSaveLayout}
          onReload={() => {
            void queryClient.invalidateQueries({ queryKey: topologyKeys.all() });
          }}
          actions={
            canEdit ? (
              <>
                <button
                  type="button"
                  className="control-button"
                  onClick={() => {
                    setMapForm('new');
                  }}
                  data-testid="topo-map-new"
                >
                  {t('topology:maps.create')}
                </button>
                {mapId === null ? null : (
                  <button
                    type="button"
                    className="control-button"
                    onClick={() => {
                      setMapForm('edit');
                    }}
                    data-testid="topo-map-settings"
                  >
                    {t('topology:maps.edit')}
                  </button>
                )}
              </>
            ) : null
          }
        />
      )}
      {mapForm === null ? null : (
        <TopologyMapForm
          mapId={mapForm === 'edit' ? mapId : null}
          names={names}
          onSaved={(id) => {
            setMapForm(null);
            void queryClient.invalidateQueries({ queryKey: topologyKeys.all() });
            void navigate(topologyMapPath(id));
          }}
          onDeleted={() => {
            setMapForm(null);
            void queryClient.invalidateQueries({ queryKey: topologyKeys.all() });
            void navigate(topologyMapPath(null));
          }}
          onClose={() => {
            setMapForm(null);
          }}
        />
      )}
    </section>
  );
}
