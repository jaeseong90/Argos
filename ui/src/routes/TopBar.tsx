// SPDX-License-Identifier: Apache-2.0
//
// Top bar of the shell (docs/15 §3.2): the team filter, the area's entity selector and the
// environment selector, the global time range picker with live toggle, the kind filter, global
// search (Ctrl/Cmd+K), the firing-alerts badge and the account menu. The controls are the shared
// components (src/components); this file connects them to the URL state (useUrlState,
// useTimeRange). Icons are 16px line icons (NavIcon, docs/15 §13.1: no emoji).
// The entity selector follows the area of the screen (ADR-0011 C-293, routes/areas.ts): the
// application in APM and on every application route ("All applications" on the APM's global
// routes), the database instance in Databases, none in the other areas; environment, team and
// time stay global. The environment is named once, by the environment select.
// A screen lists the scope controls it does not use (ScreenDef.unusedControls: account, settings,
// administration): they are shown disabled with a tooltip that says why (UI review round 3). The
// search box grows to 420 px and the bell and account sit at the right edge; the account menu
// also opens About and the open-source licences.
import { useQuery } from '@tanstack/react-query';
import { useMemo, useRef, useState, type ReactElement, type SubmitEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { countFiringAlerts, getApp, listApps, type App } from '../api/apps';
import { isApiError } from '../api/errors';
import { queryKeys } from '../api/queryKeys';
import { untrusted } from '../api/untrusted';
import { AppSelect } from '../components/AppSelect';
import { BrandMark } from '../components/BrandMark';
import { EnvSelect } from '../components/EnvSelect';
import { Hint } from '../components/Hint';
import { KindFilter } from '../components/KindFilter';
import { NavIcon } from '../components/NavIcon';
import { Popup } from '../components/Popup';
import { TeamSelect } from '../components/TeamSelect';
import { ThemeSwitch } from '../components/ThemeSwitch';
import { TimeRangePicker, type TimeRangeValue } from '../components/TimeRangePicker';
import { AlertSoundButton } from '../features/alerts/sound';
import { useLogout } from '../features/auth/session';
import { IncidentsBadge } from '../features/incidents/IncidentsBadge';
import { supportedLanguages } from '../i18n';
import { useLanguage } from '../i18n/useLanguage';
import { useStaleSeconds } from '../realtime/hooks';
import { useAuthStore } from '../state/authStore';
import { readRecentApps, rememberRecentApp } from '../state/preferences';
import { useTeamFilter } from '../state/teamFilter';
import { batchAvailable, useUiStore } from '../state/uiStore';
import {
  carriedState,
  defaultState,
  PRESETS,
  SearchQ,
  writeQuery,
  type CommonState,
  type Kind,
  type RelativeRange,
} from '../state/urlState';
import { useTimeRange } from '../state/useTimeRange';
import { useUrlState } from '../state/useUrlState';

import { entitySelectorOf, type EntitySelector } from './areas';
import { DatabasePicker } from './DatabasePicker';
import { screenForAppSwitch, useAppId, useCarriedNavigation, useCurrentScreen } from './navigation';
import { screenById, type ScopeControl } from './screens';

/** id of the search input; Ctrl/Cmd+K focuses it (docs/15 §13). */
export const GLOBAL_SEARCH_ID = 'argos-global-search';

const ROLE_KEYS = {
  viewer: 'shell:role.viewer',
  operator: 'shell:role.operator',
  admin: 'shell:role.admin',
} as const;
const LANGUAGE_LABEL_KEYS = { en: 'language.en', ko: 'language.ko' } as const;

/** Applications for the selectors (cached for a minute). */
export function useApps(): { apps: readonly App[]; loading: boolean } {
  const query = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  return { apps: query.data?.data ?? [], loading: query.isPending };
}

function isPreset(range: string): range is RelativeRange {
  return (PRESETS as readonly string[]).includes(range);
}

/**
 * A scope control the current screen does not use: disabled, with a tooltip (and the same sentence
 * for screen readers) that says it does not apply here.
 */
function ScopeOff({
  control,
  off,
  children,
}: {
  readonly control: ScopeControl;
  readonly off: boolean;
  readonly children: ReactElement;
}) {
  const { t } = useTranslation(['common', 'shell']);
  if (!off) {
    return children;
  }
  const reason = {
    app: t('shell:topbar.scopeOff.app'),
    env: t('shell:topbar.scopeOff.env'),
    time: t('shell:topbar.scopeOff.time'),
    kind: t('shell:topbar.scopeOff.kind'),
  }[control];
  return (
    <Hint title={reason} placement="bottom">
      <span className="topbar__scope-off" data-testid="topbar-scope-off" data-control={control}>
        {children}
        <span className="visually-hidden">{reason}</span>
      </span>
    </Hint>
  );
}

/** The global time range picker (docs/15 §5, §6.5). */
export function GlobalTimeRange({
  liveAvailable,
  disabled = false,
}: {
  readonly liveAvailable: boolean;
  readonly disabled?: boolean;
}) {
  const time = useTimeRange();
  // The picker shows presets and absolute ranges; a relative length that is not a preset (after
  // zoom + "now") is shown with its current bounds.
  const value: TimeRangeValue =
    time.range.kind === 'absolute'
      ? time.range
      : isPreset(time.range.range)
        ? { kind: 'relative', range: time.range.range }
        : { kind: 'absolute', from: time.resolved.from, to: time.resolved.to };
  return (
    <TimeRangePicker
      value={value}
      resolved={time.resolved}
      live={time.live}
      liveAvailable={liveAvailable}
      showLiveResume={time.resumeAvailable}
      disabled={disabled}
      onPreset={(range) => {
        time.dispatch({ type: 'preset', range });
      }}
      onAbsolute={(from, to) => {
        time.dispatch({ type: 'absolute', from, to });
      }}
      onShift={(direction) => {
        time.dispatch({ type: direction < 0 ? 'prev' : 'next' });
      }}
      onZoom={(direction) => {
        time.dispatch({ type: direction === 'in' ? 'zoomIn' : 'zoomOut' });
      }}
      onNow={() => {
        time.dispatch({ type: 'now' });
      }}
      onLiveChange={(live) => {
        time.dispatch({ type: 'setLive', live });
      }}
      onLiveResume={() => {
        time.dispatch({ type: 'resume' });
      }}
    />
  );
}

/**
 * "No updates for N s" while realtime is silent for more than 10 s (docs/15 §5, §10). The visible
 * counter changes every second, so it is hidden from assistive technology; the always-present
 * live region next to it holds one fixed sentence while the badge is shown (announced once when
 * updates stop) and is empty otherwise.
 */
export function StaleBadge() {
  const { t } = useTranslation(['common', 'shell']);
  const seconds = useStaleSeconds();
  return (
    <>
      <span className="visually-hidden" role="status">
        {seconds !== null && t('shell:realtime.staleAnnounce')}
      </span>
      {seconds !== null && (
        <span
          className="stale-badge"
          title={t('shell:realtime.staleTitle', { count: seconds })}
          data-testid="ws-stale-badge"
        >
          <span aria-hidden="true">{t('shell:realtime.stale', { count: seconds })}</span>
        </span>
      )}
    </>
  );
}

const CONTEXT_LABEL_KEYS = {
  app: 'shell:topbar.context',
  database: 'shell:topbar.contextDatabase',
  none: 'shell:topbar.contextEnv',
} as const;

function ScopeContext({
  unused,
  selector,
}: {
  /** Scope controls the current screen does not use. */
  readonly unused: ReadonlySet<ScopeControl>;
  /** The area's entity selector (C-293). */
  readonly selector: EntitySelector;
}) {
  const { t } = useTranslation(['common', 'shell']);
  const navigate = useNavigate();
  const appId = useAppId();
  const screen = useCurrentScreen();
  const { apps, loading } = useApps();
  const { state, set } = useUrlState();
  const { hrefFor } = useCarriedNavigation();
  const [recent, setRecent] = useState<number[]>(readRecentApps);
  const current = apps.find((app) => app.app_id === appId) ?? null;
  // The team filter narrows the choices (ADR-0010 C-284 (3)); the open application stays listed.
  const team = useTeamFilter();
  const teamApps = team.appIds;
  const choices = useMemo(
    () =>
      teamApps === null
        ? apps
        : apps.filter((app) => teamApps.has(app.app_id) || app.app_id === appId),
    [apps, teamApps, appId],
  );

  const switchApp = (target: number): void => {
    setRecent(rememberRecentApp(target));
    void navigate(hrefFor(screenForAppSwitch(screen), target));
  };
  // "All applications" from an application route: the overview of every application.
  const showAllApps = (): void => {
    if (appId !== null) {
      void navigate(hrefFor(screenById('overview')));
    }
  };

  const envs: readonly string[] = useMemo(() => {
    if (current === null) {
      return [...new Set(apps.map((app) => app.env))];
    }
    // On an app route the environment selector moves to the same-named app of another env.
    return apps.filter((app) => app.name === current.name).map((app) => app.env);
  }, [apps, current]);

  const changeEnv = (env: string | null): void => {
    if (current === null) {
      set({ env: env === null ? undefined : untrusted(env) }, { replace: false });
      return;
    }
    const target = apps.find((app) => app.name === current.name && app.env === env);
    if (target !== undefined && target.app_id !== current.app_id) {
      switchApp(target.app_id);
    }
  };

  // EnvSelect renders every name through SafeText; the names are passed as plain strings.
  const envValue: string | null = current !== null ? current.env : (state.env ?? null);
  return (
    <div
      className={
        selector === null ? 'topbar__context topbar__context--no-entity' : 'topbar__context'
      }
      role="group"
      aria-label={t(CONTEXT_LABEL_KEYS[selector ?? 'none'])}
      data-entity-selector={selector ?? 'none'}
      data-testid="topbar-context"
    >
      {/*
        docs/15 §3.2, ADR-0010 C-271: on the APM's global routes the selector shows "All
        applications" and choosing an application opens its dashboard; on an application route
        "All applications" returns to the overview. The chosen name carries no environment: the
        environment select next to it names it, enabled even when the application has one
        environment. The Databases area puts the database selector in the same place (C-293).
      */}
      <TeamSelect data-testid="topbar-team-select" />
      {selector === 'app' && (
        <ScopeOff control="app" off={unused.has('app')}>
          <AppSelect
            apps={choices}
            value={appId}
            onChange={switchApp}
            recentAppIds={recent}
            loading={loading}
            disabled={unused.has('app')}
            allLabel={t('component.appSelect.all')}
            onAll={showAllApps}
          />
        </ScopeOff>
      )}
      {selector === 'database' && <DatabasePicker />}
      <ScopeOff control="env" off={unused.has('env')}>
        <EnvSelect
          envs={envs}
          value={envValue}
          onChange={changeEnv}
          allowAll={current === null}
          disabled={unused.has('env')}
        />
      </ScopeOff>
      {appId !== null && current === null && !loading && (
        <span className="visually-hidden">{t('shell:topbar.app.globalHint')}</span>
      )}
    </div>
  );
}

/** `/search?...&q=...` in canonical form, carrying the global keys (docs/15 §9.12). */
export function searchHref(text: string, state: Partial<CommonState>): string {
  const query = writeQuery(SearchQ, {
    ...defaultState(SearchQ),
    ...carriedState(state),
    q: untrusted(text),
  });
  return query === '' ? '/search' : `/search?${query}`;
}

function GlobalSearch() {
  const { t } = useTranslation(['common', 'shell']);
  const navigate = useNavigate();
  const { state } = useUrlState();
  const [text, setText] = useState('');
  const submit = (event: SubmitEvent<HTMLFormElement>): void => {
    event.preventDefault();
    const q = text.trim();
    if (q === '') {
      return;
    }
    void navigate(searchHref(q, state));
  };
  return (
    <form role="search" className="global-search" onSubmit={submit}>
      <label htmlFor={GLOBAL_SEARCH_ID} className="visually-hidden">
        {t('shell:topbar.search.label')}
      </label>
      <input
        id={GLOBAL_SEARCH_ID}
        type="search"
        className="global-search__input"
        placeholder={t('shell:topbar.search.placeholder')}
        title={t('shell:topbar.search.hint')}
        aria-keyshortcuts="Control+K Meta+K"
        maxLength={1024}
        value={text}
        onChange={(e) => {
          setText(e.target.value);
        }}
        data-testid="global-search"
      />
      <kbd className="global-search__kbd" aria-hidden="true">
        {t('shell:topbar.search.shortcut')}
      </kbd>
    </form>
  );
}

function AlertsBadge() {
  const { t } = useTranslation(['common', 'shell']);
  const { state } = useUrlState();
  const env = state.env ?? null;
  const query = useQuery({
    queryKey: queryKeys.alerts.firingCount(env),
    queryFn: () => countFiringAlerts(env ?? undefined),
    refetchInterval: 30_000,
    staleTime: 10_000,
  });
  // The badge is hidden when the API is missing (404) or not allowed (docs/15 §3.2).
  if (
    query.isError &&
    isApiError(query.error) &&
    (query.error.status === 404 || query.error.status === 403)
  ) {
    return null;
  }
  const count = query.data ?? 0;
  const label = t('shell:topbar.alerts.count', { count });
  // The wrapper's box holds the link and its number bubble (which overflows the link at the top
  // right): visual tests mask this box, so the live count never reaches a baseline (ADR-0010
  // C-227 (2)). Padding grows the box over the bubble; the equal negative margin keeps the layout.
  return (
    <span className="alerts-badge-area" data-testid="alerts-badge-area" style={BADGE_AREA_STYLE}>
      <Link
        to="/alerts?state=firing"
        className="alerts-badge"
        aria-label={label}
        title={label}
        data-testid="alerts-badge"
        data-count={count}
      >
        <span className="alerts-badge__icon" aria-hidden="true">
          <NavIcon name="bell" />
        </span>
        {count > 0 && <span className="alerts-badge__count">{count}</span>}
      </Link>
    </span>
  );
}

/**
 * The badge area box: the bubble (.alerts-badge__count, shell.css) sits 2px above and 4px right
 * of the link, so the box extends by that much on those sides.
 */
const BADGE_AREA_STYLE = {
  display: 'inline-flex',
  flex: '0 0 auto',
  padding: '2px 4px 0 0',
  margin: '-2px -4px 0 0',
} as const;

function AccountMenu() {
  const { t } = useTranslation(['common', 'shell']);
  const [open, setOpen] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const role = useAuthStore((s) => s.role);
  const appAccess = useAuthStore((s) => s.appAccess);
  const { language, setLanguage } = useLanguage();
  const logout = useLogout();
  const { hrefFor } = useCarriedNavigation();
  const navigate = useNavigate();
  const roleText = role === null ? t('shell:role.none') : t(ROLE_KEYS[role]);
  return (
    <span className="account-menu">
      <button
        ref={trigger}
        type="button"
        className="account-menu__trigger"
        // The panel mixes the role text, a link, the language select, the theme switch and logout:
        // a dialog, not a menu (the popup role and aria-haspopup must agree).
        aria-haspopup="dialog"
        aria-expanded={open}
        aria-label={t('shell:topbar.account.label')}
        onClick={() => {
          setOpen((v) => !v);
        }}
        data-testid="account-menu"
      >
        <span className="account-menu__icon" aria-hidden="true">
          <NavIcon name="account" />
        </span>
      </button>
      <Popup
        open={open}
        onClose={() => {
          setOpen(false);
        }}
        label={t('shell:topbar.account.label')}
        triggerRef={trigger}
        align="end"
        role="dialog"
        className="account-menu__panel"
      >
        <p className="account-menu__role" data-testid="account-menu-role">
          {t('shell:topbar.account.role', { role: roleText })}
        </p>
        <p className="account-menu__role" data-testid="account-menu-app-access">
          {appAccess.scope === 'all'
            ? t('shell:topbar.account.appsAll')
            : t('shell:topbar.account.appsListed', {
                count: appAccess.apps.length + appAccess.groups.length,
              })}
        </p>
        <button
          type="button"
          className="account-menu__item"
          onClick={() => {
            setOpen(false);
            void navigate(hrefFor(screenById('account')));
          }}
          data-testid="account-menu-page"
        >
          {t('shell:topbar.account.page')}
        </button>
        {/* About and the licences moved here from the side menu (UI review round 3). */}
        <button
          type="button"
          className="account-menu__item"
          onClick={() => {
            setOpen(false);
            void navigate(hrefFor(screenById('about')));
          }}
          data-testid="account-menu-about"
        >
          {t('shell:screen.about')}
        </button>
        <button
          type="button"
          className="account-menu__item"
          onClick={() => {
            setOpen(false);
            void navigate(hrefFor(screenById('licenses')));
          }}
          data-testid="account-menu-licenses"
        >
          {t('shell:screen.licenses')}
        </button>
        <label className="account-menu__language">
          <span>{t('shell:topbar.account.language')}</span>
          <select
            value={language}
            onChange={(e) => {
              const next = e.target.value;
              if (next === 'en' || next === 'ko') {
                setLanguage(next);
              }
            }}
            data-testid="language-select"
          >
            {supportedLanguages.map((code) => (
              <option key={code} value={code} lang={code}>
                {t(LANGUAGE_LABEL_KEYS[code])}
              </option>
            ))}
          </select>
        </label>
        {/* Colour theme (ADR-0010 C-271): applies at once, kept in this browser. */}
        <div className="account-menu__theme">
          <span aria-hidden="true">{t('shell:topbar.account.theme')}</span>
          <ThemeSwitch
            ariaLabel={t('shell:topbar.account.theme')}
            dense
            data-testid="account-menu-theme"
          />
        </div>
        <button
          type="button"
          className="account-menu__item"
          onClick={() => {
            setOpen(false);
            void logout();
          }}
          data-testid="logout"
        >
          {t('shell:topbar.account.logout')}
        </button>
      </Popup>
    </span>
  );
}

/**
 * False when the current application recorded no batch job in the last 7 days (`kinds` of
 * GET /apps/{appId}, ADR-0010 C-205 (4), C-191 (2), docs/15 §3.2); true on global routes, while it
 * loads and when the server could not say (kinds null: unknown is not "none"). The same query as
 * AppLayout's, so it costs no extra request.
 */
function useBatchAvailable(): boolean {
  const appId = useAppId();
  const app = useQuery({
    queryKey: queryKeys.apps.detail(appId ?? 0),
    queryFn: () => getApp(appId ?? 0),
    enabled: appId !== null,
    staleTime: 60_000,
    retry: false,
  });
  const kinds = appId === null ? null : (app.data?.kinds ?? null);
  // The active screen adds the kinds of its live snapshot (C-225 (7)).
  const snapshot = useUiStore((ui) => ui.snapshotKinds);
  const live = snapshot !== null && snapshot.appId === appId ? snapshot.kinds : null;
  return batchAvailable(kinds, live);
}

export function TopBar() {
  const { t } = useTranslation(['common', 'shell']);
  const screen = useCurrentScreen();
  const { state, set } = useUrlState();
  const { hrefFor } = useCarriedNavigation();
  const batchAvailable = useBatchAvailable();
  const unused: ReadonlySet<ScopeControl> = new Set(screen?.unusedControls ?? []);
  const routeAppId = useAppId();
  const selector = entitySelectorOf(screen, routeAppId);
  return (
    <header
      className="argos-shell__topbar topbar"
      data-testid="topbar"
      aria-label={t('shell:topbar.label')}
    >
      <Link
        className="topbar__brand"
        to={hrefFor(screenById('overview'))}
        aria-label={t('shell:topbar.home')}
      >
        <BrandMark className="topbar__brand-mark" />
        <span className="topbar__brand-name">{t('app.name')}</span>
      </Link>
      <ScopeContext unused={unused} selector={selector} />
      <ScopeOff control="time" off={unused.has('time')}>
        <GlobalTimeRange liveAvailable={screen?.live === true} disabled={unused.has('time')} />
      </ScopeOff>
      <StaleBadge />
      <ScopeOff control="kind" off={unused.has('kind')}>
        <KindFilter
          value={state.kind}
          onChange={(kind: Kind) => {
            set({ kind }, { replace: false });
          }}
          batchAvailable={batchAvailable}
          disabled={unused.has('kind')}
        />
      </ScopeOff>
      <GlobalSearch />
      <IncidentsBadge />
      <AlertsBadge />
      {/* This device's alert sound mute and the "click to enable sound" pill (C-313). */}
      <AlertSoundButton />
      <AccountMenu />
    </header>
  );
}
