// SPDX-License-Identifier: Apache-2.0
//
// Dialogs of the facility editors (docs/26 4.2, ADR-0011 C-328): unsaved changes (an in-screen
// dialog, never the browser's confirm: keep editing, save and leave, or leave and discard) and a
// save refused because someone else saved the room meanwhile (409 version_conflict): every object
// either side changed, mine next to the current state field by field (both sides' changes marked
// with a word and a glyph, not colour alone), then "reapply my changes on top" or "discard mine".
// Names, labels and notes are operator text: SafeText only (SEC-131).
import type { ReactElement } from 'react';
import { useTranslation } from 'react-i18next';

import { SafeText } from '../../components/SafeText';
import { Dialog } from '../custom-dashboards/Dialog';

import { conflictFieldText, facingText, numberingText, structureName } from './editorText';
import type { ConflictField, ConflictRow } from './model/conflict';

import '../custom-dashboards/customDashboards.css';
import './facility.css';

export interface LeaveDialogProps {
  readonly open: boolean;
  readonly changes: number;
  readonly saving: boolean;
  readonly onStay: () => void;
  readonly onSave: () => void;
  readonly onDiscard: () => void;
  /** False when the changes cannot be saved as they are (a refused or invalid layout). */
  readonly canSave?: boolean;
}

export function LeaveDialog({
  open,
  changes,
  saving,
  onStay,
  onSave,
  onDiscard,
  canSave = true,
}: LeaveDialogProps) {
  const { t } = useTranslation(['common', 'topology']);
  return (
    <Dialog
      open={open}
      title={t('topology:facilityEditor.leave.title')}
      onClose={onStay}
      size="narrow"
      data-testid="facility-leave"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            onClick={onStay}
            data-testid="facility-leave-stay"
          >
            {t('topology:facilityEditor.leave.stay')}
          </button>
          <button
            type="button"
            className="control-button control-button--danger"
            onClick={onDiscard}
            disabled={saving}
            data-testid="facility-leave-discard"
          >
            {t('topology:facilityEditor.leave.discard')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={onSave}
            disabled={saving || !canSave}
            data-testid="facility-leave-save"
          >
            {t('topology:facilityEditor.leave.save')}
          </button>
        </>
      }
    >
      <p>{t('topology:facilityEditor.leave.text', { count: changes })}</p>
    </Dialog>
  );
}

const CHANGE_GLYPH: Readonly<Record<ConflictRow['mine'], string>> = {
  created: '+',
  updated: '~',
  deleted: '−',
  unchanged: '·',
};

export interface ConflictDialogProps {
  readonly open: boolean;
  readonly rows: readonly ConflictRow[];
  readonly busy: boolean;
  readonly onReapply: () => void;
  readonly onDiscard: () => void;
  readonly onClose: () => void;
}

export function ConflictDialog({
  open,
  rows,
  busy,
  onReapply,
  onDiscard,
  onClose,
}: ConflictDialogProps) {
  const { t } = useTranslation(['common', 'topology']);
  const clashes = rows.filter((r) => r.clash).length;
  // Fixed vocabularies in words; operator text (names, labels, notes) as text.
  // An element (not text), so the stored value never reaches the table as a string.
  const value = (field: ConflictField, v: ConflictRow['fields'][number]['mine']): ReactElement => {
    if (v === null) return <>—</>;
    const word =
      field === 'kind'
        ? structureName(t, String(v))
        : field === 'facing'
          ? facingText(t, String(v))
          : field === 'numbering'
            ? numberingText(t, String(v))
            : null;
    return word === null ? <SafeText value={v} /> : <>{word}</>;
  };
  const change = (c: ConflictRow['mine']) => (
    <span className={`facility-change facility-change--${c}`}>
      <span aria-hidden="true">{CHANGE_GLYPH[c]} </span>
      {t(`topology:facilityEditor.conflict.change.${c}`)}
    </span>
  );
  return (
    <Dialog
      open={open}
      title={t('topology:facilityEditor.conflict.title')}
      onClose={onClose}
      size="wide"
      data-testid="facility-conflict-dialog"
      footer={
        <>
          <button type="button" className="control-button" onClick={onClose} disabled={busy}>
            {t('topology:facilityEditor.conflict.later')}
          </button>
          <button
            type="button"
            className="control-button control-button--danger"
            onClick={onDiscard}
            disabled={busy}
            data-testid="facility-conflict-discard"
          >
            {t('topology:facilityEditor.conflict.discard')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={onReapply}
            disabled={busy}
            data-testid="facility-conflict-reapply"
          >
            {t('topology:facilityEditor.conflict.reapply')}
          </button>
        </>
      }
    >
      <p>{t('topology:facilityEditor.conflict.lead')}</p>
      <p role="status" data-testid="facility-conflict-summary">
        {t('topology:facilityEditor.conflict.summary', { count: rows.length, clashes })}
      </p>
      <div className="facility-import__table">
        <table className="data-table facility-conflict" data-testid="facility-conflict-table">
          <thead>
            <tr>
              <th scope="col">{t('topology:facilityEditor.conflict.object')}</th>
              <th scope="col">{t('topology:facilityEditor.conflict.field')}</th>
              <th scope="col">{t('topology:facilityEditor.conflict.mine')}</th>
              <th scope="col">{t('topology:facilityEditor.conflict.current')}</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((row) => (
              <tr
                key={row.key}
                data-testid="facility-conflict-row"
                data-key={row.key}
                data-clash={row.clash}
                className={row.clash ? 'facility-conflict__clash' : undefined}
              >
                <th scope="row">
                  {row.clash ? (
                    <span className="facility-conflict__flag">
                      <span aria-hidden="true">! </span>
                      {t('topology:facilityEditor.conflict.clash')}{' '}
                    </span>
                  ) : null}
                  <span className="ndm-muted">
                    {t(`topology:facilityEditor.conflict.target.${row.target}`)}
                  </span>{' '}
                  {String(row.name) === '' && row.structure !== null ? (
                    structureName(t, row.structure)
                  ) : (
                    <SafeText value={row.name} />
                  )}
                </th>
                <td>
                  {row.fields.length === 0 ? (
                    '—'
                  ) : (
                    <ul className="facility-conflict__fields">
                      {row.fields.map((f) => (
                        <li key={f.field}>{conflictFieldText(t, f.field)}</li>
                      ))}
                    </ul>
                  )}
                </td>
                <td>
                  {change(row.mine)}
                  <ul className="facility-conflict__fields">
                    {row.mine === 'deleted' || row.mine === 'unchanged'
                      ? null
                      : row.fields.map((f) => <li key={f.field}>{value(f.field, f.mine)}</li>)}
                  </ul>
                </td>
                <td>
                  {change(row.current)}
                  <ul className="facility-conflict__fields">
                    {row.current === 'deleted' || row.current === 'unchanged'
                      ? null
                      : row.fields.map((f) => <li key={f.field}>{value(f.field, f.current)}</li>)}
                  </ul>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <p className="ndm-muted">{t('topology:facilityEditor.conflict.reapplyHint')}</p>
    </Dialog>
  );
}
