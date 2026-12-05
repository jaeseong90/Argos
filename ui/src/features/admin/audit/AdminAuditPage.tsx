// SPDX-License-Identifier: Apache-2.0
//
// Audit log `/admin/audit` (docs/15 §9.10, docs/16 §9.6, §11, WO-39): the records of the global
// range with exact actor, action, target type and target id filters (URL keys, at most 256
// characters each), newest first in cursor pages of 500, the before/after of a record as JSON text
// (CodeBlock) and the server's CSV of the same question (at most 10 exports a minute: a 429 says
// when to retry). Actor names, reasons, request ids and target names are text (SEC-60). For
// administrators (`audit.read`).
//
// Look (docs/15 §13.1, ADR-0010 C-271): the shared page header; the filters in the card toolbar
// (actor and target id as text, action and target type as searchable selects over the closed lists
// of 16 §11.1 and the server's target types, "Apply filters" as a plain button) with Export CSV at
// the right end; target types and actions with readable names (the code stays in the tooltip).
import { useInfiniteQuery, type InfiniteData } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  auditKeys,
  exportAudit,
  listAudit,
  type AuditFilter,
  type AuditRecord,
} from '../../../api/admin/audit';
import type { Enveloped } from '../../../api/client';
import { errorInfo, isApiError } from '../../../api/errors';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { CodeBlock } from '../../../components/CodeBlock';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { Hint } from '../../../components/Hint';
import { InstanceName } from '../../../components/InstanceName';
import { NavIcon, type NavIconName } from '../../../components/NavIcon';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { Select, type SelectOption } from '../../../components/Select';
import { AdminAuditQ } from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { MISSING_DASH } from '../../../utils/missing';
import { ROW_ACTIONS_WIDTH, TimeCell } from '../common/cells';

import {
  AUDIT_ACTION_CODES,
  AUDIT_TARGET_TYPES,
  auditActionLabel,
  auditResultLabel,
  auditTargetTypeLabel,
  actorTypeLabel,
} from './labels';

import '../common/admin.css';

type ScreenState = 'loading' | 'empty' | 'error' | 'ready';

const FILTER_FIELDS = ['actor', 'action', 'target_type', 'target_id'] as const;
type FilterField = (typeof FILTER_FIELDS)[number];

/** A record's before/after as indented JSON text (null when absent). */
function jsonText(value: unknown): string | null {
  if (value === null || value === undefined) {
    return null;
  }
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return null;
  }
}

/** The icon of each actor type (user, agent, the server itself). */
const ACTOR_ICONS = {
  user: 'account',
  agent: 'instances',
  system: 'admin-config',
} as const satisfies Record<AuditRecord['actor']['type'], NavIconName>;

/** Window height minus the shell, header, filters and card chrome around the audit table. */
const AUDIT_CHROME_PX = 360;

/** The audit table's viewport height for a window height: at least 320px, at most 1200px. */
export function auditHeightFor(windowHeight: number): number {
  return Math.min(1200, Math.max(320, Math.round(windowHeight - AUDIT_CHROME_PX)));
}

/** The window's inner height, kept up to date on resize. */
function useWindowHeight(): number {
  const [height, setHeight] = useState(() => window.innerHeight);
  useEffect(() => {
    const onResize = (): void => {
      setHeight(window.innerHeight);
    };
    window.addEventListener('resize', onResize);
    return () => {
      window.removeEventListener('resize', onResize);
    };
  }, []);
  return height;
}

