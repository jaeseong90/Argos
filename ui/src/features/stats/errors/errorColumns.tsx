// SPDX-License-Identifier: Apache-2.0
//
// Columns and filter fields of the error groups list (docs/15 §9.7, 05 §2.5-1/-5, docs/14 §4.8
// ErrorGroup), laid out as an issue list (round 3 review P3 3): the exception class (simple name
// first, package muted after it) with the "new" badge (first seen ever inside the range) and the
// "regressed" badge, the count with its change against the previous range (relative, the WO-36
// `compare_prev` of the error list; muted on few occurrences), the last and first occurrence as
// relative times (the exact time in the tooltip), the affected services (the first one and "+N",
// all of them in the tooltip), the issue status as a chip that opens its actions for operators
// and administrators, and the masked message pattern; the top frame and the versions are in the
// Columns menu (collected text: SafeText only). Value include/exclude: `f.error_class=<class>`
// (client side). URL filters `f.error_group`, `f.service` and `f.version` (the XLog vocabulary)
// also narrow the received rows.
import type { TFunction } from 'i18next';

import { isSortField, type ErrorGroup } from '../../../api/stats';
import type { DataTableColumn } from '../../../components/DataTable';
import { Hint } from '../../../components/Hint';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { countSample } from '../common/cells';
import { numberColumn } from '../common/columns';
import type { FilterAccessors } from '../common/model';
import { renderClassName } from '../common/names';

import { IssueStatusMenu } from './issue/IssueStatus';

/** Row key of the error list: the group key (the WO-36 data-testid contract). */
export function errorRowKey(row: ErrorGroup): string {
  return row.group_id;
}

/** Filter fields of the error list (all applied to the received rows). */
export const ERROR_ACCESSORS: FilterAccessors<ErrorGroup> = {
  error_class: { key: (row) => row.error_class, text: (row) => row.error_class },
  error_group: { key: (row) => row.group_id },
  message_pattern: { text: (row) => row.message_pattern },
  top_frame: { text: (row) => row.top_frame },
  service: {
    keys: (row) => row.services.map((service) => service.id),
    text: (row) => row.services.map((service) => service.name ?? '').join('\n'),
  },
  version: {
    keys: (row) => row.versions.map((version) => version.version_id),
    text: (row) => row.versions.map((version) => version.version ?? '').join('\n'),
  },
  count: { number: (row) => row.count },
};

/** "New" mark of a group first seen inside the range (`is_new`). */
export function NewBadge({ label, title }: { readonly label: string; readonly title: string }) {
  return (
    <span className="issue-badge issue-badge--new" title={title} data-testid="stats-new-badge">
      {label}
    </span>
  );
}

/** The "new" and "regressed" badges after the class name of a row. */
export function IssueBadges({
  row,
  t,
}: {
  readonly row: ErrorGroup;
  readonly t: TFunction<['common', 'stats']>;
}) {
  if (!row.is_new && !row.regressed) {
    return null;
  }
  return (
    <>
      {row.is_new ? (
        <NewBadge label={t('stats:errors.newBadge')} title={t('stats:errors.newTooltip')} />
      ) : null}
      {row.regressed ? (
        <span
          className="issue-badge issue-badge--regressed"
          title={t('stats:errors.regressedTooltip')}
          data-testid="stats-regressed-badge"
        >
          {t('stats:errors.issue.status.regressed')}
        </span>
      ) : null}
    </>
  );
}

/**
 * A time of the list as a relative time ("5 min ago") with the exact time in its tooltip and the
 * raw ISO value (`data-value`).
 */
function SeenCell({ iso, muted = false }: { readonly iso: string; readonly muted?: boolean }) {
  const format = useFormat();
  const ms = Date.parse(iso);
  if (!Number.isFinite(ms)) {
    return (
      <time className="stats-value" dateTime={iso} data-testid="stats-time" data-value={iso}>
        {iso}
      </time>
    );
  }
  return (
    <Hint title={format.dateTime(ms)}>
      <time
        className={`stats-value issue-seen${muted ? ' issue-seen--old' : ''}`}
        dateTime={iso}
        data-testid="stats-time"
        data-value={iso}
      >
        {format.relative(ms)}
      </time>
    </Hint>
  );
}

/** The affected services of a group: the first one and "+N", all of them in the tooltip. */
function ServicesCell({
  row,
  t,
}: {
  readonly row: ErrorGroup;
  readonly t: TFunction<['common', 'stats']>;
}) {
  const [first, ...rest] = row.services;
  if (first === undefined) {
    return <SafeText value={null} />;
  }
  const list = (
    <ul className="stats-inline-list stats-inline-list--column" data-testid="stats-error-services">
      {row.services.map((service) => (
        <li key={service.id} data-service-id={service.id}>
          <SafeText value={service.name} mono />
        </li>
      ))}
    </ul>
  );
  return (
    <Hint title={rest.length === 0 ? undefined : list}>
      <span className="issue-services" data-count={row.services.length}>
        <SafeText value={first.name} mono />
        {rest.length === 0 ? null : (
          <span className="issue-services__more">
            {t('stats:errors.moreServices', { count: rest.length })}
          </span>
        )}
      </span>
    </Hint>
  );
}

