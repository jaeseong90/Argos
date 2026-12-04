// SPDX-License-Identifier: Apache-2.0
//
// Loading, error and empty states of a widget body (docs/15 §13.1): the card-shaped skeleton, the
// compact error with the request id and retry, and the empty state that says the fact and the next
// action. Shared by every widget type.
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../../api/errors';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';

export function WidgetLoading({
  variant = 'block',
}: {
  readonly variant?: 'block' | 'chart' | 'table';
}) {
  return (
    <LoadingState variant={variant} rows={4} slowHint="range" data-testid="cdash-widget-loading" />
  );
}

export function WidgetError({
  error,
  onRetry,
}: {
  readonly error: unknown;
  readonly onRetry: () => void;
}) {
  if (isNoAccess(error)) {
    return <WidgetNoAccess />;
  }
  return (
    <ErrorState
      compact
      error={errorInfo(error)}
      onRetry={onRetry}
      data-testid="cdash-widget-error"
    />
  );
}

/**
 * Whether a widget's data answered 404: an application the viewer may not see (ADR-0010 C-276;
 * the server does not tell it from one that does not exist, and a dashboard is shared as it is).
 */
export function isNoAccess(error: unknown): boolean {
  return error !== null && error !== undefined && errorInfo(error).status === 404;
}

/** The widget of an application the viewer may not see: "No access", no retry. */
export function WidgetNoAccess() {
  const { t } = useTranslation(['common', 'dashboards']);
  return (
    <EmptyState
      compact
      title={t('dashboards:widget.noAccess.title')}
      description={t('dashboards:widget.noAccess.description')}
      data-testid="cdash-widget-no-access"
    />
  );
}

export type WidgetEmptyReason = 'noApp' | 'noInstance' | 'noData' | 'noMetrics';

export function WidgetEmpty({ reason }: { readonly reason: WidgetEmptyReason }) {
  const { t } = useTranslation(['common', 'dashboards']);
  return (
    <EmptyState
      compact
      title={t(`dashboards:widget.empty.${reason}.title`)}
      description={t(`dashboards:widget.empty.${reason}.description`)}
      data-testid={`cdash-widget-empty-${reason}`}
    />
  );
}
