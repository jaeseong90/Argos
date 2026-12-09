// SPDX-License-Identifier: Apache-2.0
//
// The tab switch of the SQL screen (docs/15 §9.7, ADR-0011 C-310): the statements (`tab` absent)
// and the JDBC resource issues (`tab=jdbc-issues`), as URL state next to the title.
import { useTranslation } from 'react-i18next';

import { Segmented } from '../../../components/Segmented';
import type { SQL_TABS } from '../../../state/urlState';

export type SqlTab = (typeof SQL_TABS)[number];

export function SqlTabs({
  value,
  onChange,
}: {
  readonly value: SqlTab;
  readonly onChange: (tab: SqlTab) => void;
}) {
  const { t } = useTranslation(['stats']);
  return (
    <Segmented<SqlTab>
      ariaLabel={t('stats:jdbc.tabsLabel')}
      value={value}
      onChange={onChange}
      dense
      data-testid="stats-sql-tabs"
      options={[
        { value: 'sql', label: t('stats:jdbc.tabSql'), 'data-testid': 'stats-sql-tab-sql' },
        {
          value: 'jdbc-issues',
          label: t('stats:jdbc.tabIssues'),
          'data-testid': 'stats-sql-tab-jdbc-issues',
        },
      ]}
    />
  );
}
