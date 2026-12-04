// SPDX-License-Identifier: Apache-2.0
//
// Two thread dumps of one instance side by side (docs/15 §9.8 "두 덤프 비교", ADR-0010 C-266): the
// user picks two readable dumps of the recent list, the browser loads both results (the same
// cached, audited reads as the viewer) and shows, in time order, the change of the thread count per
// state, the threads that kept an identical stack (possibly stuck; BLOCKED, RUNNABLE and the same
// transaction are emphasised, idle waiting threads are only counted), the threads that changed
// state, the threads that appeared and disappeared, and how the locks threads wait for changed.
// Nothing goes to the server beyond the two result reads (dumpDiff.ts computes it all).
//
// Every collected string (thread names, states, frames, locks) goes through SafeText or CodeBlock
// (SEC-60, SEC-61).
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { requesterName, useCommandResult, type CommandView } from '../../../api/commands';
import { errorInfo } from '../../../api/errors';
import { CodeBlock } from '../../../components/CodeBlock';
import { DeltaValue } from '../../../components/DeltaValue';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';

import {
  diffDumps,
  DIFF_LIST_MAX,
  type DumpDiff,
  type LockChange,
  type SameStackThread,
} from './dumpDiff';
import type { DumpThread } from './dumpModel';
import { transactionHref } from './links';

import './dumps.css';

export interface DumpCompareProps {
  readonly appId: number;
  /** Readable done dumps of the instance, newest first (at least two to compare). */
  readonly dumps: readonly CommandView[];
  /** The dump selected in the list: the later side by default. */
  readonly selected: string | null;
}

/** The time of a dump (when it finished, else when it was requested). */
export function dumpTime(view: CommandView): string {
  return view.finished_at ?? view.requested_at;
}

/** The default pair: the selected dump (else the newest) and the readable dump just before it. */
export function defaultPair(
  dumps: readonly CommandView[],
  selected: string | null,
): { earlier: string; later: string } | null {
  if (dumps.length < 2) {
    return null;
  }
  const index = Math.max(
    0,
    dumps.findIndex((view) => view.command_id === selected),
  );
  const later = dumps[index];
  const earlier = dumps[index + 1] ?? dumps[index - 1];
  if (later === undefined || earlier === undefined) {
    return null;
  }
  return { earlier: earlier.command_id, later: later.command_id };
}

export function DumpCompare({ appId, dumps, selected }: DumpCompareProps) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const firstId = useId();
  const secondId = useId();
  const initial = useMemo(() => defaultPair(dumps, selected), [dumps, selected]);
  const [pair, setPair] = useState(initial);
  const chosen = pair ?? initial;

  if (chosen === null) {
    return (
      <p className="cmd-notice" data-testid="dump-compare-need-two">
        {t('commands:diff.needTwo')}
      </p>
    );
  }

  const byId = new Map(dumps.map((view) => [view.command_id, view]));
  const a = byId.get(chosen.earlier);
  const b = byId.get(chosen.later);
  // Time order decides which side is "before", whatever order the selects were set in.
  const swap =
    a !== undefined && b !== undefined && Date.parse(dumpTime(a)) > Date.parse(dumpTime(b));
  const earlier = swap ? b : a;
  const later = swap ? a : b;

  // The requester is a user name (collected text): a SafeText node, never a plain string label
  // (Ant Design copies a string label into a title attribute).
  const options = (side: 'first' | 'second') =>
    dumps.map((view) => {
      const ms = Date.parse(dumpTime(view));
      const name = requesterName(view);
      const at = Number.isNaN(ms) ? dumpTime(view) : format.dateTime(ms);
      return {
        value: view.command_id,
        label:
          name === null ? (
            at
          ) : (
            <span className="dump-compare__option">
              {at} · <SafeText value={name} showTitle={false} />
            </span>
          ),
        'data-testid': `dump-compare-${side}-${view.command_id}`,
      };
    });

  return (
    <section className="dump-compare" data-testid="dump-compare" aria-labelledby={`${firstId}-h`}>
      <h3 id={`${firstId}-h`} className="dump-panel__title">
        {t('commands:diff.title')}
      </h3>
      <div className="dump-compare__pick">
        <label htmlFor={firstId}>{t('commands:diff.first')}</label>
        <Select<string>
          id={firstId}
          ariaLabel={t('commands:diff.first')}
          value={chosen.earlier}
          options={options('first')}
          onChange={(value) => {
            setPair({ earlier: value, later: chosen.later });
          }}
          width="lg"
          data-testid="dump-compare-first"
        />
        <label htmlFor={secondId}>{t('commands:diff.second')}</label>
        <Select<string>
          id={secondId}
          ariaLabel={t('commands:diff.second')}
          value={chosen.later}
          options={options('second')}
          onChange={(value) => {
            setPair({ earlier: chosen.earlier, later: value });
          }}
          width="lg"
          data-testid="dump-compare-second"
        />
      </div>
      {earlier === undefined || later === undefined ? null : earlier.command_id ===
        later.command_id ? (
        <Notice tone="info" data-testid="dump-compare-same">
          {t('commands:diff.same')}
        </Notice>
      ) : (
        <ComparedDumps appId={appId} earlier={earlier} later={later} />
      )}
    </section>
  );
}