export function AdminAuditPage() {
  const { t } = useTranslation(['common', 'admin']);
  const { state, set } = useUrlState(AdminAuditQ);
  const time = useTimeRange(AdminAuditQ);
  const range = time.queryRange;
  const auditHeight = auditHeightFor(useWindowHeight());
  const filter: AuditFilter = useMemo(
    () => ({
      from: range.from,
      to: range.to,
      actor: state.actor,
      action: state.action,
      targetType: state.target_type,
      targetId: state.target_id,
    }),
    [range.from, range.to, state.actor, state.action, state.target_type, state.target_id],
  );
  const [draft, setDraft] = useState<Record<FilterField, string> | null>(null);
  const shownDraft: Record<FilterField, string> = draft ?? {
    actor: state.actor ?? '',
    action: state.action ?? '',
    target_type: state.target_type ?? '',
    target_id: state.target_id ?? '',
  };
  const [opened, setOpened] = useState<string | null>(null);
  // The table's row count and Columns sit in the filter row, before Export (round 4 review).
  const [tableTools, setTableTools] = useState<HTMLElement | null>(null);
  const [csvBusy, setCsvBusy] = useState(false);
  const [csvError, setCsvError] = useState<unknown>(null);

  const query = useInfiniteQuery<
    Enveloped<AuditRecord[]>,
    Error,
    InfiniteData<Enveloped<AuditRecord[]>, string | null>,
    ReturnType<typeof auditKeys.list>,
    string | null
  >({
    queryKey: auditKeys.list(filter),
    queryFn: ({ pageParam, signal }) => listAudit(filter, pageParam, signal),
    initialPageParam: null,
    getNextPageParam: (last) =>
      last.meta.next_cursor === null || last.meta.next_cursor === undefined
        ? undefined
        : last.meta.next_cursor,
    placeholderData: (previous) => previous,
  });
  const rows = useMemo(() => query.data?.pages.flatMap((page) => page.data) ?? [], [query.data]);
  const openedRecord = rows.find((row) => row.id === opened) ?? null;

  const applyFilters = (): void => {
    const value = (text: string) => (text.trim() === '' ? undefined : untrusted(text.trim()));
    if (
      set({
        actor: value(shownDraft.actor),
        action: value(shownDraft.action),
        target_type: value(shownDraft.target_type),
        target_id: value(shownDraft.target_id),
      })
    ) {
      setDraft(null);
    }
  };

  const runExport = async (): Promise<void> => {
    setCsvBusy(true);
    setCsvError(null);
    try {
      await exportAudit(filter);
    } catch (error) {
      setCsvError(error);
    } finally {
      setCsvBusy(false);
    }
  };

  const columns: DataTableColumn<AuditRecord>[] = [
    {
      id: 'ts',
      header: t('admin:audit.column.ts'),
      value: (row) => row.ts,
      kind: 'datetime',
      render: (row) => <TimeCell iso={row.ts} />,
    },
    {
      id: 'actor',
      header: t('admin:audit.column.actor'),
      value: (row) => row.actor.name ?? row.actor.id,
      width: 128,
      grow: 1,
      // The actor type is an icon (user, agent, server) named for screen readers and in its hint,
      // so the name keeps the cell's width (readability audit O-02).
      render: (row) => (
        <span className="admin-cell-split" data-actor-type={row.actor.type}>
          <Hint title={actorTypeLabel(t, row.actor.type)}>
            <span className="admin-actor-icon" data-testid="admin-audit-actor-type">
              <span aria-hidden="true">
                <NavIcon name={ACTOR_ICONS[row.actor.type]} />
              </span>
              <span className="visually-hidden">{actorTypeLabel(t, row.actor.type)}</span>
            </span>
          </Hint>
          {row.actor.name !== null ? (
            <SafeText value={row.actor.name} data-testid="admin-audit-actor" />
          ) : row.actor.id !== null ? (
            <SafeText value={row.actor.id} mono />
          ) : null}
        </span>
      ),
    },
    {
      id: 'ip',
      header: t('admin:audit.column.ip'),
      value: (row) => row.ip,
      width: 112,
      mono: true,
    },
    {
      // The readable label; the stable code stays in the tooltip, the filter and the CSV.
      id: 'action',
      header: t('admin:audit.column.action'),
      value: (row) => row.action,
      width: 168,
      grow: 1,
      render: (row) => {
        const label = auditActionLabel(t, row.action);
        return label === null ? (
          <span className="admin-input--mono" data-action={row.action}>
            {row.action}
          </span>
        ) : (
          <Hint title={<span className="admin-input--mono">{row.action}</span>}>
            <span data-action={row.action} data-testid="admin-audit-action">
              {label}
            </span>
          </Hint>
        );
      },
    },
    {
      id: 'target',
      header: t('admin:audit.column.target'),
      value: (row) => row.target.name ?? row.target.id,
      width: 140,
      grow: 2,
      render: (row) =>
        row.target.type === null && row.target.id === null && row.target.name === null ? (
          <span className="admin-muted">{MISSING_DASH}</span>
        ) : (
          <span className="admin-cell-split">
            {row.target.type === null ? null : (
              <span
                className="admin-muted admin-cell-split__fixed"
                data-target-type={row.target.type}
              >
                {auditTargetTypeLabel(t, row.target.type)}
              </span>
            )}
            {row.target.name !== null ? (
              row.target.type === 'instance' ? (
                // An instance keeps its distinguishing end ("order-api-7d9…-x2k4p", X-01).
                <InstanceName name={row.target.name} data-testid="admin-audit-target" />
              ) : (
                <SafeText value={row.target.name} data-testid="admin-audit-target" />
              )
            ) : (
              <span className="admin-input--mono">{row.target.id}</span>
            )}
          </span>
        ),
    },
    {
      id: 'result',
      header: t('admin:audit.column.result'),
      value: (row) => row.result,
      width: 96,
      // Failures in red, refusals in the warning colour, successes plain (round 3 review P2).
      render: (row) => (
        <span
          className={
            row.result === 'failure'
              ? 'admin-badge admin-badge--error'
              : row.result === 'rejected'
                ? 'admin-badge admin-badge--warn'
                : undefined
          }
          data-result={row.result}
        >
          {auditResultLabel(t, row.result)}
        </span>
      ),
    },
    {
      id: 'request_id',
      header: t('admin:audit.column.requestId'),
      value: (row) => row.request_id,
      width: 128,
      render: (row) =>
        row.request_id === null ? (
          <span className="admin-muted">{MISSING_DASH}</span>
        ) : (
          <SafeText value={row.request_id} mono />
        ),
    },
    {
      id: 'details',
      header: t('admin:audit.column.details'),
      value: () => null,
      width: ROW_ACTIONS_WIDTH,
      hideable: false,
      // A small disclosure button, always visible (like the "⋯" of the other administration
      // tables, round 4 review), named by what it does.
      render: (row) => (
        <button
          type="button"
          className="control-button control-button--dense control-button--icon admin-disclosure"
          aria-expanded={opened === row.id}
          aria-label={opened === row.id ? t('admin:audit.hide') : t('admin:audit.showLabel')}
          onClick={() => {
            setOpened(opened === row.id ? null : row.id);
          }}
          data-testid="admin-audit-open"
        >
          <NavIcon name="chevron-right" />
        </button>
      ),
    },
  ];

  // Action and target type pick from closed lists; a URL value outside them stays choosable.
  const withCurrent = (codes: readonly string[], current: string): readonly string[] =>
    current === '' || codes.includes(current) ? codes : [current, ...codes];
  const actionOptions: SelectOption<string>[] = [
    { value: '', label: t('admin:audit.filter.anyAction'), search: '' },
    ...withCurrent(AUDIT_ACTION_CODES, shownDraft.action).map((code) => {
      const label = auditActionLabel(t, code);
      return {
        value: code,
        label: label ?? <SafeText value={code} mono />,
        search: `${(label ?? '').toLowerCase()} ${code.toLowerCase()}`,
        'data-testid': `admin-audit-action-option-${code}`,
      };
    }),
  ];
  const targetTypeOptions: SelectOption<string>[] = [
    { value: '', label: t('admin:audit.filter.anyTargetType'), search: '' },
    ...withCurrent(AUDIT_TARGET_TYPES, shownDraft.target_type).map((type) => ({
      value: type,
      label: (AUDIT_TARGET_TYPES as readonly string[]).includes(type) ? (
        auditTargetTypeLabel(t, type)
      ) : (
        <SafeText value={type} mono />
      ),
      search: `${auditTargetTypeLabel(t, type).toLowerCase()} ${type}`,
      'data-testid': `admin-audit-target-type-option-${type}`,
    })),
  ];

  let screenState: ScreenState;
  if (query.isPending) {
    screenState = 'loading';
  } else if (query.isError) {
    screenState = 'error';
  } else if (rows.length === 0) {
    screenState = 'empty';
  } else {
    screenState = 'ready';
  }
  const filtered = FILTER_FIELDS.some((field) => state[field] !== undefined);
  const csvRetry =
    isApiError(csvError) && csvError.status === 429 ? (csvError.retryAfterSeconds ?? null) : null;

  return (
    <section
      className="admin-page"
      aria-labelledby="admin-audit-title"
      aria-busy={screenState === 'loading' || undefined}
      data-testid="admin-audit"
      data-state={screenState}
    >
      <PageHeader
        titleId="admin-audit-title"
        title={t('admin:audit.title')}
        description={t('admin:audit.description')}
      />
      {csvError === null ? null : csvRetry !== null ||
        (isApiError(csvError) && csvError.status === 429) ? (
        <Notice tone="error" live="assertive" data-testid="admin-audit-export-error">
          {csvRetry === null
            ? t('admin:audit.exportRateLimited')
            : t('admin:audit.exportRetry', { seconds: csvRetry })}
        </Notice>
      ) : (
        <ErrorState compact error={errorInfo(csvError)} data-testid="admin-audit-export-error" />
      )}
      <Card
        className="admin-table-card"
        flush
        aria-label={t('admin:audit.title')}
        toolbar={
          <div className="admin-filters" role="group" aria-label={t('admin:audit.filters')}>
            {FILTER_FIELDS.map((field) =>
              field === 'action' || field === 'target_type' ? (
                <span key={field} data-filter={field} data-value={shownDraft[field]}>
                  <Select<string>
                    ariaLabel={
                      field === 'action'
                        ? t('admin:audit.filter.action')
                        : t('admin:audit.filter.targetType')
                    }
                    value={shownDraft[field]}
                    options={field === 'action' ? actionOptions : targetTypeOptions}
                    searchable
                    width={field === 'action' ? 'lg' : 'md'}
                    onChange={(next) => {
                      setDraft({ ...shownDraft, [field]: next });
                    }}
                    data-testid={`admin-audit-filter-${field}`}
                  />
                </span>
              ) : (
                <input
                  key={field}
                  className="admin-input"
                  type="text"
                  maxLength={256}
                  placeholder={
                    field === 'actor'
                      ? t('admin:audit.filter.actor')
                      : t('admin:audit.filter.targetId')
                  }
                  aria-label={
                    field === 'actor'
                      ? t('admin:audit.filter.actor')
                      : t('admin:audit.filter.targetId')
                  }
                  value={shownDraft[field]}
                  onChange={(event) => {
                    setDraft({ ...shownDraft, [field]: event.target.value });
                  }}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter') {
                      event.preventDefault();
                      applyFilters();
                    }
                  }}
                  data-testid={`admin-audit-filter-${field}`}
                />
              ),
            )}
            <button
              type="button"
              className="control-button"
              onClick={applyFilters}
              data-testid="admin-audit-apply"
            >
              {t('admin:audit.apply')}
            </button>
            {filtered ? (
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setDraft(null);
                  set({
                    actor: undefined,
                    action: undefined,
                    target_type: undefined,
                    target_id: undefined,
                  });
                }}
                data-testid="admin-audit-clear"
              >
                {t('admin:audit.clear')}
              </button>
            ) : null}
            <span className="admin-filters__end">
              <span ref={setTableTools} className="admin-table-tools" />
              <button
                type="button"
                className="control-button"
                disabled={csvBusy}
                onClick={() => {
                  void runExport();
                }}
                data-testid="admin-audit-export"
              >
                {csvBusy ? t('admin:audit.exporting') : t('admin:audit.export')}
              </button>
            </span>
          </div>
        }
      >
        {screenState === 'error' ? (
          <div className="admin-table-card__state">
            <ErrorState
              error={errorInfo(query.error)}
              onRetry={() => {
                void query.refetch();
              }}
              data-testid="admin-audit-error"
            />
          </div>
        ) : (
          <DataTable
            tableId="admin-audit"
            caption={t('admin:audit.caption')}
            columns={columns}
            rows={rows}
            rowKey={(row) => row.id}
            dataComplete={!query.hasNextPage}
            toolbarTarget={tableTools}
            // As tall as the window allows (it stopped at 560px with empty space under it).
            maxHeight={auditHeight}
            density="dense"
            loading={screenState === 'loading'}
            empty={{
              title: t('admin:audit.emptyTitle'),
              description: filtered
                ? t('admin:audit.emptyFiltered')
                : t('admin:audit.emptyDescription'),
            }}
            rowAttributes={(row) => ({
              'data-action': row.action,
              'data-result': row.result,
            })}
          />
        )}
      </Card>
      {query.hasNextPage ? (
        <div className="admin-actions">
          <button
            type="button"
            className="control-button"
            disabled={query.isFetchingNextPage}
            onClick={() => {
              void query.fetchNextPage();
            }}
            data-testid="admin-audit-more"
          >
            {t('admin:audit.more')}
          </button>
        </div>
      ) : null}
      {openedRecord === null ? null : (
        <section
          className="admin-panel"
          aria-labelledby="admin-audit-detail-title"
          data-testid="admin-audit-detail"
          data-record-id={openedRecord.id}
        >
          <h2 id="admin-audit-detail-title" className="admin-panel__title">
            {t('admin:audit.detailTitle')}
          </h2>
          {openedRecord.reason === null ? null : (
            <p>
              <span className="admin-muted">{t('admin:audit.reason')} </span>
              <SafeText value={openedRecord.reason} maxLines={4} />
            </p>
          )}
          <CodeBlock
            value={jsonText(openedRecord.before)}
            language="text"
            label={t('admin:audit.before')}
            data-testid="admin-audit-before"
          />
          <CodeBlock
            value={jsonText(openedRecord.after)}
            language="text"
            label={t('admin:audit.after')}
            data-testid="admin-audit-after"
          />
        </section>
      )}
    </section>
  );
}
