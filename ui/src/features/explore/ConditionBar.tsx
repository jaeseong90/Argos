// SPDX-License-Identifier: Apache-2.0
//
// The condition chip bar of the transaction explorer (docs/15 §9.13 "조건 칩 바"): the selected XLog
// region (`sel`, removable), the URL conditions as chips (FilterChipBar: edit, remove, clear all;
// keys named from the summaries and rows, docs/15 §6.5), the kind as a chip when it narrows the list
// (removing it lists every kind), and "+ Add condition" with a small form for service, response
// time range, status, HTTP status, instance, error class and kind. Service, instance and error class
// values are keys (docs/14 §6), so the form offers the values seen in this range (the facets) rather
// than free text. Names are collected strings (SafeText only, SEC-60).
import { useRef, useState, type SubmitEvent } from 'react';
import { useTranslation } from 'react-i18next';

import { untrusted, type Untrusted } from '../../api/untrusted';
import { FilterChipBar, type FilterValueLabel } from '../../components/FilterChipBar';
import { NavIcon } from '../../components/NavIcon';
import { Popup } from '../../components/Popup';
import { SafeText } from '../../components/SafeText';
import { toUrlFilter } from '../../state/filters';
import { FILTER_MAX, KINDS, type Filter, type Kind, type Selection } from '../../state/urlState';
import { formatDuration, formatTime } from '../../utils/format';

import { toggleCondition, withElapsedRange } from './model/explore';
import { nameOf } from './model/facets';

/** A value the add-condition form offers for a key field. */
export interface ConditionOption {
  readonly value: string;
  readonly label: Untrusted | null;
}

export interface ConditionOptions {
  readonly service: readonly ConditionOption[];
  readonly instance: readonly ConditionOption[];
  readonly error_class: readonly ConditionOption[];
}

export interface ConditionBarProps {
  readonly filters: readonly Filter[];
  readonly kind: Kind;
  readonly sel: Selection | undefined;
  readonly names: ReadonlyMap<string, Untrusted>;
  readonly options: ConditionOptions;
  readonly onFilters: (filters: Filter[]) => void;
  readonly onKind: (kind: Kind) => void;
  readonly onClearSelection: () => void;
}

const FORM_FIELDS = [
  'service',
  'elapsed_ms',
  'error',
  'status',
  'instance',
  'error_class',
  'kind',
] as const;
type FormField = (typeof FORM_FIELDS)[number];

function kindLabelKey(kind: Kind) {
  switch (kind) {
    case 'HTTP':
      return 'common:term.kind.http' as const;
    case 'BATCH':
      return 'common:term.kind.batch' as const;
    case 'MESSAGE':
      return 'common:term.kind.message' as const;
    case 'ALL':
      return 'common:term.kind.all' as const;
  }
}

interface AddFormProps {
  readonly filters: readonly Filter[];
  readonly kind: Kind;
  readonly options: ConditionOptions;
  readonly onFilters: (filters: Filter[]) => void;
  readonly onKind: (kind: Kind) => void;
  readonly onDone: () => void;
}

