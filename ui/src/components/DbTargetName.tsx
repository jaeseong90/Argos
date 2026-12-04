// SPDX-License-Identifier: Apache-2.0
//
// A JDBC target by its short name (utils/dbTarget: data source name, else host and database of
// the URL without the scheme), with the full URL in a tooltip. Both are collected strings and
// render as SafeText (SEC-60).
import { Tooltip } from 'antd';

import type { Untrusted } from '../api/untrusted';
import { dbTargetLabel, type DbTargetLike } from '../utils/dbTarget';

import { SafeText } from './SafeText';

import './safe.css';

export interface DbTargetNameProps {
  readonly db: DbTargetLike | null | undefined;
  readonly mono?: boolean;
  readonly 'data-testid'?: string;
}

export function DbTargetName({ db, mono = false, 'data-testid': testId }: DbTargetNameProps) {
  if (db === null || db === undefined) {
    return <SafeText value={null} data-testid={testId} />;
  }
  const label = dbTargetLabel(db);
  const target = db.target as Untrusted;
  if (label === db.target) {
    return <SafeText value={target} mono={mono} data-testid={testId} />;
  }
  return (
    <Tooltip title={<SafeText value={target} maxLines={0} showTitle={false} mono />}>
      <span className="db-target-name" data-testid={testId}>
        <SafeText value={label} mono={mono} showTitle={false} />
      </span>
    </Tooltip>
  );
}
