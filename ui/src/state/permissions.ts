// SPDX-License-Identifier: Apache-2.0
//
// UI permission keys (docs/15 §11 "권한 모델", docs/14 §7.1 role matrix). Menus and buttons are
// hidden in advance with useCan(permission); the server enforces every operation regardless
// (x-argos-role, 403). /auth/me returns the role and the granted extra permissions (`pii.view`,
// per administrator, C-106 (6)); the role-derived keys below mirror the docs/14 §7.1 table.
import { roleAtLeast, useAuthStore, type AppAccess, type Role } from './authStore';

/** Keys whose minimum role decides (docs/14 §7.1). */
const ROLE_PERMISSIONS = {
  // Viewer: every query screen and CSV export.
  view: 'viewer',
  'csv.export': 'viewer',
  // Operator.
  'commands.thread-dump': 'operator',
  'commands.thread-stack': 'operator',
  'commands.self-diagnosis': 'operator',
  'commands.loaded-classes': 'operator',
  // The steps of a running transaction so far (ADR-0011 C-319, docs/14 §7.1).
  'commands.active-profile': 'operator',
  // Profiling sessions of an instance (ADR-0010 C-279 (6)): operators read them.
  'profiling.view': 'operator',
  // The body of a JVM crash report (stack, VM arguments; ADR-0010 C-282 (2)).
  'crashes.view-body': 'operator',
  'events.create': 'operator',
  'alerts.rules.edit': 'operator',
  'alerts.ack': 'operator',
  // Report schedules (ADR-0010 C-275 (7)): viewers read them, operators change them.
  'reports.schedules.edit': 'operator',
  // SLOs and their burn-rate alert rules (ADR-0010 C-285 (9)): viewers read, operators change.
  'slos.edit': 'operator',
  // Saved topology maps and their layout, and the facility views (sites, rooms, racks, mounted
  // items, CSV import; ADR-0011 C-322): viewers read them, operators change them.
  'topology.edit': 'operator',
  'facility.edit': 'operator',
  // Incidents (ADR-0010 C-285 (8)): operators declare, change, write notes and link alerts.
  'incidents.manage': 'operator',
  'instances.archive': 'operator',
  'config.view-effective': 'operator',
  'storage.view': 'operator',
  'admin.view': 'operator',
  // Administrator.
  'commands.env-dump': 'admin',
  'commands.config-reload': 'admin',
  // Diagnostic commands that load the JVM (C-279 (5)).
  'commands.heap-histogram': 'admin',
  'commands.gc-run': 'admin',
  // Heap dumps hold every value in memory (ADR-0010 C-282 (3), SEC-94).
  'commands.heap-dump': 'admin',
  // Starting and stopping a profiling session changes bytecode (C-279 (6)).
  'profiling.manage': 'admin',
  'channels.edit-url': 'admin',
  'apps.manage': 'admin',
  'tokens.manage': 'admin',
  'config.push': 'admin',
  'kill-switch': 'admin',
  'users.manage': 'admin',
  'audit.read': 'admin',
  'privacy.delete': 'admin',
  // Database monitoring targets (ADR-0011 C-295 (4)): listing, registering, changing, testing and
  // removing them (Administration > Database monitoring).
  'integrations.manage': 'admin',
  // Network devices (ADR-0011 C-307): registering devices, SNMP credentials, discovery ranges, the
  // trap listener and overrides, interface overrides, profile reload (Administration > Network).
  'network.manage': 'admin',
  // Deleting an incident with its notes and links (C-285 (8)).
  'incidents.delete': 'admin',
} as const satisfies Record<string, Role>;

/** Keys granted individually by the server (`permissions` of /auth/me). */
const GRANTED_PERMISSIONS = ['pii.view'] as const;

/**
 * Keys that need the `all` application scope besides their minimum role (ADR-0010 C-276): global
 * objects of no single application. A `listed` user does not see these menus and buttons; the
 * server answers 403 `app_access: all_required` regardless.
 */
const ALL_APPS_PERMISSIONS = {
  // Notification policies and inhibition rules (C-274): read by viewers, changed by operators.
  'alerts.routing.view': 'viewer',
  // Reports and report schedules of all applications (C-275).
  'reports.all-apps': 'viewer',
  // Server self rules (target type server).
  'alerts.rules.server': 'operator',
} as const satisfies Record<string, Role>;

export type Permission =
  | keyof typeof ROLE_PERMISSIONS
  | keyof typeof ALL_APPS_PERMISSIONS
  | (typeof GRANTED_PERMISSIONS)[number];

/** Whether the scope sees every application (unknown counts as all: the server decides). */
export function seesAllApps(appAccess: AppAccess | null | undefined): boolean {
  return appAccess === null || appAccess === undefined || appAccess.scope === 'all';
}

/** Pure form of useCan for loaders and tests. */
export function can(
  permission: Permission,
  role: Role | null,
  granted: readonly string[],
  appAccess?: AppAccess | null,
): boolean {
  if (permission in ALL_APPS_PERMISSIONS) {
    const minimum = ALL_APPS_PERMISSIONS[permission as keyof typeof ALL_APPS_PERMISSIONS];
    return roleAtLeast(role, minimum) && seesAllApps(appAccess);
  }
  if ((GRANTED_PERMISSIONS as readonly string[]).includes(permission)) {
    // pii.view needs the grant and the administrator role (docs/14 §7.1: admin + pii.view).
    return granted.includes(permission) && roleAtLeast(role, 'admin');
  }
  const minimum = ROLE_PERMISSIONS[permission as keyof typeof ROLE_PERMISSIONS];
  return roleAtLeast(role, minimum);
}

/** True when the logged-in user holds the permission (docs/15 §11). */
export function useCan(permission: Permission): boolean {
  const role = useAuthStore((s) => s.role);
  const granted = useAuthStore((s) => s.permissions);
  const appAccess = useAuthStore((s) => s.appAccess);
  return can(permission, role, granted, appAccess);
}

/** The user's application scope (ADR-0010 C-276). */
export function useAppAccess(): AppAccess {
  return useAuthStore((s) => s.appAccess);
}
