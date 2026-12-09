// SPDX-License-Identifier: Apache-2.0
//
// The edit dialogs of the facility screens (docs/25 §3.3, ADR-0011 C-322): site, room, rack,
// structure and mounted item, built from one field list so every form checks the same way before
// the server is asked (required, number ranges, length in characters, no control characters) and
// shows the server's refusal on its field (400 field errors, 409 name taken) or as a conflict
// (409 version_conflict: someone else changed it, nothing was overwritten). The mounted item's
// equipment is chosen with a search of the visible network devices, hosts and databases; what is
// typed stays in component state. Names in the choices are collected text (SafeText only).
import { useEffect, useId, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';
import { hasControlCharacter } from '../../state/urlState';
import { Dialog } from '../custom-dashboards/Dialog';

import '../custom-dashboards/customDashboards.css';
import './facility.css';

/** One field of a form. */
export type FieldSpec =
  | {
      readonly key: string;
      readonly kind: 'text' | 'textarea';
      readonly label: string;
      readonly required?: boolean;
      readonly maxChars: number;
    }
  | {
      readonly key: string;
      readonly kind: 'int';
      readonly label: string;
      readonly min: number;
      readonly max: number;
    }
  | {
      readonly key: string;
      readonly kind: 'select';
      readonly label: string;
      readonly options: readonly { readonly value: string; readonly label: string }[];
    }
  | {
      readonly key: string;
      readonly kind: 'entity';
      readonly label: string;
      readonly required?: boolean;
      /** Searches the equipment (the container's API call). */
      readonly search: (q: string) => Promise<readonly EntityChoice[]>;
    };

/** A piece of equipment that can be mounted. */
export interface EntityChoice {
  readonly id: string;
  readonly kind: 'network_device' | 'host' | 'database';
  readonly name: Untrusted;
  /** Address or identity (plain text the UI shows after the name). */
  readonly detail: Untrusted | null;
}

export type FormValues = Readonly<Record<string, string>>;

/** The answer of a save. */
export type FormOutcome =
  | { readonly kind: 'saved' }
  | { readonly kind: 'conflict' }
  | { readonly kind: 'field'; readonly field: string; readonly reason: string }
  | { readonly kind: 'failed' };

/** The element id of a field's error message. */
function errorIdOf(id: string): string {
  return `${id}-error`;
}

/** The first problem of each field before the server is asked (empty: none). */
export function validateForm(
  fields: readonly FieldSpec[],
  values: FormValues,
): Record<string, 'required' | 'range' | 'tooLong' | 'control'> {
  const problems: Record<string, 'required' | 'range' | 'tooLong' | 'control'> = {};
  for (const field of fields) {
    const raw = values[field.key] ?? '';
    switch (field.kind) {
      case 'text':
      case 'textarea': {
        const trimmed = raw.trim();
        if (field.required === true && trimmed === '') problems[field.key] = 'required';
        else if (Array.from(raw).length > field.maxChars) problems[field.key] = 'tooLong';
        else if (
          field.kind === 'text'
            ? hasControlCharacter(raw)
            : hasControlCharacter(raw.replace(/[\n\t]/g, ''))
        )
          problems[field.key] = 'control';
        break;
      }
      case 'int': {
        const n = Number(raw);
        if (raw.trim() === '') problems[field.key] = 'required';
        else if (!Number.isInteger(n) || n < field.min || n > field.max)
          problems[field.key] = 'range';
        break;
      }
      case 'entity':
        if (field.required === true && raw === '') problems[field.key] = 'required';
        break;
      case 'select':
        break;
    }
  }
  return problems;
}

function EntityField({
  field,
  value,
  chosen,
  onChoose,
  id,
}: {
  readonly field: Extract<FieldSpec, { kind: 'entity' }>;
  readonly value: string;
  readonly chosen: EntityChoice | null;
  readonly onChoose: (choice: EntityChoice | null) => void;
  readonly id: string;
}) {
  const { t } = useTranslation(['common', 'topology']);
  const [q, setQ] = useState('');
  const [results, setResults] = useState<readonly EntityChoice[] | null>(null);
  const [searchedFor, setSearchedFor] = useState('');
  const query = q.trim();
  useEffect(() => {
    if (query.length < 2) return undefined;
    let live = true;
    const timer = setTimeout(() => {
      field.search(query).then(
        (found) => {
          if (live) {
            setResults(found);
            setSearchedFor(query);
          }
        },
        () => {
          if (live) {
            setResults([]);
            setSearchedFor(query);
          }
        },
      );
    }, 250);
    return () => {
      live = false;
      clearTimeout(timer);
    };
  }, [field, query]);
  if (value !== '' && chosen !== null) {
    return (
      <div className="facility-entity" data-testid="facility-entity-chosen">
        <span className="ndm-muted">{t('topology:facility.form.entityChosen')}</span>{' '}
        <SafeText value={chosen.name} />{' '}
        <span className="ndm-muted">({t(`topology:facility.item.kinds.${chosen.kind}`)})</span>{' '}
        <button
          type="button"
          className="control-button"
          onClick={() => {
            onChoose(null);
          }}
          data-testid="facility-entity-clear"
        >
          {t('topology:facility.form.entityClear')}
        </button>
      </div>
    );
  }
  const shown = query.length >= 2 && searchedFor === query ? results : null;
  return (
    <div className="facility-entity">
      <input
        id={id}
        type="search"
        className="ndm-input"
        value={q}
        maxLength={200}
        aria-describedby={`${id}-hint`}
        placeholder={t('topology:facility.form.entitySearch')}
        onChange={(event) => {
          setQ(event.target.value);
        }}
        data-testid="facility-entity-search"
      />
      <span id={`${id}-hint`} className="ndm-muted">
        {t('topology:facility.form.entityHint')}
      </span>
      {shown === null ? null : shown.length === 0 ? (
        <p className="ndm-muted" role="status">
          {t('topology:facility.form.entityNone')}
        </p>
      ) : (
        <ul className="facility-entity__results" data-testid="facility-entity-results">
          {shown.map((choice) => (
            <li key={`${choice.kind}:${choice.id}`}>
              <button
                type="button"
                className="facility-entity__choice"
                onClick={() => {
                  onChoose(choice);
                }}
                data-testid="facility-entity-choice"
                data-id={choice.id}
              >
                <SafeText value={choice.name} />
                <span className="ndm-muted">
                  {' · '}
                  {t(`topology:facility.item.kinds.${choice.kind}`)}
                  {choice.detail === null ? null : (
                    <>
                      {' · '}
                      <SafeText value={choice.detail} />
                    </>
                  )}
                </span>
              </button>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

export interface FacilityFormProps {
  readonly open: boolean;
  readonly title: string;
  readonly fields: readonly FieldSpec[];
  readonly initial: FormValues;
  /** The chosen equipment of an item being edited. */
  readonly initialEntity?: EntityChoice | null;
  readonly onSubmit: (values: FormValues) => Promise<FormOutcome>;
  readonly onClose: () => void;
  /** After a conflict: re-read what is shown. */
  readonly onReload?: () => void;
  /**
   * Deletes what the form edits (a Delete button that asks first with `deleteText`); the outcome
   * shows like a save's (conflict, failure), `saved` closes the form.
   */
  readonly onDelete?: () => Promise<FormOutcome>;
  readonly deleteText?: string;
  /** The name of what is deleted (a SafeText of it), shown before `deleteText`. */
  readonly deleteName?: ReactNode;
  readonly 'data-testid'?: string;
}

export function FacilityForm(props: FacilityFormProps) {
  if (!props.open) return null;
  return <FormBody {...props} />;
}

function FormBody({
  title,
  fields,
  initial,
  initialEntity = null,
  onSubmit,
  onClose,
  onReload,
  onDelete,
  deleteText,
  deleteName,
  'data-testid': testId = 'facility-form',
}: FacilityFormProps) {
  const { t } = useTranslation(['common', 'topology']);
  const ids = useId();
  const [values, setValues] = useState<FormValues>(initial);
  const [entity, setEntity] = useState<EntityChoice | null>(initialEntity);
  const [touched, setTouched] = useState(false);
  const [busy, setBusy] = useState(false);
  const [server, setServer] = useState<FormOutcome | null>(null);
  const [confirming, setConfirming] = useState(false);
  const problems = validateForm(fields, values);
  const set = (key: string, value: string) => {
    setValues((v) => ({ ...v, [key]: value }));
    setServer(null);
  };
  const submit = async () => {
    setTouched(true);
    if (Object.keys(problems).length > 0) return;
    setBusy(true);
    const outcome = await onSubmit(values);
    setBusy(false);
    if (outcome.kind === 'saved') {
      onClose();
      return;
    }
    setServer(outcome);
  };
  const remove = async () => {
    if (onDelete === undefined) return;
    setBusy(true);
    const outcome = await onDelete();
    setBusy(false);
    setConfirming(false);
    if (outcome.kind === 'saved') {
      onClose();
      return;
    }
    setServer(outcome);
  };
  // The server's reasons that say more than "refused" (docs/14 §4.28).
  const reasonText = (reason: string): string | null => {
    switch (reason) {
      case 'taken':
      case 'name_taken':
      case 'duplicate':
        return t('topology:facility.form.nameTaken');
      case 'overlap':
        return t('topology:facility.edit.refused.overlap');
      case 'outside_grid':
        return t('topology:facility.edit.refused.outside');
      case 'outside_rack':
        return t('topology:facility.edit.refused.size');
      case 'no_space':
        return t('topology:facility.edit.noSpace');
      default:
        return null;
    }
  };
  const problemText = (key: string): string | null => {
    if (server?.kind === 'field' && server.field === key) {
      return (
        reasonText(server.reason) ??
        t('topology:facility.form.invalid', {
          field: fields.find((f) => f.key === key)?.label ?? key,
        })
      );
    }
    if (!touched) return null;
    const problem = problems[key];
    const field = fields.find((f) => f.key === key);
    switch (problem) {
      case undefined:
        return null;
      case 'required':
        return t('topology:facility.form.required');
      case 'range':
        return field?.kind === 'int'
          ? t('topology:facility.form.range', { min: field.min, max: field.max })
          : null;
      case 'tooLong':
        return field?.kind === 'text' || field?.kind === 'textarea'
          ? t('topology:facility.form.tooLong', { max: field.maxChars })
          : null;
      case 'control':
        return t('topology:facility.form.control');
    }
    return null;
  };
  return (
    <Dialog
      open
      title={title}
      onClose={onClose}
      size="narrow"
      data-testid={testId}
      footer={
        <>
          {onDelete === undefined ? null : (
            <button
              type="button"
              className="control-button cdash-danger facility-form__delete"
              onClick={() => {
                if (confirming) {
                  void remove();
                } else {
                  setConfirming(true);
                  setServer(null);
                }
              }}
              disabled={busy}
              data-testid={confirming ? `${testId}-delete-confirm` : `${testId}-delete`}
            >
              {t('topology:facility.edit.delete')}
            </button>
          )}
          <button type="button" className="control-button" onClick={onClose} disabled={busy}>
            {t('topology:facility.form.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            onClick={() => {
              void submit();
            }}
            disabled={busy}
            data-testid={`${testId}-save`}
          >
            {t('topology:facility.form.save')}
          </button>
        </>
      }
    >
      <form
        className="facility-form"
        noValidate
        onSubmit={(event) => {
          event.preventDefault();
          void submit();
        }}
      >
        {confirming && deleteText !== undefined ? (
          <p className="cdash-field__error" role="alert" data-testid={`${testId}-delete-warning`}>
            {deleteName === undefined ? null : (
              <>
                <strong>{deleteName}</strong>
                {': '}
              </>
            )}
            {deleteText}
          </p>
        ) : null}
        {server?.kind === 'conflict' ? (
          <p className="cdash-field__error" role="alert" data-testid={`${testId}-conflict`}>
            {t('topology:facility.edit.conflict')}{' '}
            {onReload === undefined ? null : (
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  onReload();
                  onClose();
                }}
              >
                {t('topology:facility.edit.reload')}
              </button>
            )}
          </p>
        ) : server?.kind === 'failed' ? (
          <p className="cdash-field__error" role="alert" data-testid={`${testId}-failed`}>
            {t('topology:facility.edit.failed')}
          </p>
        ) : server?.kind === 'field' && !fields.some((f) => f.key === server.field) ? (
          // A refusal of a value the form does not show (the place: x, y, u_start).
          <p className="cdash-field__error" role="alert" data-testid={`${testId}-refused`}>
            {reasonText(server.reason) ?? t('topology:facility.edit.failed')}
          </p>
        ) : null}
        {fields.map((field) => {
          const id = `${ids}-${field.key}`;
          const error = problemText(field.key);
          const errorId = errorIdOf(id);
          const value = values[field.key] ?? '';
          let control: ReactNode;
          switch (field.kind) {
            case 'text':
              control = (
                <input
                  id={id}
                  type="text"
                  className="ndm-input"
                  value={value}
                  aria-invalid={error === null ? undefined : true}
                  aria-describedby={error === null ? undefined : errorId}
                  onChange={(event) => {
                    set(field.key, event.target.value);
                  }}
                  data-testid={`${testId}-${field.key}`}
                />
              );
              break;
            case 'textarea':
              control = (
                <textarea
                  id={id}
                  className="ndm-input"
                  rows={3}
                  value={value}
                  aria-invalid={error === null ? undefined : true}
                  aria-describedby={error === null ? undefined : errorId}
                  onChange={(event) => {
                    set(field.key, event.target.value);
                  }}
                  data-testid={`${testId}-${field.key}`}
                />
              );
              break;
            case 'int':
              control = (
                <input
                  id={id}
                  type="number"
                  inputMode="numeric"
                  className="ndm-input"
                  min={field.min}
                  max={field.max}
                  step={1}
                  value={value}
                  aria-invalid={error === null ? undefined : true}
                  aria-describedby={error === null ? undefined : errorId}
                  onChange={(event) => {
                    set(field.key, event.target.value);
                  }}
                  data-testid={`${testId}-${field.key}`}
                />
              );
              break;
            case 'select':
              control = (
                <select
                  id={id}
                  className="ndm-input"
                  value={value}
                  onChange={(event) => {
                    set(field.key, event.target.value);
                  }}
                  data-testid={`${testId}-${field.key}`}
                >
                  {field.options.map((option) => (
                    <option key={option.value} value={option.value}>
                      {option.label}
                    </option>
                  ))}
                </select>
              );
              break;
            case 'entity':
              control = (
                <EntityField
                  field={field}
                  value={value}
                  chosen={entity}
                  id={id}
                  onChoose={(choice) => {
                    setEntity(choice);
                    set(field.key, choice === null ? '' : choice.id);
                  }}
                />
              );
              break;
          }
          return (
            <div key={field.key} className="cdash-field">
              <label className="cdash-field__label" htmlFor={id}>
                {field.label}
              </label>
              {control}
              {error === null ? null : (
                <span id={errorId} className="cdash-field__error" role="alert">
                  {error}
                </span>
              )}
            </div>
          );
        })}
      </form>
    </Dialog>
  );
}
