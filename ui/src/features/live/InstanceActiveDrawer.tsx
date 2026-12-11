// SPDX-License-Identifier: Apache-2.0
//
// The running transactions of one instance, opened from its equalizer bar (docs/15 §9.24, ADR-0011
// C-329 (2)): a side drawer over the console with the active transactions screen's list (the same
// columns, elapsed colours of the viewer's thresholds) filtered to the instance, and for a chosen
// row the same detail and actions (running SQL and bind values by role, profile so far, this
// thread's stack, the thread dump, the instance detail; WO-35, WO-37, C-319). Data: the `active`
// snapshot of the application (REST, then the 5-second topic) while the drawer is open, so the
// console itself stays on the one-second pulse. A dialog: Esc and the close button close it and the
// focus goes back to the bar that opened it.
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { ActiveInstance, ActiveItem } from '../../api/active';
import { errorInfo } from '../../api/errors';
import { untrusted, type Untrusted } from '../../api/untrusted';
import { DataTable } from '../../components/DataTable';
import { ErrorState } from '../../components/ErrorState';
import { InstanceName } from '../../components/InstanceName';
import { LoadingState } from '../../components/LoadingState';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import {
  ActiveQ,
  buildUrl,
  carriedState,
  defaultState,
  type CommonState,
} from '../../state/urlState';
import { ActiveDetailPanel } from '../active/ActiveDetailPanel';
import { BandLegend } from '../active/bands';
import { activeColumns } from '../active/columns';
import { instanceBands, itemKey, type Thresholds } from '../active/model';
import { instanceHref, RowActions } from '../active/RowActions';
import { useActiveSnapshot } from '../active/useActiveSnapshot';

const FOCUSABLE =
  'button:not([disabled]), input:not([disabled]), a[href], [tabindex]:not([tabindex="-1"])';

export interface InstanceActiveDrawerProps {
  readonly appId: number;
  readonly instanceId: number;
  /** The application's overview row (its name), null when not known. */
  readonly app: { readonly name: Untrusted } | null;
  /** Instance names by id (collected text). */
  readonly instanceNames: ReadonlyMap<number, Untrusted>;
  readonly thresholds: Thresholds;
  /** The console's global keys (env, kind, ...), carried by the links. */
  readonly current: Partial<CommonState>;
  readonly onClose: () => void;
}

/** The active transactions screen of the application, filtered to the instance. */
export function activeScreenHref(
  appId: number,
  instanceId: number,
  current: Partial<CommonState>,
): string {
  return buildUrl(`/apps/${String(appId)}/active`, ActiveQ, {
    ...defaultState(ActiveQ),
    ...carriedState(current),
    filters: [{ field: 'instance', op: 'eq', value: untrusted(String(instanceId)) }],
  });
}

const NO_ITEMS: readonly ActiveItem[] = [];
const NO_INSTANCES: readonly ActiveInstance[] = [];

