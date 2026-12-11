// SPDX-License-Identifier: Apache-2.0
//
// "Menu visibility" (docs/15 §3.3, §9.10, ADR-0011 C-332 (1)): the administrator chooses which areas
// and screens the side menu shows to every user. A checked box is shown; the overview and
// administration areas and the live console, overview and administration screens are always shown
// (disabled, with the reason). Hiding only shortens the menu: the routes still open and the
// permission rules do not change. Save sends `PUT /admin/ui/menu` (audited by the server); a
// refused name is reported next to its box (the server's error details), anything else under the
// buttons. The draft starts from `GET /ui/menu` and "Reset" goes back to it.
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo, isApiError, type ErrorDetail } from '../../../api/errors';
import { putUiMenu, uiMenuKey, useUiMenu, type UiMenu } from '../../../api/uiMenu';
import { Card } from '../../../components/Card';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import type { Area } from '../../../routes/areas';
import { menuChoices, menuUpdate, type MenuChoiceArea } from '../../../routes/menuVisibility';

const AREA_KEYS = {
  overview: 'shell:menu.area.overview',
  apm: 'shell:menu.area.apm',
  databases: 'shell:menu.area.databases',
  infrastructure: 'shell:menu.area.infrastructure',
  logs: 'shell:menu.area.logs',
  alerts: 'shell:menu.area.alerts',
  dashboards: 'shell:menu.area.dashboards',
  admin: 'shell:menu.area.admin',
} as const satisfies Record<Area, string>;

interface Draft {
  readonly areas: ReadonlySet<string>;
  readonly screens: ReadonlySet<string>;
}

function draftOf(menu: UiMenu | undefined): Draft {
  return {
    areas: new Set(menu?.hidden_areas ?? []),
    screens: new Set(menu?.hidden_screens ?? []),
  };
}

function toggled(set: ReadonlySet<string>, name: string, hidden: boolean): Set<string> {
  const next = new Set(set);
  if (hidden) {
    next.add(name);
  } else {
    next.delete(name);
  }
  return next;
}

/**
 * The refusals of a save by name: a detail's field is `hidden_areas[i]` / `hidden_screens[i]`
 * (the i-th name sent) or the name itself; details without a usable field go to `general`. The
 * server (C-332) reports the list (`hidden_areas` / `hidden_screens`) with the reason
 * `not_hideable`, `invalid_value` or `too_many_values`: that goes to `general` too.
 */
export function refusalsByName(
  details: readonly ErrorDetail[],
  sent: { readonly hidden_areas: readonly string[]; readonly hidden_screens: readonly string[] },
): { readonly byName: ReadonlyMap<string, string>; readonly general: readonly string[] } {
  const byName = new Map<string, string>();
  const general: string[] = [];
  for (const detail of details) {
    const field = detail.field ?? '';
    const indexed = /^(hidden_areas|hidden_screens)\[(\d+)\]$/.exec(field);
    if (indexed !== null) {
      const list = indexed[1] === 'hidden_areas' ? sent.hidden_areas : sent.hidden_screens;
      const name = list[Number(indexed[2])];
      if (name !== undefined) {
        byName.set(name, detail.reason);
        continue;
      }
    }
    if (sent.hidden_areas.includes(field) || sent.hidden_screens.includes(field)) {
      byName.set(field, detail.reason);
      continue;
    }
    general.push(detail.reason);
  }
  return { byName, general };
}

