// SPDX-License-Identifier: Apache-2.0
//
// Application group filter of the overview (05 §2.10, docs/15 §9.1 GroupSelect): the distinct
// `group` values of the applications (`GET /apps`), "All groups" first. Controlled: the page maps
// a choice to the URL (`group=`).
//
// The shared Select (one select style, docs/15 §13.1, ADR-0010 C-271). The page offers only group
// names the URL can carry (the OverviewQ group pattern: letters, digits, `.`, `_`, `-`); a name is
// still a collected string and is rendered as a SafeText node, never as a string label (Ant Design
// would copy a string label into a title attribute).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import { untrusted } from '../../api/untrusted';
import { SafeText } from '../../components/SafeText';
import { Select, type SelectOption } from '../../components/Select';

/** Value of the "All groups" option (a group name never starts with NUL). */
const ALL_GROUPS = '\u0000all';

export interface GroupSelectProps {
  readonly groups: readonly string[];
  /** null = all groups. */
  readonly value: string | null;
  readonly onChange: (group: string | null) => void;
  readonly disabled?: boolean;
}

export function GroupSelect({ groups, value, onChange, disabled = false }: GroupSelectProps) {
  const { t } = useTranslation(['common', 'overview']);
  const options = useMemo<SelectOption<string>[]>(
    () => [
      { value: ALL_GROUPS, label: t('overview:group.all'), 'data-testid': 'overview-group-all' },
      ...[...new Set(groups)]
        .sort((a, b) => a.localeCompare(b))
        .map((group) => ({
          value: group,
          label: <SafeText value={untrusted(group)} showTitle={false} />,
          search: group.toLowerCase(),
        })),
    ],
    [groups, t],
  );
  return (
    <Select<string>
      ariaLabel={t('overview:group.label')}
      value={value ?? ALL_GROUPS}
      options={options}
      onChange={(next) => {
        onChange(next === ALL_GROUPS ? null : next);
      }}
      disabled={disabled}
      width="md"
      className="overview-group-select"
      data-testid="overview-group-select"
    />
  );
}
