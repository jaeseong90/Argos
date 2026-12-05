// SPDX-License-Identifier: Apache-2.0
//
// The trace tree (left) and timeline (right) of docs/15 §9.5 / 05 §2.8 in one DOM virtual list
// (DSN-15-11, WAI-ARIA treegrid): one row per transaction (app (env) · service, instance, version,
// status, error, elapsed), the caller's HTTP step drawn as its own row right above each callee
// with the grey network / wait parts (D-05), external calls to uninstrumented systems and the
// missing-node placeholders with the server's reason. Bars take their application's colour (a
// transaction its own, a caller's HTTP step and an external call the caller's, outlined); rows on
// the critical path have a bold outline and their time in bold while the other bars are dimmed.
// The list sits in a card whose toolbar is the legend; the focused node's panel follows.
//
// Keys: ↑↓ Home End PageUp PageDown move, → ← expand / collapse, Enter opens: a transaction its
// detail (with the ts hint), a caller step or an external call the caller's detail on the ext tab,
// a "not collected yet" placeholder queries again. The mouse targets inside a row (caret, app
// link, query again) are out of the tab order; the node panel below the list offers the same
// actions to the keyboard for the focused row.
import { useMemo, useState, type CSSProperties, type MouseEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { Card } from '../../../components/Card';
import { InstanceName } from '../../../components/InstanceName';
import { NavIcon, type NavIconName } from '../../../components/NavIcon';
import { safeHref } from '../../../components/safeHref';
import { SafeText } from '../../../components/SafeText';
import {
  TimeScale,
  VirtualRows,
  WATERFALL_INDENT_PX,
  WaterfallRow,
  type WaterfallSegment,
} from '../../../components/waterfall';
import type { ColorToken } from '../../../styles/tokens';
import { formatDuration } from '../../../utils/format';
import { callLabelKey, externalLabelKey } from '../../transaction/model/stepLabel';
import { appColorMap, type TraceAppColor } from '../model/appColors';
import {
  CLOCK_SHIFT_REPORT_MS,
  flattenTraceTree,
  rowInterval,
  waitIntervals,
  type CallRow,
  type ExternalRow,
  type MissingRow,
  type TraceRow,
  type TraceTree,
  type TxRow,
} from '../model/traceTree';

import { MissingLabel, RestrictedAppLabel } from './labels';
import { TraceNodePanel } from './TraceNodePanel';
import { TraceRowTooltip } from './TraceRowTooltip';

/**
 * Share of the label column (tree side: name, instance, version, status, time) in the timeline:
 * about 640 px at 1366 px and wider on a wide screen, where the node names were cut at the same
 * fixed width with half the screen free (audit A-07).
 */
export const TRACE_LABEL_RATIO = 0.57;

export interface TraceLinks {
  /** The detail route of a transaction with the ts hint (and an optional tab). */
  readonly detail: (appId: number, txId: string, ts: string, tab?: 'ext') => string;
  /** The dashboard of an application for the trace's time range. */
  readonly dashboard: (appId: number) => string;
}

export interface TraceTimelineProps {
  readonly tree: TraceTree;
  /** The applications of the trace with their colours (traceAppColors). */
  readonly apps?: readonly TraceAppColor[];
  /** The legend, shown in the toolbar of the timeline card. */
  readonly legend?: ReactNode;
  readonly links: TraceLinks;
  readonly onNavigate: (href: string) => void;
  /** "Query again" of the not-collected-yet placeholders (refetch). */
  readonly onQueryAgain: () => void;
  readonly fetching: boolean;
}

/** Stops a click inside a row from activating the row; plain clicks navigate in the app. */
function inRowLink(href: string, onNavigate: (href: string) => void) {
  return (event: MouseEvent<HTMLAnchorElement>): void => {
    event.stopPropagation();
    if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
      return;
    }
    event.preventDefault();
    onNavigate(href);
  };
}

