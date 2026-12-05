// SPDX-License-Identifier: Apache-2.0
//
// An instance name that keeps its distinguishing tail when space runs out (readability audit
// X-01, ADR-0010 C-283 (3)): "order-api-7d9…-x2k4p" instead of "order-api-7d9f…", so two pods
// of one application stay apart in a narrow column. The name is collected data: it renders as two
// text nodes (head and tail, utils/instanceName.ts) inside one `.safe-text` element whose text is
// the whole name, so the truncation peek (TruncationPeek) shows and copies the full value and
// nothing goes into a `title` attribute. Names without a useful tail render as a plain SafeText.
//
//   <InstanceName name={row.instance_name} />
import { instanceNameParts } from '../utils/instanceName';

import { SafeText } from './SafeText';
import { unresolvedNameId } from './UnresolvedName';

import './safe.css';

export interface InstanceNameProps {
  /** The instance name (collected). null/undefined render the missing dash. */
  readonly name: string | null | undefined;
  /** Monospace font. */
  readonly mono?: boolean;
  /** false where the full name is shown elsewhere (no truncation peek). */
  readonly peek?: boolean;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** An instance name with a middle ellipsis that never cuts its distinguishing tail. */
export function InstanceName({
  name,
  mono = false,
  peek = true,
  className,
  'data-testid': testId,
}: InstanceNameProps) {
  const parts =
    name === null || name === undefined || unresolvedNameId(name) !== null
      ? null
      : instanceNameParts(name);
  if (parts === null || parts.tail === '') {
    return (
      <SafeText
        value={name}
        mono={mono}
        peek={peek}
        className={className === undefined ? 'instance-name' : `instance-name ${className}`}
        data-testid={testId}
      />
    );
  }
  const classes = ['safe-text', 'safe-text--single', 'safe-text--split', 'instance-name'];
  if (mono) {
    classes.push('safe-text--mono');
  }
  if (className !== undefined) {
    classes.push(className);
  }
  return (
    <span className={classes.join(' ')} data-peek={peek ? undefined : 'off'} data-testid={testId}>
      <span className="safe-text__cut">{parts.head}</span>
      <span className="safe-text__tail">{parts.tail}</span>
    </span>
  );
}