export function InstanceActiveDrawer({
  appId,
  instanceId,
  app,
  instanceNames,
  thresholds,
  current,
  onClose,
}: InstanceActiveDrawerProps) {
  const { t } = useTranslation(['common', 'live']);
  const { t: ta } = useTranslation(['common', 'active']);
  const format = useFormat();
  const titleId = useId();
  const instanceName = instanceNames.get(instanceId);
  const panelRef = useRef<HTMLDivElement>(null);
  const onCloseRef = useRef(onClose);
  useEffect(() => {
    onCloseRef.current = onClose;
  }, [onClose]);
  const snapshot = useActiveSnapshot(appId);
  const shown = snapshot.shown?.data ?? null;
  const instances = shown?.per_instance ?? NO_INSTANCES;
  const all = shown?.items ?? NO_ITEMS;
  const items = useMemo(
    () => all.filter((item) => item.instance_id === instanceId),
    [all, instanceId],
  );
  const instance = instances.find((row) => row.instance_id === instanceId) ?? null;
  const bands = instance === null ? null : instanceBands(instance, all, thresholds);
  const instanceMap = useMemo(
    () => new Map(instances.map((row) => [row.instance_id, row])),
    [instances],
  );
  const [selected, setSelected] = useState<string | null>(null);
  const selectedItem =
    selected === null ? null : (items.find((item) => itemKey(item) === selected) ?? null);
  const columns = useMemo(
    () =>
      activeColumns({
        t: ta,
        format,
        thresholds,
        instances: instanceMap,
        instanceHref: (id) => instanceHref(appId, id, current),
      }),
    [ta, format, thresholds, instanceMap, appId, current],
  );

  // Dialog behaviour: focus inside on open, Tab kept inside, Esc closes, focus back on close.
  useEffect(() => {
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const panel = panelRef.current;
    panel?.focus();
    const onKeyDown = (event: KeyboardEvent): void => {
      if (panel === null) {
        return;
      }
      if (event.key === 'Escape' && !event.defaultPrevented) {
        const dialogs = document.querySelectorAll('[role="dialog"][aria-modal="true"]');
        if (dialogs[dialogs.length - 1] !== panel) {
          return;
        }
        event.preventDefault();
        onCloseRef.current();
        return;
      }
      if (event.key !== 'Tab' || !panel.contains(document.activeElement)) {
        return;
      }
      const focusable = Array.from(panel.querySelectorAll<HTMLElement>(FOCUSABLE));
      const first = focusable[0];
      const last = focusable[focusable.length - 1];
      if (first === undefined || last === undefined) {
        return;
      }
      if (
        event.shiftKey &&
        (document.activeElement === first || document.activeElement === panel)
      ) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    };
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('keydown', onKeyDown);
      if (opener !== null && opener.isConnected) {
        opener.focus();
      }
    };
  }, []);

  let body;
  if (shown === null && snapshot.query.isError) {
    body = (
      <ErrorState
        error={errorInfo(snapshot.query.error)}
        onRetry={() => {
          void snapshot.query.refetch();
        }}
        data-testid="live-drawer-error"
      />
    );
  } else if (shown === null) {
    body = <LoadingState variant="table" data-testid="live-drawer-loading" />;
  } else {
    body = (
      <>
        <div className="live-drawer__facts">
          <BandLegend thresholds={thresholds} totals={bands?.bands ?? [0, 0, 0, 0]} />
          <span className="live-drawer__asof" data-testid="live-drawer-asof">
            {shown.snapshot_at === null
              ? null
              : t('live:drawer.asOf', { time: format.time(Date.parse(shown.snapshot_at)) })}
          </span>
        </div>
        <DataTable<ActiveItem>
          tableId="live-active"
          caption={t('live:drawer.caption')}
          columns={columns}
          rows={items}
          rowKey={itemKey}
          sort={{ id: 'elapsed_ms', desc: true }}
          dataComplete
          onRowOpen={(item) => {
            setSelected(itemKey(item));
          }}
          maxHeight={320}
          empty={{
            title: t('live:drawer.empty.title'),
            description: t('live:drawer.empty.description'),
          }}
          data-testid="live-drawer-table"
        />
        {selectedItem === null ? null : (
          <>
            <RowActions
              appId={appId}
              item={selectedItem}
              running
              current={current}
              onClear={() => {
                setSelected(null);
              }}
            />
            <ActiveDetailPanel
              key={itemKey(selectedItem)}
              appId={appId}
              item={selectedItem}
              running
            />
          </>
        )}
      </>
    );
  }

  return (
    <div className="live-drawer__backdrop">
      <div
        ref={panelRef}
        className="live-drawer"
        role="dialog"
        aria-modal="true"
        aria-labelledby={titleId}
        tabIndex={-1}
        data-testid="live-drawer"
        data-instance={instanceId}
      >
        <div className="live-drawer__header">
          <h2 id={titleId} className="live-drawer__title">
            {t('live:drawer.title')}{' '}
            {instanceName === undefined ? (
              ta('active:bars.unnamed', { id: instanceId })
            ) : (
              <InstanceName name={instanceName} />
            )}
          </h2>
          <span className="live-drawer__app">
            {app === null ? null : <SafeText value={app.name} />}
          </span>
          <Link
            to={activeScreenHref(appId, instanceId, current)}
            className="control-button"
            data-testid="live-drawer-active-link"
          >
            {t('live:drawer.openActive')}
          </Link>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="live-drawer-close"
          >
            {t('live:drawer.close')}
          </button>
        </div>
        {body}
      </div>
    </div>
  );
}