/** A 16px line icon in a fixed slot (decorative unless `label` names it). */
function RowIcon({
  name,
  label,
  className,
  testId,
}: {
  readonly name: NavIconName;
  readonly label?: string;
  readonly className?: string;
  readonly testId?: string;
}) {
  return (
    <span
      className={`trace-icon${className === undefined ? '' : ` ${className}`}`}
      role={label === undefined ? undefined : 'img'}
      aria-label={label}
      aria-hidden={label === undefined ? true : undefined}
      data-testid={testId}
    >
      <NavIcon name={name} />
    </span>
  );
}

/**
 * How a bar is drawn: its application's colour and, with a critical path, dimmed off it (a failed
 * bar is never dimmed: its red ring must stay visible).
 */
interface BarLook {
  readonly colorToken: ColorToken | undefined;
  readonly emphasis: 'critical' | 'muted' | undefined;
}

function barLook(
  colors: ReadonlyMap<number, ColorToken>,
  appId: number | undefined,
  critical: boolean,
  hasPath: boolean,
  failed = false,
): BarLook {
  return {
    colorToken: appId === undefined ? undefined : colors.get(appId),
    emphasis: critical ? 'critical' : hasPath && !failed ? 'muted' : undefined,
  };
}

function Caret({
  row,
  onToggle,
}: {
  readonly row: TxRow | MissingRow;
  readonly onToggle: (key: string) => void;
}) {
  const { t } = useTranslation(['common', 'trace']);
  if (row.expanded === undefined) {
    return <span className="trace-caret trace-caret--leaf" aria-hidden="true" />;
  }
  return (
    <button
      type="button"
      className="trace-caret"
      tabIndex={-1}
      aria-label={row.expanded ? t('trace:row.collapse') : t('trace:row.expand')}
      aria-expanded={row.expanded}
      data-testid="trace-row-toggle"
      onClick={(event) => {
        event.stopPropagation();
        onToggle(row.key);
      }}
    ></button>
  );
}

/** The fixed columns after the name: instance, version, status (+ error), time. */
function Columns({
  instance,
  version,
  status,
  elapsed,
}: {
  readonly instance?: ReactNode;
  readonly version?: ReactNode;
  readonly status?: ReactNode;
  readonly elapsed?: ReactNode;
}) {
  return (
    <span className="trace-cols">
      <span className="trace-col trace-col--instance">{instance}</span>
      <span className="trace-col trace-col--version">{version}</span>
      <span className="trace-col trace-col--status">{status}</span>
      <span className="trace-col trace-col--elapsed">{elapsed}</span>
    </span>
  );
}

function relative(tree: TraceTree, row: TraceRow): { startMs: number; elapsedMs: number } {
  const interval = rowInterval(row);
  return interval === null
    ? { startMs: 0, elapsedMs: 0 }
    : { startMs: interval.startMs - tree.originMs, elapsedMs: interval.elapsedMs };
}

