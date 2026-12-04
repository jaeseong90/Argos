// SPDX-License-Identifier: Apache-2.0
//
// Short names of the database and external host nodes (docs/15 §9.15, ADR-0010 C-271): a node is
// a fixed-width card, so its name is the part people recognise, without the scheme. A database is
// "host:port/db" of its JDBC URL (utils/dbTarget), an external host its host and port without
// "https://" (a web scheme, which most hosts have, says nothing). Another scheme stays, so that a
// Redis or Kafka node reads "redis://cache:6379" or "kafka://broker:9092" (ADR-0010 C-279 A). A name longer than the card drops the port first and then loses its middle, keeping
// the start of the host and the database (or the end of the host): "db-app-01-ro/main",
// "api-10.partn…example.com". The full name stays in the tooltip and the side panel. The result is
// still collected data (Untrusted): it renders through SafeText.
import { untrusted, type Untrusted } from '../../../api/untrusted';
import { unresolvedNameId } from '../../../components/UnresolvedName';
import { shortJdbcUrl } from '../../../utils/dbTarget';

/** Characters of a node name that fit the card at the normal zoom (mono 12-13px, 160px). */
export const NODE_NAME_MAX = 22;

const ELLIPSIS = '…';

/** The characters (code points) of a name: an ASCII host or URL in practice. */
export function chars(text: string): string[] {
  return Array.from(text);
}

/**
 * The host (and port and path) of a URL-like name without its web scheme: "https://a:443" →
 * "a:443". Other schemes (redis://, kafka://) are kept: they tell what the host is.
 */
export function withoutScheme(name: string): string {
  const match = /^(?:https?|wss?):\/\/(.+)$/i.exec(name.trim());
  return match === null ? name.trim() : (match[1] ?? name).replace(/\/+$/, '');
}

/** `text` cut in the middle to at most `max` characters: head, "…", tail (tail ≈ a third). */
export function middleEllipsis(text: string, max: number = NODE_NAME_MAX): string {
  const all = chars(text);
  if (all.length <= max) {
    return text;
  }
  const tail = Math.max(1, Math.floor((max - 1) / 3));
  const head = Math.max(1, max - 1 - tail);
  return all.slice(0, head).join('') + ELLIPSIS + all.slice(all.length - tail).join('');
}

/**
 * "host:port/db" → at most `max` characters: without the port when that is enough, else the host
 * cut in its middle and the database kept ("db-app-01-r…/main").
 */
export function shortDbName(target: string, max: number = NODE_NAME_MAX): string {
  const short = shortJdbcUrl(target);
  if (chars(short).length <= max) {
    return short;
  }
  const slash = short.indexOf('/');
  const host = slash === -1 ? short : short.slice(0, slash);
  const db = slash === -1 ? '' : short.slice(slash);
  const hostOnly = host.replace(/:\d+$/, '');
  const noPort = hostOnly + db;
  if (chars(noPort).length <= max) {
    return noPort;
  }
  if (db === '' || chars(db).length > Math.floor(max / 2)) {
    return middleEllipsis(noPort, max);
  }
  const room = max - chars(db).length - 1;
  return chars(hostOnly).slice(0, Math.max(1, room)).join('') + ELLIPSIS + db;
}

/** "https://api.example.com:443" → "api.example.com:443", then without the port, then cut. */
export function shortHostName(name: string, max: number = NODE_NAME_MAX): string {
  const host = withoutScheme(name);
  if (chars(host).length <= max) {
    return host;
  }
  const noPort = host.replace(/:\d+(?=$|\/)/, '');
  return chars(noPort).length <= max ? noPort : middleEllipsis(noPort, max);
}

/**
 * The shown name of a database or external host node (Untrusted). The server's `<unknown:hash>`
 * marker is passed on as it is (SafeText says it in words).
 */
export function nodeShortName(type: 'db' | 'external', name: Untrusted): Untrusted {
  if (unresolvedNameId(name) !== null) {
    return name;
  }
  return untrusted(type === 'db' ? shortDbName(name) : shortHostName(name));
}