export interface ErrorColumnsOptions {
  /** Detail link of a row. */
  readonly href: (row: ErrorGroup) => string;
  readonly onNavigate: (path: string) => void;
  /** Show the change of the count (the response carries `delta`). */
  readonly showDelta: boolean;
  /** The application (the status actions write to it). */
  readonly appId: number;
  /** The sort field of the list (kept for the callers; every time column is shown). */
  readonly sortField?: string;
}

/** Width of the relative time columns (last and first seen). */
const SEEN_WIDTH = 128;

/** The columns of the error groups list. */
export function errorColumns(
  t: TFunction<['common', 'stats']>,
  { href, onNavigate, showDelta, appId }: ErrorColumnsOptions,
): DataTableColumn<ErrorGroup>[] {
  const sortable = (field: string): boolean => isSortField('errors', field);
  // Order (an issue list): what failed, how often, how lately and since when, where, its state,
  // its message.
  return [
    {
      id: 'error_class',
      header: t('stats:columns.error_class'),
      value: (row) => row.error_class,
      mono: true,
      filterable: true,
      filterField: 'error_class',
      filterValue: (row) => row.error_class,
      filter: { type: 'text' },
      sortable: false,
      hideable: false,
      // The name that tells groups apart takes the width: the simple class name first, its
      // package after it, muted (round 3 review P1 2). 256 + the other default columns fit the
      // 1366 px card (design round 5, audit X-09: 28 px too wide, the last column scrolled away).
      width: 256,
      grow: 2,
      render: (row) =>
        renderClassName(row.error_class, {
          link: (name) => (
            <SafeLink href={href(row)} onNavigate={onNavigate}>
              {name}
            </SafeLink>
          ),
          after: <IssueBadges row={row} t={t} />,
        }),
    },
    numberColumn({
      id: 'count',
      header: t('stats:columns.countOccurrences'),
      unit: 'count',
      value: (row) => row.count,
      sortable: sortable('count'),
      ...(showDelta
        ? {
            delta: {
              value: (row: ErrorGroup) => row.delta?.count,
              mode: 'relative' as const,
              goodWhen: 'down' as const,
              sample: (row: ErrorGroup) => countSample(row.count, row.delta?.count),
            },
          }
        : {}),
    }),
    {
      id: 'last_seen',
      header: t('stats:columns.last_seen'),
      value: (row) => row.last_seen,
      sortable: sortable('last_seen'),
      kind: 'datetime',
      // Relative ("15 minutes ago", the exact time is the tooltip): no time zone in the header.
      timeZone: false,
      // "15 minutes ago" uncut in English at 1366 and 1920 (round 4 review).
      width: SEEN_WIDTH,
      render: (row) => <SeenCell iso={row.last_seen} />,
    },
    {
      id: 'first_seen',
      header: t('stats:columns.first_seen'),
      value: (row) => row.first_seen,
      sortable: sortable('first_seen'),
      kind: 'datetime',
      timeZone: false,
      width: SEEN_WIDTH,
      render: (row) => <SeenCell iso={row.first_seen} muted />,
    },
    {
      id: 'services',
      header: t('stats:columns.affectedServices'),
      value: (row) => row.services.map((service) => service.name ?? service.id).join(', '),
      sortable: false,
      width: 160,
      render: (row) => <ServicesCell row={row} t={t} />,
    },
    {
      id: 'issue_status',
      header: t('stats:errors.issue.column'),
      value: (row) => (row.regressed ? 'regressed' : row.status),
      sortable: false,
      width: 128,
      render: (row) => (
        <IssueStatusMenu
          appId={appId}
          groupId={row.group_id}
          state={{ status: row.status, regressed: row.regressed }}
          label={t('stats:errors.issue.statusOf', {
            status: t(`stats:errors.issue.status.${row.regressed ? 'regressed' : row.status}`),
          })}
        />
      ),
    },
    {
      id: 'message_pattern',
      header: t('stats:columns.message_pattern'),
      value: (row) => row.message_pattern,
      mono: true,
      // One line: DataTable rows have a fixed height; the full text is in the title.
      maxLines: 1,
      filter: { type: 'text' },
      sortable: false,
      width: 160,
      grow: 1,
    },
    {
      id: 'top_frame',
      header: t('stats:columns.top_frame'),
      value: (row) => row.top_frame,
      mono: true,
      filter: { type: 'text' },
      sortable: false,
      width: 240,
      // Often empty (no application frame): shown from the Columns menu.
      defaultHidden: true,
    },
    {
      id: 'versions',
      header: t('stats:columns.versions'),
      value: (row) =>
        row.versions.map((version) => version.version ?? version.version_id).join(', '),
      sortable: false,
      width: 160,
      defaultHidden: true,
      render: (row) => (
        <ul className="stats-inline-list" data-testid="stats-error-versions">
          {row.versions.map((version) => (
            <li key={version.version_id} data-version-id={version.version_id}>
              <SafeText value={version.version} mono />
            </li>
          ))}
        </ul>
      ),
    },
  ];
}
