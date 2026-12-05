// SPDX-License-Identifier: Apache-2.0
//
// Every audit event the server writes has a readable label in every UI language (readability
// audit O-02, ADR-0010 C-283): the closed list is the server's committed catalogue
// (server/src/test/resources/io/argos/server/audit/audit-catalog.txt, AuditCatalogTest), so a new
// server event without a UI label fails here instead of showing its code to the operator.
import { describe, expect, it } from 'vitest';

import { createI18n } from '../../../i18n/createI18n';

import { AUDIT_ACTION_CODES, auditActionLabel } from './labels';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-80' };

const CATALOG_PATH =
  '../../../../../server/src/test/resources/io/argos/server/audit/audit-catalog.txt';

/** Reads the server's audit catalogue (Vitest runs in Node; the path is fixed in the repository). */
async function serverCatalog(): Promise<string[]> {
  const fsModule = 'node:fs';
  const fs = (await import(/* @vite-ignore */ fsModule)) as {
    readFileSync(path: URL, encoding: 'utf8'): string;
  };
  // A variable, not a literal: Vite rewrites `new URL('<literal>', import.meta.url)` into a
  // dev-server URL.
  const text = fs.readFileSync(new URL(CATALOG_PATH, import.meta.url), 'utf8');
  const names: string[] = [];
  let section = '';
  for (const raw of text.split(/\r?\n/)) {
    const line = raw.trim();
    if (line === '' || line.startsWith('#')) {
      continue;
    }
    if (line.startsWith('[')) {
      section = line;
      continue;
    }
    if (section === '[catalog]') {
      names.push(line);
    }
  }
  return names;
}

describe('audit event labels (docs/16 §11.1)', () => {
  it('T-UI-097e labels every event of the server catalogue in English and Korean', async () => {
    const catalog = await serverCatalog();
    expect(catalog.length).toBeGreaterThan(70);
    expect(catalog.filter((code) => !AUDIT_ACTION_CODES.includes(code))).toEqual([]);
    for (const language of ['en', 'ko'] as const) {
      const i18n = createI18n(language);
      const t = i18n.getFixedT<['common', 'admin']>(language, ['common', 'admin']);
      for (const code of catalog) {
        const label = auditActionLabel(t, code);
        expect(label, `${language} ${code}`).not.toBeNull();
        expect(label, `${language} ${code}`).not.toMatch(/^admin:|^audit\./);
        expect(label, `${language} ${code}`).not.toBe(code);
      }
    }
  });
});
