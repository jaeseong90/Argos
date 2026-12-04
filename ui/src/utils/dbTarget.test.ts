// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { dbTargetLabel, shortJdbcUrl } from './dbTarget';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U05' };

describe('JDBC target names (docs/15 §13.1 raw identifiers)', () => {
  it('drops the scheme and the parameters of JDBC URLs', () => {
    expect(shortJdbcUrl('jdbc:postgresql://db-1:5432/shop')).toBe('db-1:5432/shop');
    expect(shortJdbcUrl('jdbc:postgresql://db-1:5432/shop?ssl=true&user=x')).toBe('db-1:5432/shop');
    expect(shortJdbcUrl('jdbc:mysql://u:p@db:3306/app')).toBe('db:3306/app');
    expect(shortJdbcUrl('jdbc:oracle:thin:@//ora:1521/svc')).toBe('ora:1521/svc');
    expect(shortJdbcUrl('jdbc:oracle:thin:@ora:1521:ORCL')).toBe('ora:1521:ORCL');
    expect(shortJdbcUrl('jdbc:sqlserver://mssql:1433;databaseName=shop;encrypt=true')).toBe(
      'mssql:1433/shop',
    );
    expect(shortJdbcUrl('jdbc:h2:mem:testdb')).toBe('mem:testdb');
    expect(shortJdbcUrl('not a url')).toBe('not a url');
  });

  it('prefers the data source name, then the short URL', () => {
    expect(dbTargetLabel({ name: 'main', host: 'db', target: 'jdbc:postgresql://db/x' })).toBe(
      'main',
    );
    expect(dbTargetLabel({ name: null, host: 'db', target: 'jdbc:postgresql://db:5432/x' })).toBe(
      'db:5432/x',
    );
  });
});
