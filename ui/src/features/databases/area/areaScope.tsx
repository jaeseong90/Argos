// SPDX-License-Identifier: Apache-2.0
//
// The scope of the Database Monitoring area screens (docs/26 §2.1, ADR-0011 C-326): engine, tag,
// calling application, cluster and one database from the URL, the team from the shell's team
// filter. The same keys on the overview, the live sessions and the queries screens, so a scope
// carries between them; one database in scope offers its detail screen. The server reads only the
// monitored databases the user may see (SEC-134): the screens draw what it answers.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DbmFleetScope } from '../../../api/dbmFleet';
import type { Untrusted } from '../../../api/untrusted';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { useApps } from '../../../routes/TopBar';
import { useTeamFilter } from '../../../state/teamFilter';
import { databasePath } from '../dbm/paths';

/** The engines of the scope filter (the server's DbmFleetScope.ENGINES). */
export const AREA_ENGINES = ['postgresql', 'mysql', 'sqlserver', 'oracle', 'other'] as const;

/** The URL keys of the scope (DatabaseAreaScopeQ). */
export interface AreaScopeState {
  readonly vendor: 'all' | (typeof AREA_ENGINES)[number];
  readonly tag?: Untrusted | undefined;
  readonly caller?: string | undefined;
  readonly cluster?: string | undefined;
  readonly db?: string | undefined;
}

/** The URL tag `key=value` as the API's `key:value` (null when it is not a tag). */
export function tagParam(tag: string | undefined): string | null {
  if (tag === undefined) {
    return null;
  }
  const eq = tag.indexOf('=');
  if (eq <= 0) {
    return null;
  }
  return `${tag.slice(0, eq)}:${tag.slice(eq + 1)}`;
}

/** The API scope of the URL state and the team filter. */
export function areaScopeOf(state: AreaScopeState, team: string | undefined): DbmFleetScope {
  const tag = tagParam(state.tag === undefined ? undefined : String(state.tag));
  return {
    ...(state.vendor === 'all' ? {} : { engine: [state.vendor] }),
    ...(tag === null ? {} : { tag: [tag] }),
    ...(team === undefined ? {} : { team }),
    ...(state.caller === undefined ? {} : { caller: Number(state.caller) }),
    ...(state.cluster === undefined ? {} : { cluster: state.cluster }),
    ...(state.db === undefined ? {} : { db: [state.db] }),
  };
}

/** The scope of the screen: the URL keys and the shell's team filter, once the teams are known. */
export function useAreaScope(state: AreaScopeState): {
  readonly scope: DbmFleetScope;
  readonly ready: boolean;
} {
  const team = useTeamFilter();
  const { vendor, tag, caller, cluster, db } = state;
  const scope = useMemo(
    () => areaScopeOf({ vendor, tag, caller, cluster, db }, team.param),
    [vendor, tag, caller, cluster, db, team.param],
  );
  return { scope, ready: team.ready };
}

/**
 * The scope bar: engine and calling application pickers, the tag, cluster and database chips of
 * the URL (each removable), and the link to the one database's own screen.
 */
export function AreaScopeBar({
  state,
  set,
  db,
  'data-testid': testId = 'db-area-scope',
}: {
  readonly state: AreaScopeState;
  readonly set: (next: Partial<AreaScopeState>) => void;
  /** The scoped database's row when the screen has it (its name is shown as text). */
  readonly db?: { readonly name: Untrusted } | null;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'databases', 'dbm']);
  const { apps } = useApps();
  const callerOptions = useMemo(
    () => [
      { value: '', label: t('dbm:area.scope.callerAll') },
      ...apps
        .slice()
        .sort((a, b) => String(a.name).localeCompare(String(b.name)))
        .map((app) => ({
          value: String(app.app_id),
          label: <SafeText value={app.name} />,
          search: String(app.name).toLowerCase(),
        })),
    ],
    [apps, t],
  );
  return (
    <div
      className="db-area-scope"
      role="group"
      aria-label={t('dbm:area.scope.label')}
      data-testid={testId}
    >
      <Select<string>
        ariaLabel={t('dbm:area.scope.engine')}
        value={state.vendor}
        options={[
          { value: 'all', label: t('dbm:area.scope.engineAll') },
          ...AREA_ENGINES.map((e) => ({ value: e, label: t(`databases:vendor.${e}`) })),
        ]}
        width="md"
        onChange={(next) => {
          set({ vendor: next as AreaScopeState['vendor'] });
        }}
        data-testid="db-area-engine"
      />
      <Select<string>
        ariaLabel={t('dbm:area.scope.caller')}
        value={state.caller ?? ''}
        options={callerOptions}
        width="md"
        searchable
        onChange={(next) => {
          set({ caller: next === '' ? undefined : next });
        }}
        data-testid="db-area-caller"
      />
      {state.tag !== undefined && (
        <span className="pill pill--info db-area-chip" data-testid="db-area-tag">
          {t('dbm:area.scope.tag')} <SafeText value={state.tag} />
          <button
            type="button"
            className="db-area-chip__clear"
            aria-label={t('dbm:area.scope.clearTag')}
            onClick={() => {
              set({ tag: undefined });
            }}
          />
        </span>
      )}
      {state.cluster !== undefined && (
        <span className="pill pill--info db-area-chip" data-testid="db-area-cluster">
          {t('dbm:area.scope.cluster')}
          <Link to={databasePath(state.cluster)}>{state.cluster}</Link>
          <button
            type="button"
            className="db-area-chip__clear"
            aria-label={t('dbm:area.scope.clearCluster')}
            onClick={() => {
              set({ cluster: undefined });
            }}
          />
        </span>
      )}
      {state.db !== undefined && (
        <span className="pill pill--info db-area-chip" data-testid="db-area-db">
          {t('dbm:area.scope.db')}{' '}
          {db === null || db === undefined ? state.db : <SafeText value={db.name} />}
          <Link to={databasePath(state.db)} data-testid="db-area-db-open">
            {t('dbm:area.scope.openDb')}
          </Link>
          <button
            type="button"
            className="db-area-chip__clear"
            aria-label={t('dbm:area.scope.clearDb')}
            onClick={() => {
              set({ db: undefined });
            }}
          />
        </span>
      )}
    </div>
  );
}
