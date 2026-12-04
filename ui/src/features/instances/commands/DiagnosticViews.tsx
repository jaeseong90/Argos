// SPDX-License-Identifier: Apache-2.0
//
// Result views of the diagnostic commands (F-A17, ADR-0010 C-279 (5), 05 §2.7-4): the heap
// histogram as a table of the 100 classes with the most heap bytes (rank, class, module, instances,
// bytes, share of the heap), the loaded class list with a filter over the names, and the GC run's
// before/after heap. A result that is not the expected JSON shows as raw text (CodeBlock). Class
// and module names are collected strings: SafeText without a title attribute (docs/16 §9.1).
import { useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../../api/untrusted';
import { CodeBlock } from '../../../components/CodeBlock';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { MISSING_DASH } from '../../../utils/missing';

import {
  filterClassNames,
  parseGcRun,
  parseHeapHistogram,
  parseLoadedClasses,
} from './diagnostics';
import type { ResultText } from './ResultViews';

import './commands.css';

/** Class names drawn at most after filtering (the count says how many matched). */
export const MAX_DRAWN_CLASSES = 1_000;

function Raw({
  raw,
  testId,
}: {
  readonly raw: { readonly text: Untrusted };
  readonly testId: string;
}) {
  const { t } = useTranslation(['common', 'commands']);
  return (
    <div className="cmd-raw" data-testid={testId}>
      <p className="cmd-muted">{t('commands:result.raw')}</p>
      <CodeBlock value={raw.text} language="text" label={t('commands:result.rawLabel')} />
    </div>
  );
}

/** The heap histogram of a result text. */
export function HeapHistogramView({ result }: { readonly result: ResultText }) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const parsed = parseHeapHistogram(result.text);
  if (parsed.kind === 'text') {
    return <Raw raw={parsed} testId="heap-histogram-raw" />;
  }
  const { report } = parsed;
  const total = report.totalBytes;
  return (
    <div className="cmd-report" data-testid="heap-histogram">
      <p className="cmd-muted" data-testid="heap-histogram-totals">
        {t('commands:heapHistogram.totals', {
          classes: report.totalClasses === null ? MISSING_DASH : format.number(report.totalClasses),
          instances:
            report.totalInstances === null ? MISSING_DASH : format.number(report.totalInstances),
          bytes: total === null ? MISSING_DASH : format.bytes(total),
        })}
      </p>
      <p className="cmd-muted">{t('commands:heapHistogram.fullGcNote')}</p>
      {report.rows.length === 0 ? (
        <p className="cmd-muted" data-testid="heap-histogram-empty">
          {t('commands:heapHistogram.empty')}
        </p>
      ) : (
        <table className="cmd-kv cmd-table" data-testid="heap-histogram-table">
          <caption className="cmd-kv__caption">
            {t('commands:heapHistogram.caption', { count: report.rows.length })}
          </caption>
          <thead>
            <tr>
              <th scope="col" className="cmd-num">
                {t('commands:heapHistogram.rank')}
              </th>
              <th scope="col">{t('commands:heapHistogram.class')}</th>
              <th scope="col">{t('commands:heapHistogram.module')}</th>
              <th scope="col" className="cmd-num">
                {t('commands:heapHistogram.instances')}
              </th>
              <th scope="col" className="cmd-num">
                {t('commands:heapHistogram.bytes')}
              </th>
              <th scope="col" className="cmd-num">
                {t('commands:heapHistogram.share')}
              </th>
            </tr>
          </thead>
          <tbody>
            {report.rows.map((row) => (
              <tr key={`${String(row.rank)}#${row.name}`} data-testid="heap-histogram-row">
                <td className="cmd-num">{format.number(row.rank)}</td>
                <th scope="row">
                  <SafeText value={row.name} mono showTitle={false} />
                </th>
                <td>
                  {row.module === null ? (
                    <span className="cmd-muted">{MISSING_DASH}</span>
                  ) : (
                    <SafeText value={row.module} mono showTitle={false} />
                  )}
                </td>
                <td className="cmd-num">{format.number(row.instances)}</td>
                <td className="cmd-num">{format.bytes(row.bytes)}</td>
                <td className="cmd-num">
                  {total === null || total === 0
                    ? MISSING_DASH
                    : `${format.number((row.bytes * 100) / total, 1)}%`}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}

/** The loaded class list of a result text, with a filter over the names. */
export function LoadedClassesView({ result }: { readonly result: ResultText }) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const filterId = useId();
  const [filter, setFilter] = useState('');
  const parsed = useMemo(() => parseLoadedClasses(result.text), [result.text]);
  const matching = useMemo(
    () => filterClassNames(parsed.kind === 'report' ? parsed.report.names : [], filter),
    [parsed, filter],
  );
  if (parsed.kind === 'text') {
    return <Raw raw={parsed} testId="loaded-classes-raw" />;
  }
  const { report } = parsed;
  const drawn = matching.slice(0, MAX_DRAWN_CLASSES);
  return (
    <div className="cmd-report" data-testid="loaded-classes">
      <p className="cmd-muted" data-testid="loaded-classes-totals">
        {report.prefix === null
          ? t('commands:loadedClasses.totals', {
              total: report.total === null ? MISSING_DASH : format.number(report.total),
              listed: format.number(report.names.length),
            })
          : t('commands:loadedClasses.totalsPrefix', {
              total: report.total === null ? MISSING_DASH : format.number(report.total),
              matched: report.matched === null ? MISSING_DASH : format.number(report.matched),
              listed: format.number(report.names.length),
            })}
        {report.prefix === null ? null : (
          <>
            {' '}
            <SafeText value={report.prefix} mono showTitle={false} />
          </>
        )}
      </p>
      {report.truncated ? (
        <p className="cmd-notice" role="note" data-testid="loaded-classes-truncated">
          {t('commands:loadedClasses.truncated', { max: format.number(5_000) })}
        </p>
      ) : null}
      <div className="cmd-field">
        <label htmlFor={filterId}>{t('commands:loadedClasses.filter')}</label>
        <input
          id={filterId}
          className="cmd-input"
          type="search"
          autoComplete="off"
          maxLength={256}
          value={filter}
          onChange={(event) => {
            setFilter(event.target.value);
          }}
          data-testid="loaded-classes-filter"
        />
        <span className="cmd-muted" data-testid="loaded-classes-matching">
          {t('commands:loadedClasses.matching', {
            count: matching.length,
            shown: format.number(drawn.length),
          })}
        </span>
      </div>
      {drawn.length === 0 ? (
        <p className="cmd-muted" data-testid="loaded-classes-empty">
          {t('commands:loadedClasses.empty')}
        </p>
      ) : (
        <ul className="cmd-args cmd-class-list" data-testid="loaded-classes-list">
          {drawn.map((className, index) => (
            <li key={`${className}#${String(index)}`}>
              <SafeText value={className} mono showTitle={false} mark={filter.trim()} />
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

/** The GC run report of a result text. */
export function GcRunView({ result }: { readonly result: ResultText }) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const parsed = parseGcRun(result.text);
  if (parsed.kind === 'text') {
    return <Raw raw={parsed} testId="gc-run-raw" />;
  }
  const { report } = parsed;
  const bytes = (value: number | null): string =>
    value === null ? MISSING_DASH : format.bytes(value);
  return (
    <dl className="cmd-gauges" data-testid="gc-run">
      <div className="cmd-gauges__item" data-key="before">
        <dt>{t('commands:gcRun.before')}</dt>
        <dd>{bytes(report.before)}</dd>
      </div>
      <div className="cmd-gauges__item" data-key="after">
        <dt>{t('commands:gcRun.after')}</dt>
        <dd>{bytes(report.after)}</dd>
      </div>
      <div className="cmd-gauges__item" data-key="freed">
        <dt>{t('commands:gcRun.freed')}</dt>
        <dd>{bytes(report.freed)}</dd>
      </div>
      <div className="cmd-gauges__item" data-key="duration">
        <dt>{t('commands:gcRun.duration')}</dt>
        <dd>{report.durationMs === null ? MISSING_DASH : format.duration(report.durationMs)}</dd>
      </div>
      <div className="cmd-gauges__item" data-key="collections">
        <dt>{t('commands:gcRun.collections')}</dt>
        <dd>{report.collections === null ? MISSING_DASH : format.number(report.collections)}</dd>
      </div>
    </dl>
  );
}