function ComparedDumps({
  appId,
  earlier,
  later,
}: {
  readonly appId: number;
  readonly earlier: CommandView;
  readonly later: CommandView;
}) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const first = useCommandResult(earlier.command_id, 'json');
  const second = useCommandResult(later.command_id, 'json');
  const diff = useMemo(
    () =>
      first.data === undefined || second.data === undefined
        ? null
        : diffDumps(first.data, second.data),
    [first.data, second.data],
  );
  if (first.isError || second.isError) {
    const failed = first.isError ? first : second;
    return (
      <ErrorState
        compact
        error={errorInfo(failed.error)}
        onRetry={() => {
          void failed.refetch();
        }}
        data-testid="dump-compare-error"
      />
    );
  }
  if (diff === null) {
    return <LoadingState variant="block" slowHint="wait" data-testid="dump-compare-loading" />;
  }
  const fromMs = Date.parse(dumpTime(earlier));
  const toMs = Date.parse(dumpTime(later));
  const gapSeconds =
    Number.isNaN(fromMs) || Number.isNaN(toMs) ? null : Math.round((toMs - fromMs) / 1000);
  return (
    <div
      className="dump-compare__body"
      data-testid="dump-compare-result"
      data-earlier={earlier.command_id}
      data-later={later.command_id}
      data-suspects={diff.suspects.length}
      data-appeared={diff.appeared.length}
      data-disappeared={diff.disappeared.length}
    >
      <p className="cmd-muted" data-testid="dump-compare-span">
        {t('commands:diff.span', {
          from: Number.isNaN(fromMs) ? dumpTime(earlier) : format.dateTime(fromMs),
          to: Number.isNaN(toMs) ? dumpTime(later) : format.dateTime(toMs),
        })}
        {gapSeconds === null ? null : (
          <> {t('commands:diff.gap', { seconds: format.number(gapSeconds) })}</>
        )}
      </p>
      {diff.truncated ? (
        <p className="cmd-notice" data-testid="dump-compare-truncated">
          {t('commands:diff.truncated')}
        </p>
      ) : null}
      <StateTable diff={diff} />
      <SuspectPanel appId={appId} diff={diff} />
      <LockChanges diff={diff} />
      <ThreadList
        testId="dump-compare-moved"
        title={t('commands:diff.moved', { count: diff.moved.length })}
        threads={diff.moved.map((m) => m.after)}
        from={new Map(diff.moved.map((m) => [m.after.key, m.before]))}
      />
      <ThreadList
        testId="dump-compare-appeared"
        title={t('commands:diff.appeared', { count: diff.appeared.length })}
        threads={diff.appeared}
      />
      <ThreadList
        testId="dump-compare-disappeared"
        title={t('commands:diff.disappeared', { count: diff.disappeared.length })}
        threads={diff.disappeared}
      />
    </div>
  );
}

