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
  return (
    <ErrorState
      compact
      error={errorInfo(error)}
      onRetry={onRetry}
      data-testid="cdash-widget-error"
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
