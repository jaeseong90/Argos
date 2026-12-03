// SPDX-License-Identifier: Apache-2.0
//
// Multiple application picker of the dashboard variables and the create dialog: a button that
// names the choice and opens a searchable checklist (the shared Popup: Esc and an outside click
// close it). Application and environment names are collected strings: SafeText only. At most 20
// applications (the server's limit of the variable).
import { useId, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { App } from '../../api/apps';
import { Popup } from '../../components/Popup';
import { SafeText } from '../../components/SafeText';

import { MAX_VARIABLE_APPS } from './definition';

export interface AppsSelectProps {
  readonly apps: readonly App[];
  readonly value: readonly number[];
  readonly onChange: (apps: number[]) => void;
  readonly label: string;
  readonly placeholder: string;
  readonly disabled?: boolean;
  readonly 'data-testid'?: string;
}

export function AppsSelect({
  apps,
  value,
  onChange,
  label,
  placeholder,
  disabled = false,
  'data-testid': testId,
}: AppsSelectProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const ids = useId();
  const triggerRef = useRef<HTMLButtonElement>(null);
  const [open, setOpen] = useState(false);
  const [search, setSearch] = useState('');
  const byId = useMemo(() => new Map(apps.map((app) => [app.app_id, app])), [apps]);
  const needle = search.trim().toLowerCase();
  const shown = apps.filter(
    (app) => needle === '' || `${app.name} ${app.env}`.toLowerCase().includes(needle),
  );
  const first = value.length > 0 ? byId.get(value[0] ?? 0) : undefined;
  const full = value.length >= MAX_VARIABLE_APPS;

  return (
    <span className="cdash-picker" data-testid={testId}>
      <button
        ref={triggerRef}
        type="button"
        className="cdash-picker__trigger"
        aria-haspopup="dialog"
        aria-expanded={open}
        aria-label={label}
        disabled={disabled}
        data-testid="cdash-picker-trigger"
        onClick={() => {
          setOpen(!open);
        }}
      >
        {value.length === 0 ? (
          <span className="cdash-muted">{placeholder}</span>
        ) : first === undefined ? (
          <span>{t('dashboards:picker.count', { count: value.length })}</span>
        ) : (
          <span className="cdash-picker__value">
            <SafeText value={first.name} />
            {value.length > 1 ? (
              <span className="cdash-muted">
                {t('dashboards:picker.more', { count: value.length - 1 })}
              </span>
            ) : null}
          </span>
        )}
        <svg width="12" height="12" viewBox="0 0 24 24" aria-hidden="true">
          <path d="M6 9l6 6 6-6" />
        </svg>
      </button>
      <Popup
        open={open}
        onClose={() => {
          setOpen(false);
        }}
        label={label}
        triggerRef={triggerRef}
        className="cdash-picker__panel"
        data-testid="cdash-picker-panel"
      >
        <input
          type="search"
          className="cdash-input"
          value={search}
          aria-label={t('dashboards:picker.search')}
          placeholder={t('dashboards:picker.search')}
          onChange={(event) => {
            setSearch(event.target.value);
          }}
        />
        <ul className="cdash-picker__list" aria-label={label}>
          {shown.map((app) => {
            const checked = value.includes(app.app_id);
            const id = `${ids}-${String(app.app_id)}`;
            return (
              <li key={app.app_id} className="cdash-picker__item">
                <input
                  id={id}
                  type="checkbox"
                  checked={checked}
                  disabled={!checked && full}
                  data-testid={`cdash-picker-app-${String(app.app_id)}`}
                  onChange={() => {
                    onChange(
                      checked ? value.filter((one) => one !== app.app_id) : [...value, app.app_id],
                    );
                  }}
                />
                <label htmlFor={id} className="cdash-picker__label">
                  <SafeText value={app.name} />
                  <span className="cdash-muted">
                    <SafeText value={app.env} />
                  </span>
                </label>
              </li>
            );
          })}
          {shown.length === 0 ? (
            <li className="cdash-muted">{t('dashboards:picker.none')}</li>
          ) : null}
        </ul>
        <p className="cdash-muted" role="status">
          {full
            ? t('dashboards:picker.full', { max: MAX_VARIABLE_APPS })
            : t('dashboards:picker.chosen', { count: value.length })}
        </p>
      </Popup>
    </span>
  );
}