function StateTable({ diff }: { readonly diff: DumpDiff }) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const headingId = useId();
  return (
    <section className="dump-panel" aria-labelledby={headingId} data-testid="dump-compare-states">
      <h4 id={headingId} className="dump-panel__title">
        {t('commands:diff.byState')}
      </h4>
      <table className="cmd-kv dump-compare__table">
        <thead>
          <tr>
            <th scope="col">{t('commands:diff.state')}</th>
            <th scope="col" className="dump-compare__num">
              {t('commands:diff.before')}
            </th>
            <th scope="col" className="dump-compare__num">
              {t('commands:diff.after')}
            </th>
            <th scope="col" className="dump-compare__num">
              {t('commands:diff.change')}
            </th>
          </tr>
        </thead>
        <tbody>
          {diff.states.map((row) => (
            <tr
              key={row.group}
              data-testid={`dump-compare-state-${row.group}`}
              data-before={row.before}
              data-after={row.after}
              data-change={row.change}
            >
              <th scope="row">
                <span className={`dump-state dump-state--${row.group}`}>
                  {t(`commands:viewer.state.${row.group}`)}
                </span>
              </th>
              <td className="dump-compare__num">{format.number(row.before)}</td>
              <td className="dump-compare__num">{format.number(row.after)}</td>
              <td className="dump-compare__num">
                <DeltaValue
                  value={row.change}
                  mode="absolute"
                  unit="count"
                  goodWhen={row.group === 'BLOCKED' ? 'down' : 'neutral'}
                  data-testid={`dump-compare-change-${row.group}`}
                />
              </td>
            </tr>
          ))}
          <tr data-testid="dump-compare-state-total" data-change={diff.totalChange}>
            <th scope="row">{t('commands:diff.total')}</th>
            <td className="dump-compare__num">{format.number(diff.before.total)}</td>
            <td className="dump-compare__num">{format.number(diff.after.total)}</td>
            <td className="dump-compare__num">
              <DeltaValue
                value={diff.totalChange}
                mode="absolute"
                unit="count"
                goodWhen="neutral"
              />
            </td>
          </tr>
        </tbody>
      </table>
      {diff.before.deadlocks.length > 0 || diff.after.deadlocks.length > 0 ? (
        <p className="cmd-muted" data-testid="dump-compare-deadlocks">
          {t('commands:diff.deadlocks', {
            before: diff.before.deadlocks.length,
            after: diff.after.deadlocks.length,
          })}
        </p>
      ) : null}
    </section>
  );
}

function SuspectPanel({ appId, diff }: { readonly appId: number; readonly diff: DumpDiff }) {
  const { t } = useTranslation(['common', 'commands']);
  const headingId = useId();
  const shown = diff.suspects.slice(0, DIFF_LIST_MAX);
  return (
    <section
      className={`dump-panel${diff.suspects.length > 0 ? ' dump-compare__suspects' : ''}`}
      aria-labelledby={headingId}
      data-testid="dump-compare-suspects"
      data-count={diff.suspects.length}
      data-unchanged={diff.unchanged.length}
    >
      <h4 id={headingId} className="dump-panel__title">
        {diff.suspects.length > 0 ? (
          <span className="dump-compare__pill" data-testid="dump-compare-suspect-pill">
            <span className="dump-compare__dot" aria-hidden="true" />
            {t('commands:diff.suspectPill')}
          </span>
        ) : null}{' '}
        {t('commands:diff.suspects', { count: diff.suspects.length })}
      </h4>
      <p className="cmd-muted">{t('commands:diff.suspectsNote')}</p>
      {shown.map((entry) => (
        <SuspectEntry key={entry.after.key} appId={appId} entry={entry} />
      ))}
      {diff.suspects.length > DIFF_LIST_MAX ? (
        <p className="cmd-muted">
          {t('commands:diff.more', { count: diff.suspects.length - DIFF_LIST_MAX })}
        </p>
      ) : null}
      {diff.unchanged.length > 0 ? (
        <p className="cmd-muted" data-testid="dump-compare-unchanged">
          {t('commands:diff.unchanged', { count: diff.unchanged.length })}
        </p>
      ) : null}
    </section>
  );
}

function SuspectEntry({
  appId,
  entry,
}: {
  readonly appId: number;
  readonly entry: SameStackThread;
}) {
  const { t } = useTranslation(['common', 'commands']);
  const thread = entry.after;
  return (
    <article
      className="dump-stack-entry"
      data-testid="dump-compare-suspect"
      data-thread-key={thread.key}
      data-reason={entry.reason ?? undefined}
    >
      <div className="dump-stack-entry__head">
        <SafeText value={thread.name} mono />
        <span className={`dump-state dump-state--${thread.group}`}>
          {t(`commands:viewer.state.${thread.group}`)}
        </span>
        {entry.reason === null ? null : (
          <span className="cmd-badge cmd-badge--warn">
            {t(`commands:diff.reason.${entry.reason}`)}
          </span>
        )}
        {thread.virtual ? (
          <span className="cmd-badge cmd-badge--info" title={t('commands:viewer.virtualTitle')}>
            {t('commands:viewer.virtual')}
          </span>
        ) : null}
        {thread.txId === null ? null : (
          <Link to={transactionHref(appId, thread.txId)} data-testid="dump-compare-tx-link">
            {t('commands:viewer.openTransactionId', { txId: thread.txId })}
          </Link>
        )}
      </div>
      {thread.waitingOn === null ? null : (
        <p className="dump-stack__lock">
          <span className="cmd-muted">{t('commands:viewer.waitingOn')}</span>{' '}
          <SafeText value={thread.waitingOn} mono />
        </p>
      )}
      <CodeBlock
        value={thread.frames.join('\n')}
        language="stack"
        label={t('commands:viewer.frames', { count: thread.frames.length })}
      />
    </article>
  );
}

