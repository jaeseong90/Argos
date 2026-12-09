// SPDX-License-Identifier: Apache-2.0
//
// Paths of the database area pages (docs/21 §8, ADR-0011 C-306), kept apart from the page modules
// so a link to a query or a sample does not pull the tab graph into the linking route.

/** The query detail page of one normalized query of a database. */
export function databaseQueryPath(entityId: string, signature: string): string {
  return `/databases/${encodeURIComponent(entityId)}/queries/${encodeURIComponent(signature)}`;
}

/** The sample detail page of one session sample of a database. */
export function databaseSamplePath(entityId: string, sessionId: string): string {
  return `/databases/${encodeURIComponent(entityId)}/samples/${encodeURIComponent(sessionId)}`;
}

/** The database page, with a tab selected. */
export function databasePath(entityId: string): string {
  return `/databases/${encodeURIComponent(entityId)}`;
}

/** `href` with one more query parameter. */
export function withParam(href: string, key: string, value: string): string {
  return `${href}${href.includes('?') ? '&' : '?'}${key}=${encodeURIComponent(value)}`;
}
