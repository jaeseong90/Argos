// SPDX-License-Identifier: Apache-2.0
//
// Translated labels of the routing screens' closed lists (docs/15 §12): matcher operators and the
// error codes of routingModel.
import { useTranslation } from 'react-i18next';

import type { MatcherOp } from '../../../api/alertRouting';

import type { RoutingError } from './routingModel';

export function useRoutingLabels() {
  const { t } = useTranslation(['common', 'alerts']);
  return {
    op: (op: MatcherOp): string => {
      switch (op) {
        case '=':
          return t('alerts:routing.op.eq');
        case '!=':
          return t('alerts:routing.op.ne');
        case 'in':
          return t('alerts:routing.op.in');
        case 'glob':
          return t('alerts:routing.op.glob');
      }
    },
    error: (error: RoutingError): string => {
      switch (error) {
        case 'required':
          return t('alerts:routing.errors.required');
        case 'length':
          return t('alerts:routing.errors.length');
        case 'labelKey':
          return t('alerts:routing.errors.labelKey');
        case 'value':
          return t('alerts:routing.errors.value');
        case 'globLength':
          return t('alerts:routing.errors.globLength');
        case 'tooMany':
          return t('alerts:routing.errors.tooMany');
        case 'duration':
          return t('alerts:routing.errors.duration');
        case 'outOfRange':
          return t('alerts:routing.errors.outOfRange');
        case 'channelMissing':
          return t('alerts:routing.errors.channelMissing');
        case 'teamMissing':
          return t('alerts:routing.errors.teamMissing');
        case 'userMissing':
          return t('alerts:routing.errors.userMissing');
        case 'invalid':
          return t('alerts:routing.errors.invalid');
      }
    },
  };
}
