// SPDX-License-Identifier: Apache-2.0
//
// The group of a metric query alert (ADR-0011 C-295 (3)): its group-by keys with their values, in
// the rule's group-by order ("db_instance = postgresql://db1:5432"). The keys are tag or label
// keys (a closed pattern) and the values entity tags or series labels: collected text, rendered
// through SafeText only (SEC-60), never in an attribute.
import { untrusted } from '../../../api/untrusted';
import { SafeText } from '../../../components/SafeText';

export interface GroupValuesProps {
  readonly group: Readonly<Record<string, string>>;
  readonly 'data-testid'?: string;
}

export function GroupValues({ group, 'data-testid': testId = 'alerts-group' }: GroupValuesProps) {
  const entries = Object.entries(group);
  if (entries.length === 0) {
    return null;
  }
  return (
    <span className="alerts-group" data-testid={testId}>
      {entries.map(([key, value]) => (
        <span key={key} className="alerts-group__pair" data-testid={`${testId}-pair`}>
          <SafeText value={untrusted(key)} className="alerts-group__key" />
          <span className="alerts-group__eq" aria-hidden="true">
            =
          </span>
          <SafeText value={untrusted(value)} className="alerts-group__value" />
        </span>
      ))}
    </span>
  );
}
