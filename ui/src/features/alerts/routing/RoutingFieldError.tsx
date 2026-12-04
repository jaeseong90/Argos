// SPDX-License-Identifier: Apache-2.0
//
// The error line of one routing editor field (routingModel codes, translated), or nothing.
import type { RoutingErrors } from './routingModel';
import { useRoutingLabels } from './useRoutingLabels';

export interface RoutingFieldErrorProps {
  readonly field: string;
  readonly errors: RoutingErrors;
}

export function RoutingFieldError({ field, errors }: RoutingFieldErrorProps) {
  const labels = useRoutingLabels();
  const code = errors[field];
  return code === undefined ? null : (
    <p className="alerts-field__error" role="alert" data-testid={`routing-error-${field}`}>
      {labels.error(code)}
    </p>
  );
}