/** The "+ Add condition" form. */
function AddConditionForm({ filters, kind, options, onFilters, onKind, onDone }: AddFormProps) {
  const { t } = useTranslation(['common', 'explore']);
  const [field, setField] = useState<FormField>('service');
  const [value, setValue] = useState('');
  const [min, setMin] = useState('');
  const [max, setMax] = useState('');
  const [problem, setProblem] = useState<string | null>(null);
  const keyed = field === 'service' || field === 'instance' || field === 'error_class';
  const keyedOptions = keyed ? options[field] : [];

  const submit = (event: SubmitEvent): void => {
    event.preventDefault();
    setProblem(null);
    let next: Filter[] | null;
    switch (field) {
      case 'kind': {
        const chosen = KINDS.find((k) => k === value) ?? kind;
        onKind(chosen);
        onDone();
        return;
      }
      case 'elapsed_ms': {
        const parse = (text: string): number | null | undefined =>
          text.trim() === '' ? null : /^\d{1,15}$/.test(text.trim()) ? Number(text) : undefined;
        const low = parse(min);
        const high = parse(max);
        if (low === undefined || high === undefined || (low === null && high === null)) {
          setProblem(t('explore:conditions.editor.invalidRange'));
          return;
        }
        next = withElapsedRange(filters, low, high);
        if (next === null) {
          setProblem(t('explore:conditions.editor.invalidRange'));
          return;
        }
        break;
      }
      case 'status': {
        const code = Number(value);
        if (!/^\d{3}$/.test(value.trim()) || code < 100 || code > 599) {
          setProblem(t('explore:conditions.editor.invalidStatus'));
          return;
        }
        next = toggleCondition(filters, 'status', String(code));
        break;
      }
      case 'error':
        next = toggleCondition(filters, 'error', value === 'false' ? 'false' : 'true', true);
        break;
      default: {
        const chosen = value === '' ? keyedOptions[0]?.value : value;
        if (chosen === undefined) {
          return;
        }
        next = toggleCondition(filters, field, chosen);
      }
    }
    if (next === null) {
      setProblem(t('explore:conditions.limit', { max: FILTER_MAX }));
      return;
    }
    onFilters(next);
    onDone();
  };

  return (
    <form
      className="popup__form explore-add__form"
      onSubmit={submit}
      data-testid="explore-add-form"
    >
      <label className="popup__field">
        <span>{t('explore:conditions.editor.field')}</span>
        <select
          value={field}
          onChange={(event) => {
            const next = FORM_FIELDS.find((f) => f === event.target.value);
            if (next !== undefined) {
              setField(next);
              setValue(next === 'kind' ? kind : next === 'error' ? 'true' : '');
              setProblem(null);
            }
          }}
          data-testid="explore-add-field"
        >
          {FORM_FIELDS.map((f) => (
            <option key={f} value={f}>
              {f === 'kind' ? t('explore:conditions.kind') : t(`explore:conditions.field.${f}`)}
            </option>
          ))}
        </select>
      </label>
      {field === 'elapsed_ms' ? (
        <div className="explore-add__range">
          <label className="popup__field">
            <span>{t('explore:conditions.editor.min')}</span>
            <input
              type="text"
              inputMode="numeric"
              value={min}
              onChange={(event) => {
                setMin(event.target.value);
              }}
              data-testid="explore-add-min"
            />
          </label>
          <label className="popup__field">
            <span>{t('explore:conditions.editor.max')}</span>
            <input
              type="text"
              inputMode="numeric"
              value={max}
              onChange={(event) => {
                setMax(event.target.value);
              }}
              data-testid="explore-add-max"
            />
          </label>
        </div>
      ) : field === 'status' ? (
        <label className="popup__field">
          <span>{t('explore:conditions.editor.status')}</span>
          <input
            type="text"
            inputMode="numeric"
            maxLength={3}
            value={value}
            onChange={(event) => {
              setValue(event.target.value);
            }}
            data-testid="explore-add-status"
          />
        </label>
      ) : field === 'error' ? (
        <label className="popup__field">
          <span>{t('explore:conditions.editor.value')}</span>
          <select
            value={value === 'false' ? 'false' : 'true'}
            onChange={(event) => {
              setValue(event.target.value);
            }}
            data-testid="explore-add-value"
          >
            <option value="true">{t('explore:conditions.errorValue.true')}</option>
            <option value="false">{t('explore:conditions.errorValue.false')}</option>
          </select>
        </label>
      ) : field === 'kind' ? (
        <label className="popup__field">
          <span>{t('explore:conditions.editor.value')}</span>
          <select
            value={KINDS.find((k) => k === value) ?? kind}
            onChange={(event) => {
              setValue(event.target.value);
            }}
            data-testid="explore-add-value"
          >
            {KINDS.map((k) => (
              <option key={k} value={k}>
                {t(kindLabelKey(k))}
              </option>
            ))}
          </select>
        </label>
      ) : keyedOptions.length === 0 ? (
        <p className="explore-muted" data-testid="explore-add-none">
          {t('explore:conditions.editor.noValues')}
        </p>
      ) : (
        // Names are collected text: radio labels through SafeText (an <option> cannot hold it).
        <fieldset className="explore-add__values" data-testid="explore-add-values">
          <legend>{t('explore:conditions.editor.value')}</legend>
          {keyedOptions.map((option, index) => (
            <label key={option.value} className="explore-add__value">
              <input
                type="radio"
                name="explore-add-value"
                value={option.value}
                checked={value === '' ? index === 0 : value === option.value}
                onChange={() => {
                  setValue(option.value);
                }}
              />
              <SafeText value={option.label ?? option.value} />
            </label>
          ))}
        </fieldset>
      )}
      {problem === null ? null : (
        <p className="popup__error" role="alert" data-testid="explore-add-problem">
          {problem}
        </p>
      )}
      <div className="popup__actions">
        <button type="button" className="control-button" onClick={onDone}>
          {t('common:component.common.cancel')}
        </button>
        <button
          type="submit"
          className="control-button control-button--primary"
          disabled={keyed && keyedOptions.length === 0}
          data-testid="explore-add-submit"
        >
          {t('explore:conditions.editor.add')}
        </button>
      </div>
    </form>
  );
}