function holderText(thread: DumpThread | null, none: string) {
  return thread === null ? (
    <span className="cmd-muted">{none}</span>
  ) : (
    <SafeText value={thread.name} mono />
  );
}

function LockChanges({ diff }: { readonly diff: DumpDiff }) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const headingId = useId();
  const rows: readonly LockChange[] = diff.locks.slice(0, DIFF_LIST_MAX);
  if (diff.locks.length === 0) {
    return null;
  }
  return (
    <section className="dump-panel" aria-labelledby={headingId} data-testid="dump-compare-locks">
      <h4 id={headingId} className="dump-panel__title">
        {t('commands:diff.locks', { count: diff.locks.length })}
      </h4>
      <table className="cmd-kv dump-compare__table">
        <thead>
          <tr>
            <th scope="col">{t('commands:viewer.lock')}</th>
            <th scope="col">{t('commands:diff.holderBefore')}</th>
            <th scope="col">{t('commands:diff.holderAfter')}</th>
            <th scope="col" className="dump-compare__num">
              {t('commands:diff.waiters')}
            </th>
          </tr>
        </thead>
        <tbody>
          {rows.map((row) => (
            <tr
              key={row.lock}
              className={row.persistent ? 'dump-compare__row--warn' : undefined}
              data-testid="dump-compare-lock"
              data-lock={row.lock}
              data-kind={row.kind}
              data-persistent={String(row.persistent)}
            >
              <td>
                <SafeText value={row.label} mono />
                {row.persistent ? (
                  <span className="cmd-badge cmd-badge--warn">{t('commands:diff.lasting')}</span>
                ) : null}
              </td>
              <td>{holderText(row.holderBefore, t('commands:viewer.noHolder'))}</td>
              <td>{holderText(row.holderAfter, t('commands:viewer.noHolder'))}</td>
              <td className="dump-compare__num">
                {format.number(row.waitersBefore)} → {format.number(row.waitersAfter)}{' '}
                <DeltaValue
                  value={row.waitersAfter - row.waitersBefore}
                  mode="absolute"
                  unit="count"
                  goodWhen="down"
                />
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {diff.locks.length > DIFF_LIST_MAX ? (
        <p className="cmd-muted">
          {t('commands:diff.more', { count: diff.locks.length - DIFF_LIST_MAX })}
        </p>
      ) : null}
    </section>
  );
}

function ThreadList({
  testId,
  title,
  threads,
  from,
}: {
  readonly testId: string;
  readonly title: string;
  readonly threads: readonly DumpThread[];
  /** For threads that changed state: the thread in the earlier dump. */
  readonly from?: ReadonlyMap<string, DumpThread>;
}) {
  const { t } = useTranslation(['common', 'commands']);
  const headingId = useId();
  const [open, setOpen] = useState(false);
  const shown = threads.slice(0, DIFF_LIST_MAX);
  return (
    <section
      className="dump-section"
      aria-labelledby={headingId}
      data-testid={testId}
      data-count={threads.length}
    >
      <h4 id={headingId} className="dump-section__title">
        <button
          type="button"
          className="dump-section__toggle"
          aria-expanded={open}
          disabled={threads.length === 0}
          onClick={() => {
            setOpen(!open);
          }}
        >
          {title}
        </button>
      </h4>
      {open ? (
        <ul className="dump-names dump-compare__list">
          {shown.map((thread) => {
            const before = from?.get(thread.key);
            return (
              <li key={thread.key} data-testid={`${testId}-thread`} data-thread-key={thread.key}>
                <SafeText value={thread.name} mono />
                {before === undefined || before.group === thread.group ? null : (
                  <>
                    <span className={`dump-state dump-state--${before.group}`}>
                      {t(`commands:viewer.state.${before.group}`)}
                    </span>
                    <span aria-hidden="true">→</span>
                  </>
                )}
                <span className={`dump-state dump-state--${thread.group}`}>
                  {t(`commands:viewer.state.${thread.group}`)}
                </span>
              </li>
            );
          })}
          {threads.length > DIFF_LIST_MAX ? (
            <li className="cmd-muted">
              {t('commands:diff.more', { count: threads.length - DIFF_LIST_MAX })}
            </li>
          ) : null}
        </ul>
      ) : null}
    </section>
  );
}
