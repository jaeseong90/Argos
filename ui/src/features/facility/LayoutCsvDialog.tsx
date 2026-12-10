// SPDX-License-Identifier: Apache-2.0
//
// The layout CSV dialog of the floor plan editor (docs/26 4.5, ADR-0011 C-328): export the draft
// as CSV (`type,name,x,y,w,h,facing,u_height,kind,label`), and import a file or a pasted table
// (comma- or tab-separated, e.g. copied from a spreadsheet; at most 2,000 rows): "Check rows" reads
// every row against the draft and says what it would do or why it is refused; "Load into layout"
// puts the result into the draft (one undo step), which one Save sends as one batch. Optionally the
// objects the file does not list are removed. Not the item import (`POST /facility/import`).
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { saveFile } from '../../api/exportCsv';
import { SafeText } from '../../components/SafeText';
import { Dialog } from '../custom-dashboards/Dialog';

import type { RoomDraft } from './model/draft';
import {
  exportLayout,
  importLayout,
  LAYOUT_COLUMNS,
  LAYOUT_ROWS_MAX,
  LAYOUT_TEXT_MAX,
  type LayoutImport,
} from './model/layoutCsv';

import '../custom-dashboards/customDashboards.css';
import './facility.css';

export interface LayoutCsvDialogProps {
  readonly open: boolean;
  readonly draft: RoomDraft;
  /** The file name of an export (the room's name is operator text: not used). */
  readonly fileName: string;
  readonly onLoad: (result: LayoutImport) => void;
  readonly onClose: () => void;
}

const REFUSED_GLYPH = '✕';

export function LayoutCsvDialog({ open, draft, fileName, onLoad, onClose }: LayoutCsvDialogProps) {
  const { t } = useTranslation(['common', 'topology']);
  const ids = useId();
  const [text, setText] = useState('');
  const [replace, setReplace] = useState(false);
  const [result, setResult] = useState<LayoutImport | null>(null);
  const [onlyRefused, setOnlyRefused] = useState(false);
  const [tooLarge, setTooLarge] = useState(false);

  const reset = (next: string): void => {
    setText(next);
    setResult(null);
    setTooLarge(false);
  };
  const rows =
    result === null ? [] : result.rows.filter((r) => !onlyRefused || r.action === 'refused');

  return (
    <Dialog
      open={open}
      title={t('topology:facilityEditor.csv.title')}
      onClose={onClose}
      size="wide"
      data-testid="facility-layout-csv"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="facility-layout-csv-cancel"
          >
            {t('topology:facilityEditor.csv.cancel')}
          </button>
          <button
            type="button"
            className="control-button"
            disabled={text.trim() === ''}
            onClick={() => {
              setResult(importLayout(text, draft, { replace }));
            }}
            data-testid="facility-layout-csv-check"
          >
            {t('topology:facilityEditor.csv.check')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={result === null || result.draft === null}
            onClick={() => {
              if (result !== null) onLoad(result);
            }}
            data-testid="facility-layout-csv-load"
          >
            {t('topology:facilityEditor.csv.load')}
          </button>
        </>
      }
    >
      <div className="facility-csv__export">
        <p className="ndm-muted">{t('topology:facilityEditor.csv.exportHelp')}</p>
        <button
          type="button"
          className="control-button"
          onClick={() => {
            saveFile(new Blob([exportLayout(draft)], { type: 'text/csv;charset=utf-8' }), fileName);
          }}
          data-testid="facility-layout-csv-export"
        >
          {t('topology:facilityEditor.csv.export')}
        </button>
      </div>
      <p className="ndm-muted">
        {t('topology:facilityEditor.csv.importHelp', { max: LAYOUT_ROWS_MAX })}{' '}
        <code>{LAYOUT_COLUMNS.join(',')}</code>
      </p>
      <div className="cdash-field">
        <label className="cdash-field__label" htmlFor={`${ids}-file`}>
          {t('topology:facilityEditor.csv.file')}
        </label>
        <input
          id={`${ids}-file`}
          type="file"
          accept=".csv,.tsv,.txt,text/csv,text/tab-separated-values"
          onChange={(event) => {
            const file = event.target.files?.[0];
            if (file === undefined) return;
            if (file.size > LAYOUT_TEXT_MAX) {
              setTooLarge(true);
              return;
            }
            void file.text().then(reset);
          }}
          data-testid="facility-layout-csv-file"
        />
      </div>
      <div className="cdash-field">
        <label className="cdash-field__label" htmlFor={`${ids}-text`}>
          {t('topology:facilityEditor.csv.paste')}
        </label>
        <textarea
          id={`${ids}-text`}
          className="ndm-input facility-import__text"
          rows={6}
          spellCheck={false}
          value={text}
          onChange={(event) => {
            reset(event.target.value);
          }}
          data-testid="facility-layout-csv-text"
        />
      </div>
      <label className="topo-toolbar__check">
        <input
          type="checkbox"
          checked={replace}
          onChange={(event) => {
            setReplace(event.target.checked);
            setResult(null);
          }}
          data-testid="facility-layout-csv-replace"
        />{' '}
        {t('topology:facilityEditor.csv.replace')}
      </label>
      {tooLarge ? (
        <p className="cdash-field__error" role="alert" data-testid="facility-layout-csv-problem">
          {t('topology:facilityEditor.csv.fileProblem.tooLong')}
        </p>
      ) : null}
      {result === null ? null : result.fileProblem !== null ? (
        <p className="cdash-field__error" role="alert" data-testid="facility-layout-csv-problem">
          {t(`topology:facilityEditor.csv.fileProblem.${result.fileProblem}`, {
            max: LAYOUT_ROWS_MAX,
          })}
        </p>
      ) : (
        <div className="facility-import__result" data-testid="facility-layout-csv-result">
          <p role="status" data-testid="facility-layout-csv-summary">
            {t('topology:facilityEditor.csv.summary', result.counts)}
          </p>
          {result.counts.refused > 0 ? (
            <label className="topo-toolbar__check">
              <input
                type="checkbox"
                checked={onlyRefused}
                onChange={(event) => {
                  setOnlyRefused(event.target.checked);
                }}
              />{' '}
              {t('topology:facilityEditor.csv.onlyRefused')}
            </label>
          ) : null}
          <div className="facility-import__table">
            <table className="data-table">
              <thead>
                <tr>
                  <th scope="col">{t('topology:facilityEditor.csv.line')}</th>
                  <th scope="col">{t('topology:facilityEditor.csv.object')}</th>
                  <th scope="col">{t('topology:facilityEditor.csv.action')}</th>
                  <th scope="col">{t('topology:facilityEditor.csv.reasons')}</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((row) => (
                  <tr key={row.line} data-testid="facility-layout-csv-row" data-action={row.action}>
                    <td className="ndm-num">{row.line}</td>
                    <td>
                      <SafeText value={row.title} />
                    </td>
                    <td>
                      {row.action === 'refused' ? (
                        <span aria-hidden="true">{REFUSED_GLYPH} </span>
                      ) : null}
                      {t(`topology:facilityEditor.csv.actions.${row.action}`)}
                    </td>
                    <td>
                      {row.reasons
                        .map((r) => t(`topology:facilityEditor.csv.reason.${r}`))
                        .join(', ')}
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
