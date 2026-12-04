// SPDX-License-Identifier: Apache-2.0
//
// The short name of a JDBC target (docs/14 DbTarget: name, host, target): the data source name
// when the agent knows it, else the host and database of the URL without the `jdbc:<vendor>://`
// scheme and without its parameters ("db-1:5432/shop"), else the URL itself. Screens show this
// short name and keep the full URL in a tooltip. The result is still collected data (Untrusted).
import { untrusted, type Untrusted } from '../api/untrusted';

/** The JDBC URL without its scheme and parameters: "jdbc:postgresql://db:5432/shop?ssl=1" → "db:5432/shop". */
export function shortJdbcUrl(url: string): string {
  let rest = url.trim();
  if (rest.toLowerCase().startsWith('jdbc:')) {
    rest = rest.slice('jdbc:'.length);
  }
  const slashes = rest.indexOf('://');
  const at = rest.lastIndexOf('@');
  if (slashes !== -1) {
    rest = rest.slice(slashes + 3);
  } else if (at !== -1) {
    // Oracle thin: "oracle:thin:@//host:1521/svc" or "oracle:thin:@host:1521:SID".
    rest = rest.slice(at + 1).replace(/^\/\//, '');
  } else {
    // "h2:mem:testdb", "sqlite:/data/app.db": drop the vendor.
    const colon = rest.indexOf(':');
    rest = colon === -1 ? rest : rest.slice(colon + 1);
  }
  // SQL Server keeps the database in a parameter: "host:1433;databaseName=shop".
  const semicolon = rest.indexOf(';');
  if (semicolon !== -1) {
    const database = /(?:^|;)\s*database(?:Name)?\s*=\s*([^;]+)/i.exec(rest.slice(semicolon))?.[1];
    rest = rest.slice(0, semicolon) + (database === undefined ? '' : `/${database.trim()}`);
  }
  // Credentials before the host and parameters after the path are never part of the name.
  rest = rest.replace(/^[^/@]*@/, '');
  const query = rest.search(/[?#]/);
  if (query !== -1) {
    rest = rest.slice(0, query);
  }
  rest = rest.replace(/\/+$/, '');
  return rest === '' ? url : rest;
}

export interface DbTargetLike {
  readonly name?: Untrusted | string | null;
  readonly host?: Untrusted | string | null;
  readonly target: Untrusted | string;
}

/** name ?? the URL's host and database ?? the URL (still Untrusted). */
export function dbTargetLabel(db: DbTargetLike): Untrusted {
  if (db.name !== null && db.name !== undefined && db.name.trim() !== '') {
    return untrusted(db.name);
  }
  return untrusted(shortJdbcUrl(db.target));
}