function TxCells({
  row,
  depth,
  tree,
  links,
  onNavigate,
  onToggle,
  look,
}: {
  readonly row: TxRow;
  readonly depth: number;
  readonly tree: TraceTree;
  readonly links: TraceLinks;
  readonly onNavigate: (href: string) => void;
  readonly onToggle: (key: string) => void;
  readonly look: BarLook;
}) {
  const { t, i18n } = useTranslation(['common', 'trace']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const { item } = row;
  const node = item.node;
  const dashboard = links.dashboard(node.app_id);
  const { startMs, elapsedMs } = relative(tree, row);
  return (
    <WaterfallRow
      depth={depth}
      icon={<Caret row={row} onToggle={onToggle} />}
      name={
        <span
          className="trace-node"
          data-testid="trace-node"
          data-kind="tx"
          data-tx-id={node.tx_id}
          data-app-id={node.app_id}
          data-critical={item.critical ? 'true' : 'false'}
          data-root={item.isRoot ? 'true' : 'false'}
          data-error={node.error ? 'true' : 'false'}
          data-profile={item.profileState}
          data-clock-shift-ms={item.clockShiftMs === 0 ? undefined : item.clockShiftMs}
        >
          {item.critical ? (
            <RowIcon
              name="trace-critical"
              label={t('trace:row.critical')}
              className="trace-icon--critical"
              testId="trace-node-critical"
            />
          ) : null}
          {node.restricted ? (
            // An application the user may not see (ADR-0010 C-276): timing only, no links.
            <RestrictedAppLabel />
          ) : (
            <>
              <a
                className="trace-node__app"
                href={safeHref(dashboard)}
                tabIndex={-1}
                onClick={inRowLink(dashboard, onNavigate)}
                data-testid="trace-node-app"
              >
                <SafeText value={node.app} />
              </a>
              <span className="trace-node__env trace-env">
                <SafeText value={node.env} data-testid="trace-node-env" />
              </span>
              <span className="trace-sep" aria-hidden="true" />
              <SafeText
                value={node.service}
                className="trace-node__service"
                data-testid="trace-node-service"
              />
            </>
          )}
          {item.profileState === 'sampled_out' || item.profileState === 'lost' ? (
            <span
              className="trace-badge trace-badge--muted"
              title={
                item.profileState === 'lost'
                  ? t('common:component.partial.profileLost')
                  : t('common:component.partial.profileSampledOut')
              }
              data-testid="trace-node-profile"
            >
              {item.profileState === 'lost'
                ? t('trace:row.profileLost')
                : t('trace:row.profileSampledOut')}
            </span>
          ) : null}
          {item.callerAbsent ? (
            <span className="trace-badge trace-badge--warn" data-testid="trace-node-caller-absent">
              {t('trace:row.callerAbsent')}
            </span>
          ) : null}
          {Math.abs(item.clockShiftMs) >= CLOCK_SHIFT_REPORT_MS ? (
            // Moved inside its caller: this host's clock differs (the trace notice says by how
            // much; the panel shows the recorded start).
            <span className="trace-badge trace-badge--muted" data-testid="trace-node-clock-shift">
              {t('trace:row.clockShift')}
            </span>
          ) : null}
        </span>
      }
      trailing={
        <Columns
          instance={<InstanceName name={node.instance} data-testid="trace-node-instance" />}
          version={<SafeText value={node.version} data-testid="trace-node-version" />}
          status={
            <>
              <span data-testid="trace-node-status">{node.status}</span>
              {node.error ? (
                <span className="trace-badge trace-badge--error" data-testid="trace-node-error">
                  {t('trace:row.error')}
                </span>
              ) : null}
            </>
          }
          elapsed={
            <span
              className={item.critical ? 'trace-critical-time' : undefined}
              data-testid="trace-node-elapsed"
              data-ms={node.elapsed_ms}
            >
              {formatDuration(node.elapsed_ms, locale)}
            </span>
          }
        />
      }
      startMs={startMs}
      elapsedMs={elapsedMs}
      totalMs={tree.totalMs}
      tone="tx"
      emphasis={look.emphasis}
      colorToken={look.colorToken}
      error={node.error}
      // A failed transaction says so on its bar too (an error mark at its end), not only by the
      // red ring (round 3 review P3 4).
      markers={
        node.error && elapsedMs > 0
          ? [{ kind: 'error', offsetMs: startMs + elapsedMs, label: t('trace:row.error') }]
          : []
      }
      data-testid="trace-row-tx"
    />
  );
}

function CallCells({
  row,
  depth,
  tree,
  look,
}: {
  readonly row: CallRow;
  readonly depth: number;
  readonly tree: TraceTree;
  readonly look: BarLook;
}) {
  const { t, i18n } = useTranslation(['common', 'trace']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const { gap, item } = row;
  const { startMs, elapsedMs } = relative(tree, row);
  // A fixed key from the callee's service (kafka:<topic> is a Kafka listener), never the name.
  const callLabel = callLabelKey(item.node.restricted ? null : item.node.service);
  const segments: WaterfallSegment[] = waitIntervals(item).map((w) => ({
    startMs: w.startMs - tree.originMs,
    elapsedMs: w.elapsedMs,
    kind: 'wait',
  }));
  return (
    <WaterfallRow
      depth={depth}
      icon={<RowIcon name="trace-call" />}
      name={
        <span
          className="trace-node trace-node--call"
          data-testid="trace-call"
          data-callee-tx-id={item.node.tx_id}
          data-caller-ms={gap.callerStepMs}
          data-callee-ms={gap.calleeMs}
          data-wait-ms={gap.waitMs ?? undefined}
          data-clock-offset={gap.clockOffset ? 'true' : 'false'}
          data-critical={row.critical ? 'true' : 'false'}
        >
          <span className="trace-node__label">{t(`trace:row.${callLabel}`)}</span>
          {item.node.restricted ? (
            <RestrictedAppLabel />
          ) : (
            <SafeText value={item.node.app} className="trace-node__service" />
          )}
          {gap.clockOffset ? (
            <span className="trace-badge trace-badge--warn" data-testid="trace-call-clock-offset">
              <RowIcon name="notice-warn" className="trace-icon--inline" />
              {t('trace:row.clockOffset', {
                caller: formatDuration(gap.callerStepMs, locale),
                callee: formatDuration(gap.calleeMs, locale),
              })}
            </span>
          ) : (
            <span className="trace-call__wait" data-testid="trace-call-wait">
              {t('trace:row.wait', { value: formatDuration(gap.waitMs ?? 0, locale) })}
            </span>
          )}
        </span>
      }
      trailing={
        <Columns
          elapsed={
            <span
              className={row.critical ? 'trace-critical-time' : undefined}
              data-testid="trace-call-elapsed"
              data-ms={gap.callerStepMs}
            >
              {formatDuration(gap.callerStepMs, locale)}
            </span>
          }
        />
      }
      startMs={startMs}
      elapsedMs={elapsedMs}
      totalMs={tree.totalMs}
      tone="http"
      segments={segments}
      emphasis={look.emphasis}
      colorToken={look.colorToken}
      appearance={look.colorToken === undefined ? 'solid' : 'outline'}
      data-testid="trace-row-call"
    />
  );
}

function ExternalCells({
  row,
  depth,
  tree,
  look,
}: {
  readonly row: ExternalRow;
  readonly depth: number;
  readonly tree: TraceTree;
  readonly look: BarLook;
}) {
  const { t, i18n } = useTranslation(['common', 'trace']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const external = row.item.external;
  const { startMs, elapsedMs } = relative(tree, row);
  // A fixed key from the host's scheme (redis://, kafka://), never the host.
  const externalLabel = externalLabelKey(external.host);
  return (
    <WaterfallRow
      depth={depth}
      icon={<RowIcon name="trace-external" />}
      name={
        <span
          className="trace-node trace-node--external"
          data-testid="trace-external"
          data-caller-tx-id={external.caller_tx_id}
          data-error={external.error ? 'true' : 'false'}
        >
          <span className="trace-badge trace-badge--external" data-testid="trace-external-label">
            {t(`trace:row.${externalLabel}`)}
          </span>
          <SafeText value={external.host} mono data-testid="trace-external-host" />
          <SafeText
            value={external.path_pattern}
            mono
            className="trace-node__service"
            data-testid="trace-external-path"
          />
        </span>
      }
      trailing={
        <Columns
          status={
            <>
              <span data-testid="trace-external-status">
                {external.status ?? t('trace:row.noResponse')}
              </span>
              {external.error ? (
                <span className="trace-badge trace-badge--error" data-testid="trace-external-error">
                  {t('trace:row.error')}
                </span>
              ) : null}
            </>
          }
          elapsed={
            <span data-testid="trace-external-elapsed" data-ms={external.elapsed_ms}>
              {formatDuration(external.elapsed_ms, locale)}
            </span>
          }
        />
      }
      startMs={startMs}
      elapsedMs={elapsedMs}
      totalMs={tree.totalMs}
      tone="external"
      dashed
      emphasis={look.emphasis}
      colorToken={look.colorToken}
      appearance={look.colorToken === undefined ? 'solid' : 'outline'}
      error={external.error}
      data-testid="trace-row-external"
    />
  );
}

function MissingCells({
  row,
  depth,
  onToggle,
  onQueryAgain,
  fetching,
}: {
  readonly row: MissingRow;
  readonly depth: number;
  readonly onToggle: (key: string) => void;
  readonly onQueryAgain: () => void;
  readonly fetching: boolean;
}) {
  const { t } = useTranslation(['common', 'trace']);
  const { missing } = row.item;
  const notYet = missing.reason === 'not_yet_collected';
  return (
    <div className="waterfall-row" data-testid="trace-row-missing" data-depth={depth}>
      <div
        role="gridcell"
        className={`waterfall-row__label${depth > 0 ? ' waterfall-row__label--nested' : ''}`}
        style={
          {
            paddingLeft: `${String(4 + depth * WATERFALL_INDENT_PX)}px`,
            '--waterfall-guides': `${String(depth * WATERFALL_INDENT_PX)}px`,
          } as CSSProperties
        }
      >
        <span className="waterfall-row__type">
          <Caret row={row} onToggle={onToggle} />
        </span>
        <span
          className="waterfall-row__name trace-node trace-node--missing"
          data-testid="trace-missing"
          data-reason={missing.reason}
          data-role={row.item.role}
          data-tx-id={missing.tx_id}
        >
          <RowIcon name={notYet ? 'trace-pending' : 'trace-unknown'} />
          <span className="trace-node__label">
            <MissingLabel row={row} />
          </span>
          {notYet ? (
            <button
              type="button"
              className="trace-inline-button"
              tabIndex={-1}
              disabled={fetching}
              data-testid="trace-missing-query-again"
              onClick={(event) => {
                event.stopPropagation();
                onQueryAgain();
              }}
            >
              {t('trace:row.queryAgain')}
            </button>
          ) : null}
        </span>
      </div>
      <div role="gridcell" className="waterfall-row__track trace-missing__track">
        <span className="trace-missing__note">{t('trace:row.noTime')}</span>
      </div>
    </div>
  );
}

/** The transaction a row opens on Enter or click, or null. */
export function rowTarget(row: TraceRow, links: TraceLinks): string | null {
  switch (row.kind) {
    case 'tx':
      // A restricted transaction has no detail the user may open (ADR-0010 C-276).
      return row.item.node.restricted
        ? null
        : links.detail(row.item.node.app_id, row.item.node.tx_id, row.item.node.ts);
    case 'call': {
      const caller = row.item.caller;
      return caller === null || caller.restricted
        ? null
        : links.detail(caller.app_id, caller.tx_id, caller.ts, 'ext');
    }
    case 'external': {
      const caller = row.item.caller;
      return caller === null ? null : links.detail(caller.app_id, caller.tx_id, caller.ts, 'ext');
    }
    case 'missing':
      return null;
  }
}

/**
 * The indent of each row (round 3 review P3 4): a transaction called over HTTP hangs one step under
 * its caller's HTTP step row, which sits where the tree puts the callee; its children follow one
 * step further. The tree levels (aria-level) do not change: the call row and its callee keep the
 * same level, only the drawing nests them (with the tree guides of WaterfallRow).
 */
export function visualDepths(rows: readonly TraceRow[]): Map<string, number> {
  const depths = new Map<string, number>();
  for (const row of rows) {
    const parent =
      row.parentKey === null ? -1 : (depths.get(row.parentKey) ?? Math.max(-1, row.level - 2));
    if (row.kind === 'call') {
      depths.set(row.key, parent + 1);
    } else {
      const underCall = row.kind === 'tx' && row.item.gap !== null ? 1 : 0;
      depths.set(row.key, parent + 1 + underCall);
    }
  }
  return depths;
}

export function TraceTimeline({
  tree,
  apps = [],
  legend,
  links,
  onNavigate,
  onQueryAgain,
  fetching,
}: TraceTimelineProps) {
  const { t } = useTranslation(['common', 'trace']);
  const [collapsed, setCollapsed] = useState<ReadonlySet<string>>(() => new Set());
  const [focusedKey, setFocusedKey] = useState<string | null>(null);
  const rows = useMemo(() => flattenTraceTree(tree, collapsed), [tree, collapsed]);
  const depths = useMemo(() => visualDepths(rows), [rows]);
  const depthOf = (row: TraceRow): number => depths.get(row.key) ?? row.level - 1;
  const colors = useMemo(() => appColorMap(apps), [apps]);
  const hasPath = tree.critical.size > 0;
  const found = focusedKey === null ? -1 : rows.findIndex((row) => row.key === focusedKey);
  const focusedIndex = found >= 0 ? found : null;
  const rootIndex = rows.findIndex((row) => row.kind === 'tx' && row.item.isRoot);
  const panelRow = rows[focusedIndex ?? (rootIndex >= 0 ? rootIndex : 0)];

  const toggle = (key: string, expanded?: boolean): void => {
    setCollapsed((current) => {
      const next = new Set(current);
      const open = expanded ?? next.has(key);
      if (open) {
        next.delete(key);
      } else {
        next.add(key);
      }
      return next;
    });
  };

  const activate = (row: TraceRow): void => {
    if (row.kind === 'missing') {
      if (row.item.missing.reason === 'not_yet_collected' && !fetching) {
        onQueryAgain();
      }
      return;
    }
    const target = rowTarget(row, links);
    if (target !== null) {
      onNavigate(target);
    }
  };

  return (
    <div className="trace-timeline" data-testid="trace-timeline">
      <Card
        title={t('trace:list.title')}
        toolbar={legend}
        flush
        className="trace-timeline__card"
        data-testid="trace-timeline-card"
      >
        <VirtualRows<TraceRow>
          items={rows}
          getKey={(row) => row.key}
          label={t('trace:list.label')}
          labelRatio={TRACE_LABEL_RATIO}
          rowTestId="trace-row"
          data-testid="trace-rows"
          focusedIndex={focusedIndex}
          onFocusedIndexChange={(index) => {
            setFocusedKey(rows[index]?.key ?? null);
          }}
          getMeta={(row) => ({
            level: row.level,
            expanded: row.kind === 'tx' || row.kind === 'missing' ? row.expanded : undefined,
            selected: panelRow !== undefined && row.key === panelRow.key,
          })}
          onActivate={activate}
          onExpandedChange={(row, _index, expanded) => {
            toggle(row.key, expanded);
          }}
          renderTooltip={(row) => <TraceRowTooltip row={row} tree={tree} />}
          header={
            <TimeScale
              totalMs={tree.totalMs}
              label={
                <span className="trace-cols trace-cols--header" data-testid="trace-list-header">
                  <span className="trace-col trace-col--name">{t('trace:list.column.node')}</span>
                  <span className="trace-col trace-col--instance">
                    {t('trace:list.column.instance')}
                  </span>
                  <span className="trace-col trace-col--version">
                    {t('trace:list.column.version')}
                  </span>
                  <span className="trace-col trace-col--status">
                    {t('trace:list.column.status')}
                  </span>
                  <span className="trace-col trace-col--elapsed">
                    {t('trace:list.column.elapsed')}
                  </span>
                </span>
              }
            />
          }
          renderRow={(row) => {
            switch (row.kind) {
              case 'tx':
                return (
                  <TxCells
                    row={row}
                    depth={depthOf(row)}
                    tree={tree}
                    links={links}
                    onNavigate={onNavigate}
                    onToggle={toggle}
                    look={barLook(
                      colors,
                      row.item.node.app_id,
                      row.item.critical,
                      hasPath,
                      row.item.node.error,
                    )}
                  />
                );
              case 'call':
                return (
                  <CallCells
                    row={row}
                    depth={depthOf(row)}
                    tree={tree}
                    look={barLook(
                      colors,
                      row.item.caller?.app_id ?? row.item.node.app_id,
                      row.critical,
                      hasPath,
                    )}
                  />
                );
              case 'external':
                return (
                  <ExternalCells
                    row={row}
                    depth={depthOf(row)}
                    tree={tree}
                    look={barLook(
                      colors,
                      row.item.caller?.app_id,
                      false,
                      hasPath,
                      row.item.external.error,
                    )}
                  />
                );
              case 'missing':
                return (
                  <MissingCells
                    row={row}
                    depth={depthOf(row)}
                    onToggle={toggle}
                    onQueryAgain={onQueryAgain}
                    fetching={fetching}
                  />
                );
            }
          }}
        />
      </Card>
      {panelRow === undefined ? null : (
        <TraceNodePanel
          row={panelRow}
          tree={tree}
          links={links}
          onNavigate={onNavigate}
          onQueryAgain={onQueryAgain}
          fetching={fetching}
        />
      )}
    </div>
  );
}
