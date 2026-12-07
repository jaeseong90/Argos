// SPDX-License-Identifier: Apache-2.0
//
// Database instance picker (docs/15 §3.2, §6.5, ADR-0011 C-293): the Databases area's entity
// selector of the top bar, styled as the application picker it replaces there. Controlled: the
// shell (routes/DatabasePicker.tsx) loads the databases and maps a choice to the URL. The list
// starts with "All databases"; the choices are sorted by name, each with its address. The search
// filters the loaded choices in the browser, or, with `onSearch` (more databases exist than were
// loaded), hands the typed text to the shell, which asks the server. Names and addresses are
// collected or operator-typed strings: SafeText, never a `title` attribute (readability audit
// X-08, ADR-0010 C-283 (3)). The texts come from the caller (shell namespace).
import { Select } from 'antd';
import { useMemo, type ReactNode } from 'react';

import { SafeText } from './SafeText';

import './controls.css';

/** The database fields the picker needs (api/databases.ts DatabaseEntity). */
export interface DatabaseOption {
  readonly id: string;
  readonly name: string;
  readonly address: string;
}

interface PickerOption {
  readonly value: string;
  readonly label: ReactNode;
  /** Always empty: Ant Design would otherwise put the option's text into `title` (X-08). */
  readonly title: '';
  readonly search: string;
  readonly 'data-testid'?: string;
}

/** Value of the "All databases" choice (entity ids are decimal strings). */
export const ALL_DATABASES = 'all';

export interface DatabaseSelectTexts {
  readonly label: string;
  readonly all: string;
  readonly placeholder: string;
  /** Shown in place of the chosen name while the chosen database loads. */
  readonly loading: string;
  /** The list's empty, searching or error line. */
  readonly notFound: string;
  /** The line under the list when more databases exist than are listed, or null. */
  readonly more: string | null;
}

export interface DatabaseSelectProps {
  readonly databases: readonly DatabaseOption[];
  /** The chosen database's id, or null for "All databases". */
  readonly value: string | null;
  /** The chosen database when it is known (kept in the list even if the page does not hold it). */
  readonly chosen: DatabaseOption | null;
  readonly onChange: (id: string | null) => void;
  readonly texts: DatabaseSelectTexts;
  readonly loading?: boolean;
  readonly disabled?: boolean;
  /** Server search: the typed text and its handler; without them the search filters locally. */
  readonly search?: { readonly value: string; readonly onSearch: (text: string) => void };
}

function databaseLabel(database: DatabaseOption): ReactNode {
  return (
    <span className="app-select__option">
      <SafeText value={database.name} />
      {database.address !== database.name && (
        <span className="app-select__env">
          <SafeText value={database.address} />
        </span>
      )}
    </span>
  );
}

/** The options: "All databases", then the databases by name (the chosen one always included). */
export function databaseOptions(
  databases: readonly DatabaseOption[],
  chosen: DatabaseOption | null,
  allLabel: string,
): PickerOption[] {
  const list = [...databases];
  if (chosen !== null && !list.some((database) => database.id === chosen.id)) {
    list.push(chosen);
  }
  list.sort((a, b) => a.name.localeCompare(b.name) || a.address.localeCompare(b.address));
  return [
    {
      value: ALL_DATABASES,
      label: allLabel,
      title: '',
      search: allLabel.toLowerCase(),
      'data-testid': 'db-select-option-all',
    },
    ...list.map((database): PickerOption => ({
      value: database.id,
      label: databaseLabel(database),
      title: '',
      search: `${database.name}\u0000${database.address}`.toLowerCase(),
      'data-testid': `db-select-option-${database.id}`,
    })),
  ];
}

export function DatabaseSelect({
  databases,
  value,
  chosen,
  onChange,
  texts,
  loading = false,
  disabled = false,
  search,
}: DatabaseSelectProps) {
  const options = useMemo(
    () => databaseOptions(databases, chosen, texts.all),
    [databases, chosen, texts.all],
  );
  return (
    // db-select--chosen: a database is chosen; the top bar gives it the primary colour (shell.css).
    <span
      className={value !== null ? 'db-select db-select--chosen' : 'db-select'}
      data-testid="db-select"
    >
      <Select<string, PickerOption>
        className="db-select__select"
        aria-label={texts.label}
        placeholder={texts.placeholder}
        value={value ?? ALL_DATABASES}
        labelRender={({ value: shown }) => {
          if (shown === ALL_DATABASES) {
            return texts.all;
          }
          const database =
            chosen?.id === shown ? chosen : databases.find((candidate) => candidate.id === shown);
          return (
            <span className="app-select__option">
              {database === undefined ? texts.loading : <SafeText value={database.name} />}
            </span>
          );
        }}
        options={options}
        loading={loading}
        disabled={disabled}
        showSearch={
          search === undefined
            ? {
                filterOption: (input, option) =>
                  (option?.search ?? '').includes(input.trim().toLowerCase()),
              }
            : { filterOption: false, searchValue: search.value, onSearch: search.onSearch }
        }
        notFoundContent={texts.notFound}
        popupMatchSelectWidth={false}
        popupRender={(menu) => (
          <>
            {menu}
            {texts.more !== null && (
              <p className="db-select__more" data-testid="db-select-more">
                {texts.more}
              </p>
            )}
          </>
        )}
        onChange={(next) => {
          onChange(next === ALL_DATABASES ? null : next);
        }}
      />
    </span>
  );
}