/** Condition fields with a label of their own (others show the field name). */
const CHIP_FIELDS = [
  'service',
  'elapsed_ms',
  'error',
  'status',
  'instance',
  'error_class',
  'version',
  'user',
  'request',
  'trace',
  'sql',
  'error_group',
  'remote_ip',
  'profile',
] as const;

/** The selected XLog region as a chip text: time of day and response time bounds. */
function SelectionChip({
  sel,
  onClear,
}: {
  readonly sel: Selection;
  readonly onClear: () => void;
}) {
  const { t, i18n } = useTranslation(['common', 'explore']);
  const locale = i18n.resolvedLanguage ?? 'en';
  return (
    <span className="filter-chip explore-chip" data-testid="explore-selection-chip">
      <span className="filter-chip__body">
        <span className="filter-chip__field">{t('explore:conditions.selection')}</span>
        <span className="filter-chip__value">
          {formatTime(sel.tsFrom, locale)}–{formatTime(sel.tsTo, locale)} ·{' '}
          {formatDuration(sel.msMin, locale)}–{formatDuration(sel.msMax, locale)}
        </span>
      </span>
      <button
        type="button"
        className="filter-chip__remove"
        aria-label={t('explore:conditions.removeSelection')}
        onClick={onClear}
        data-testid="explore-selection-remove"
      >
        <span aria-hidden="true">×</span>
      </button>
    </span>
  );
}

export function ConditionBar({
  filters,
  kind,
  sel,
  names,
  options,
  onFilters,
  onKind,
  onClearSelection,
}: ConditionBarProps) {
  const { t, i18n } = useTranslation(['common', 'explore']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const [adding, setAdding] = useState(false);
  const addRef = useRef<HTMLButtonElement>(null);
  const fieldLabel = (field: string): string => {
    const known = CHIP_FIELDS.find((f) => f === field);
    return known === undefined ? field : t(`explore:conditions.field.${known}`);
  };
  const valueLabel: FilterValueLabel = (filter) => {
    if (filter.field === 'elapsed_ms' && /^\d+$/.test(filter.value)) {
      return untrusted(formatDuration(Number(filter.value), locale));
    }
    if (filter.field === 'error' && (filter.value === 'true' || filter.value === 'false')) {
      return untrusted(t(`explore:conditions.errorValue.${filter.value}`));
    }
    return nameOf(names, filter.field, filter.value);
  };
  return (
    <section
      className="explore-conditions"
      aria-label={t('explore:conditions.label')}
      data-testid="explore-conditions"
    >
      <span className="explore-conditions__icon" aria-hidden="true">
        <NavIcon name="explore" />
      </span>
      {sel === undefined ? null : <SelectionChip sel={sel} onClear={onClearSelection} />}
      {kind === 'ALL' ? null : (
        <span className="filter-chip explore-chip" data-testid="explore-kind-chip" data-kind={kind}>
          <span className="filter-chip__body">
            <span className="filter-chip__field">{t('explore:conditions.kind')}</span>
            <span className="filter-chip__op">=</span>
            <span className="filter-chip__value">{t(kindLabelKey(kind))}</span>
          </span>
          <button
            type="button"
            className="filter-chip__remove"
            aria-label={t('common:component.filterChips.remove', {
              field: t('explore:conditions.kind'),
            })}
            onClick={() => {
              onKind('ALL');
            }}
            data-testid="explore-kind-remove"
          >
            <span aria-hidden="true">×</span>
          </button>
        </span>
      )}
      <FilterChipBar
        filters={filters}
        fieldLabel={fieldLabel}
        valueLabel={valueLabel}
        editableOps={['eq', 'ne', 'gte', 'lte']}
        onRemove={(index) => {
          onFilters(filters.filter((_, i) => i !== index));
        }}
        onClear={() => {
          onFilters([]);
        }}
        onEdit={(index, spec) => {
          const next = toUrlFilter(spec);
          if (next !== null) {
            onFilters(filters.map((filter, i) => (i === index ? next : filter)));
          }
        }}
      />
      <span className="explore-add">
        <button
          ref={addRef}
          type="button"
          className="explore-add__button"
          aria-haspopup="dialog"
          aria-expanded={adding}
          onClick={() => {
            setAdding((open) => !open);
          }}
          data-testid="explore-add-condition"
        >
          + {t('explore:conditions.add')}
        </button>
        <Popup
          open={adding}
          onClose={() => {
            setAdding(false);
          }}
          label={t('explore:conditions.editor.title')}
          triggerRef={addRef}
        >
          <AddConditionForm
            filters={filters}
            kind={kind}
            options={options}
            onFilters={onFilters}
            onKind={onKind}
            onDone={() => {
              setAdding(false);
              addRef.current?.focus();
            }}
          />
        </Popup>
      </span>
    </section>
  );
}