export function MenuVisibilityCard() {
  const { t } = useTranslation(['common', 'admin', 'shell']);
  const queryClient = useQueryClient();
  const menu = useUiMenu();
  const choices = useMemo(() => menuChoices(), []);
  const [draftState, setDraftState] = useState<{ base: number; draft: Draft } | null>(null);
  const base = menu.dataUpdatedAt;
  const draft =
    draftState !== null && draftState.base === base ? draftState.draft : draftOf(menu.data);
  const setDraft = (next: Draft): void => {
    setDraftState({ base, draft: next });
  };
  const [saved, setSaved] = useState(false);
  const save = useMutation({
    mutationFn: (update: { hidden_areas: string[]; hidden_screens: string[] }) => putUiMenu(update),
    onSuccess: async () => {
      setSaved(true);
      setDraftState(null);
      await queryClient.invalidateQueries({ queryKey: uiMenuKey });
    },
  });
  const sent = useMemo(() => menuUpdate(draft.areas, draft.screens), [draft.areas, draft.screens]);
  const refusals =
    save.error !== null && isApiError(save.error) && save.error.details.length > 0
      ? refusalsByName(save.error.details, save.variables)
      : null;
  const dirty = (() => {
    const current = draftOf(menu.data);
    const a = menuUpdate(current.areas, current.screens);
    return (
      a.hidden_areas.join(',') !== sent.hidden_areas.join(',') ||
      a.hidden_screens.join(',') !== sent.hidden_screens.join(',')
    );
  })();

  const reason = (name: string) => {
    const code = refusals?.byName.get(name);
    if (code === undefined) {
      return null;
    }
    return (
      <span
        className="admin-error menu-visibility__error"
        role="alert"
        data-testid={`menu-visibility-error-${name}`}
      >
        {code === 'not_hideable'
          ? t('admin:menu.errors.notHideable')
          : code === 'unknown' || code === 'unknown_value' || code === 'invalid_value'
            ? t('admin:menu.errors.unknown')
            : t('admin:menu.errors.other', { reason: code })}
      </span>
    );
  };

  const generalReason = (code: string): string => {
    switch (code) {
      case 'not_hideable':
        return t('admin:menu.errors.listNotHideable');
      case 'invalid_value':
        return t('admin:menu.errors.listInvalid');
      case 'too_many_values':
        return t('admin:menu.errors.tooMany');
      default:
        return t('admin:menu.errors.other', { reason: code });
    }
  };

  const submit = () => {
    setSaved(false);
    save.mutate({ hidden_areas: [...sent.hidden_areas], hidden_screens: [...sent.hidden_screens] });
  };

  // A group, not a <form>: the admin pages keep <form> out of their content so that the collected-
  // text checks (T-UI-005) can treat any form element as injected markup.
  let body;
  if (menu.isPending) {
    body = <LoadingState variant="block" data-testid="menu-visibility-loading" />;
  } else {
    body = (
      <div
        className="menu-visibility"
        role="group"
        aria-label={t('admin:menu.title')}
        data-testid="menu-visibility-form"
      >
        {menu.isError ? (
          <p className="admin-note" data-testid="menu-visibility-unread">
            {t('admin:menu.unread')}
          </p>
        ) : null}
        <div className="menu-visibility__areas">
          {choices.map((choice) => (
            <AreaChoice
              key={choice.area}
              choice={choice}
              areaName={t(AREA_KEYS[choice.area])}
              draft={draft}
              onChange={setDraft}
              reason={reason}
            />
          ))}
        </div>
        {refusals !== null && refusals.general.length > 0 ? (
          <p className="admin-error" role="alert" data-testid="menu-visibility-error-general">
            {[...new Set(refusals.general)].map((code) => generalReason(code)).join(' ')}
          </p>
        ) : save.error !== null && refusals === null ? (
          <ErrorState compact error={errorInfo(save.error)} data-testid="menu-visibility-error" />
        ) : null}
        {saved && !dirty ? (
          <p className="admin-note" role="status" data-testid="menu-visibility-saved">
            {t('admin:menu.saved')}
          </p>
        ) : null}
        <div className="menu-visibility__actions">
          <button
            type="button"
            className="control-button"
            disabled={!dirty || save.isPending}
            onClick={() => {
              setDraftState(null);
              save.reset();
            }}
            data-testid="menu-visibility-reset"
          >
            {t('admin:menu.reset')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={!dirty || save.isPending}
            onClick={submit}
            data-testid="menu-visibility-save"
          >
            {save.isPending ? t('admin:menu.saving') : t('admin:menu.save')}
          </button>
        </div>
      </div>
    );
  }
  return (
    <Card
      title={t('admin:menu.title')}
      description={t('admin:menu.description')}
      data-testid="menu-visibility"
    >
      {body}
    </Card>
  );
}

function AreaChoice({
  choice,
  areaName,
  draft,
  onChange,
  reason,
}: {
  readonly choice: MenuChoiceArea;
  readonly areaName: string;
  readonly draft: Draft;
  readonly onChange: (next: Draft) => void;
  readonly reason: (name: string) => ReactNode;
}) {
  const { t } = useTranslation(['common', 'admin', 'shell']);
  const areaHidden = draft.areas.has(choice.area);
  return (
    <fieldset className="menu-visibility__area" data-testid={`menu-visibility-area-${choice.area}`}>
      <legend>
        <label className="admin-field admin-field--inline">
          <input
            type="checkbox"
            checked={!areaHidden}
            disabled={!choice.hideable}
            onChange={(event) => {
              onChange({
                ...draft,
                areas: toggled(draft.areas, choice.area, !event.target.checked),
              });
            }}
            data-testid={`menu-visibility-area-toggle-${choice.area}`}
          />
          <span className="menu-visibility__area-name">{areaName}</span>
          {choice.hideable ? null : (
            <span className="admin-field__help">{t('admin:menu.alwaysShown')}</span>
          )}
        </label>
        {reason(choice.area)}
      </legend>
      {areaHidden ? (
        <p className="admin-note" data-testid={`menu-visibility-area-hidden-${choice.area}`}>
          {t('admin:menu.areaHidden')}
        </p>
      ) : null}
      <ul className="menu-visibility__screens">
        {choice.screens.map((screen) => (
          <li key={screen.id}>
            <label className="admin-field admin-field--inline">
              <input
                type="checkbox"
                checked={!areaHidden && !draft.screens.has(screen.id)}
                disabled={!screen.hideable || areaHidden}
                onChange={(event) => {
                  onChange({
                    ...draft,
                    screens: toggled(draft.screens, screen.id, !event.target.checked),
                  });
                }}
                data-testid={`menu-visibility-screen-${screen.id}`}
              />
              <span>{t(`shell:screen.${screen.label}`)}</span>
              {screen.beta ? (
                <span className="side-menu__beta menu-visibility__beta">
                  {t('shell:menu.beta')}
                </span>
              ) : null}
              {screen.hideable ? null : (
                <span className="admin-field__help">{t('admin:menu.alwaysShown')}</span>
              )}
            </label>
            {reason(screen.id)}
          </li>
        ))}
      </ul>
    </fieldset>
  );
}
