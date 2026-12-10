// SPDX-License-Identifier: Apache-2.0
//
// Saved views of the device list (docs/26 §3.1.2, ADR-0011 C-327): the list's filters, sort and
// grouping under a name, at most 10, kept in the user's preferences
// (`/auth/me/preferences` `network_device_views`, within the 4 KiB of the preferences). Opening a
// view replaces the list's query; saving keeps the current query under a new or existing name;
// deleting removes one. The whole list is written each time (the server replaces it).
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { useLocation, useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import { preferencesKeys, putPreferences, usePreferences } from '../../api/preferences';
import { Select } from '../../components/Select';

import { DEVICES_PATH } from './paths';

/** Saved views at most (the server's limit). */
export const MAX_VIEWS = 10;
/** The longest view name. */
export const MAX_VIEW_NAME = 40;
/** The longest saved query. */
export const MAX_VIEW_QUERY = 300;

export interface SavedView {
  readonly name: string;
  readonly query: string;
}

/** The views after saving `query` under `name` (an existing name is replaced in place). */
export function withView(
  views: readonly SavedView[],
  name: string,
  query: string,
): SavedView[] | null {
  const trimmed = name.trim();
  if (trimmed === '' || trimmed.length > MAX_VIEW_NAME || query.length > MAX_VIEW_QUERY) {
    return null;
  }
  const at = views.findIndex((v) => v.name === trimmed);
  if (at >= 0) {
    return views.map((v, i) => (i === at ? { name: trimmed, query } : v));
  }
  return views.length >= MAX_VIEWS ? null : [...views, { name: trimmed, query }];
}

export function SavedViews() {
  const { t } = useTranslation(['common', 'network']);
  const navigate = useNavigate();
  const location = useLocation();
  const client = useQueryClient();
  const prefs = usePreferences();
  const views: readonly SavedView[] = prefs.data?.network_device_views ?? [];
  const [name, setName] = useState('');
  const [chosen, setChosen] = useState('');
  const query = location.search.startsWith('?') ? location.search.slice(1) : location.search;
  const save = useMutation({
    mutationFn: (next: SavedView[]) =>
      putPreferences({ network_device_views: next.map((v) => ({ ...v })) }),
    onSuccess: (result) => {
      client.setQueryData(preferencesKeys.mine(), result);
    },
  });
  const next = withView(views, name, query);
  const tooLong = query.length > MAX_VIEW_QUERY;
  return (
    <div
      className="netarea-views"
      role="group"
      aria-label={t('network:area.views.label')}
      data-testid="netarea-views"
    >
      <Select<string>
        ariaLabel={t('network:area.views.open')}
        value={chosen}
        placeholder={t('network:area.views.open')}
        options={[
          { value: '', label: t('network:area.views.none', { count: views.length }) },
          ...views.map((v) => ({ value: v.name, label: v.name })),
        ]}
        width="md"
        onChange={(value) => {
          setChosen(value);
          const view = views.find((v) => v.name === value);
          if (view !== undefined) {
            void navigate(view.query === '' ? DEVICES_PATH : `${DEVICES_PATH}?${view.query}`);
          }
        }}
        data-testid="netarea-views-open"
      />
      <input
        className="ndm-input"
        type="text"
        maxLength={MAX_VIEW_NAME}
        value={name}
        placeholder={t('network:area.views.namePlaceholder')}
        aria-label={t('network:area.views.name')}
        onChange={(event) => {
          setName(event.target.value);
        }}
        data-testid="netarea-views-name"
      />
      <button
        type="button"
        className="control-button control-button--dense"
        disabled={next === null || save.isPending}
        onClick={() => {
          if (next !== null) {
            save.mutate(next, {
              onSuccess: () => {
                setChosen(name.trim());
                setName('');
              },
            });
          }
        }}
        data-testid="netarea-views-save"
      >
        {t('network:area.views.save')}
      </button>
      {chosen !== '' && views.some((v) => v.name === chosen) && (
        <button
          type="button"
          className="control-button control-button--dense"
          disabled={save.isPending}
          onClick={() => {
            save.mutate(
              views.filter((v) => v.name !== chosen),
              {
                onSuccess: () => {
                  setChosen('');
                },
              },
            );
          }}
          data-testid="netarea-views-delete"
        >
          {t('network:area.views.delete')}
        </button>
      )}
      {views.length >= MAX_VIEWS && !views.some((v) => v.name === name.trim()) && name !== '' && (
        <span className="ndm-muted" data-testid="netarea-views-full">
          {t('network:area.views.full', { count: MAX_VIEWS })}
        </span>
      )}
      {tooLong && (
        <span className="ndm-muted" data-testid="netarea-views-too-long">
          {t('network:area.views.tooLong')}
        </span>
      )}
      {save.isError && (
        <span className="ndm-error" role="alert" data-testid="netarea-views-error">
          {t('network:area.views.error', { code: errorInfo(save.error).code ?? '' })}
        </span>
      )}
    </div>
  );
}
