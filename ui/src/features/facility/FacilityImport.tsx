// SPDX-License-Identifier: Apache-2.0
//
// The CSV import of rack positions (docs/25 §3.5, ADR-0011 C-322): a file or pasted text, "Check"
// sends it as a dry run and shows what each row would do (create, update or the reason it is
// refused), "Apply" imports it and shows the counts (rows that still fail are skipped by the
// server and listed). The text stays in component state; the reasons are catalog messages and the
// rows are line numbers, so nothing collected is rendered here.
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { Dialog } from '../custom-dashboards/Dialog';

import '../custom-dashboards/customDashboards.css';
import './facility.css';

/** The mark of a refused row (with its words, never colour alone). */
const ERROR_GLYPH = '✕';

/** Most bytes of a CSV file (the server's request limit). */
export const IMPORT_MAX_BYTES = 1_048_576;

export interface ImportRow {
  readonly line: number;
  readonly action: 'create' | 'update' | 'error';
  readonly reason: string | null;
}

export interface ImportResult {
  readonly dryRun: boolean;
  readonly rows: number;
  readonly created: number;
  readonly updated: number;
  readonly failed: number;
  readonly sitesCreated: number;
  readonly roomsCreated: number;
  readonly racksCreated: number;
  readonly results: readonly ImportRow[];
}

const REASON_KEYS = [
  'entity_not_found',
  'entity_ambiguous',
  'overlap',
  'outside_rack',
  'invalid_u_start',
  'invalid_u_size',
  'invalid_face',
  'invalid_kind',
  'invalid_label',
  'label_required',
  'invalid_name',
  'room_full',
  'duplicate_row',
  'limit_exceeded',
  'hidden_item',
  'extra_columns',
] as const;

type ReasonKey = (typeof REASON_KEYS)[number] | 'unknown';

/** The catalog key of a refusal reason (unknown reasons: "Refused."). */
export function reasonKey(reason: string | null): ReasonKey {
  return reason !== null && (REASON_KEYS as readonly string[]).includes(reason)
    ? (reason as ReasonKey)
    : 'unknown';
}

export interface FacilityImportProps {
  readonly open: boolean;
  readonly onClose: () => void;
  /** The import call (`dryRun`: check only). Rejects when the request fails. */
  readonly onImport: (csv: string, dryRun: boolean) => Promise<ImportResult>;
}

export function FacilityImport({ open, onClose, onImport }: FacilityImportProps) {
  if (!open) return null;
  return <ImportBody onClose={onClose} onImport={onImport} />;
}

function ImportBody({ onClose, onImport }: Omit<FacilityImportProps, 'open'>) {
  const { t } = useTranslation(['common', 'topology']);
  const ids = useId();
  const [csv, setCsv] = useState('');
  const [checked, setChecked] = useState<ImportResult | null>(null);
  const [applied, setApplied] = useState<ImportResult | null>(null);
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState<'tooLarge' | 'failed' | null>(null);
  const [onlyErrors, setOnlyErrors] = useState(false);

  const run = async (dryRun: boolean) => {
    if (new TextEncoder().encode(csv).length > IMPORT_MAX_BYTES) {
      setProblem('tooLarge');
      return;
    }
    setBusy(true);
    setProblem(null);
    try {
      const result = await onImport(csv, dryRun);
      if (dryRun) {
        setChecked(result);
        setApplied(null);
      } else {
        setApplied(result);
        setChecked(null);
      }
    } catch {
      setProblem('failed');
    } finally {
      setBusy(false);
    }
  };

  const shown = applied ?? checked;
  const rows =
    shown === null ? [] : shown.results.filter((r) => !onlyErrors || r.action === 'error');

  return (
    <Dialog
      open
      title={t('topology:facility.import.title')}
      onClose={onClose}
      data-testid="facility-import"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose} disabled={busy}>
            {t('topology:facility.import.cancel')}
          </button>
          <button
            type="button"
            className="control-button"
            onClick={() => {
              void run(true);
            }}
            disabled={busy || csv.trim() === ''}
            data-testid="facility-import-check"
          >
            {t('topology:facility.import.check')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={() => {
              void run(false);
            }}
            disabled={busy || checked === null || checked.created + checked.updated === 0}
            data-testid="facility-import-apply"
          >
            {t('topology:facility.import.apply')}
          </button>
        </>
      }
    >
      <p className="ndm-muted">{t('topology:facility.import.description')}</p>
      <div className="cdash-field">
        <label className="cdash-field__label" htmlFor={`${ids}-file`}>
          {t('topology:facility.import.file')}
        </label>
        <input
          id={`${ids}-file`}
          type="file"
          accept=".csv,text/csv"
          onChange={(event) => {
            const file = event.target.files?.[0];
            if (file === undefined) return;
            if (file.size > IMPORT_MAX_BYTES) {
              setProblem('tooLarge');
              return;
            }
            void file.text().then((text) => {
              setCsv(text);
              setChecked(null);
              setApplied(null);
              setProblem(null);
            });
          }}
          data-testid="facility-import-file"
        />
      </div>
      <div className="cdash-field">
        <label className="cdash-field__label" htmlFor={`${ids}-csv`}>
          {t('topology:facility.import.paste')}
        </label>
        <textarea
          id={`${ids}-csv`}
          className="ndm-input facility-import__text"
          rows={6}
          spellCheck={false}
          value={csv}
          onChange={(event) => {
            setCsv(event.target.value);
            setChecked(null);
            setApplied(null);
            setProblem(null);
          }}
          data-testid="facility-import-csv"
        />
      </div>
      {problem === null ? null : (
        <p className="cdash-field__error" role="alert" data-testid="facility-import-problem">
          {problem === 'tooLarge'
            ? t('topology:facility.import.tooLarge')
            : t('topology:facility.import.failed')}
        </p>
      )}
      {shown === null ? null : (
        <div className="facility-import__result" data-testid="facility-import-result">
          <p role="status" data-testid="facility-import-summary">
            {applied === null
              ? t('topology:facility.import.summary', {
                  rows: shown.rows,
                  created: shown.created,
                  updated: shown.updated,
                  failed: shown.failed,
                })
              : t('topology:facility.import.applied', {
                  created: shown.created,
                  updated: shown.updated,
                  failed: shown.failed,
                  sites: shown.sitesCreated,
                  rooms: shown.roomsCreated,
                  racks: shown.racksCreated,
                })}
          </p>
          {shown.failed > 0 ? (
            <label className="topo-toolbar__check">
              <input
                type="checkbox"
                checked={onlyErrors}
                onChange={(event) => {
                  setOnlyErrors(event.target.checked);
                }}
              />{' '}
              {t('topology:facility.import.onlyErrors')}
            </label>
          ) : null}
          <div className="facility-import__table">
            <table className="data-table">
              <thead>
                <tr>
                  <th scope="col">{t('topology:facility.import.line')}</th>
                  <th scope="col">{t('topology:facility.import.action')}</th>
                  <th scope="col">{t('topology:facility.import.reason')}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((row) => (
                  <tr key={row.line} data-testid="facility-import-row" data-action={row.action}>
                    <td className="ndm-num">{row.line}</td>
                    <td>
                      {row.action === 'error' ? (
                        <span aria-hidden="true">{ERROR_GLYPH} </span>
                      ) : null}
                      {t(`topology:facility.import.actions.${row.action}`)}
                    </td>
                    <td>
                      {row.action === 'error'
                        ? t(`topology:facility.import.reasons.${reasonKey(row.reason)}`)
                        : null}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}
    </Dialog>
  );
}
