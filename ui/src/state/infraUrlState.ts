// SPDX-License-Identifier: Apache-2.0
//
// URL state of the host and Kafka screens (docs/27 §4, ADR-0011 C-335~C-337) and of the
// administration's integration tabs: the host list's search, source and tag filters (env is the
// top bar's, the sort is CommonQ `sort`), the Kafka list's search and state filter, the AWS
// resource list's search, namespace and account (ADR-0011 C-347), and the tab of
// Administration > Integrations. Built from the shared field kinds of urlState.ts (docs/15 §4.2) in
// a file of its own, like the network screens' keys.
import { HOST_SOURCES } from '../api/hosts';

import { CommonQ, enumField, textField, type UrlSchema, type UrlStateOf } from './urlState';

/** Source filter of the host list (`all` = no filter). */
export const HOST_SOURCE_FILTERS = ['all', ...HOST_SOURCES] as const;

/**
 * The host list `/hosts`: search (`q`, server-side), source, one `key:value` tag filter (`tag`)
 * and a team name (`team`, the team administration screen's link; while present it stands for the
 * top bar's team filter).
 */
export const HostsQ = {
  ...CommonQ,
  q: textField('q'),
  source: enumField('source', HOST_SOURCE_FILTERS, 'all'),
  tag: textField('tag'),
  team: textField('team'),
} as const satisfies UrlSchema;

export type HostsState = UrlStateOf<typeof HostsQ>;

/** One host `/hosts/:entityId`: the global keys (the charts follow the global range). */
export const HostQ = { ...CommonQ } as const satisfies UrlSchema;

/** State filter of the Kafka list (`problem` = down, pending or unknown). */
export const KAFKA_STATE_FILTERS = ['all', 'problem', 'up', 'disabled'] as const;

/** The Kafka cluster list `/kafka`: search and state. */
export const KafkaListQ = {
  ...CommonQ,
  q: textField('q'),
  state: enumField('state', KAFKA_STATE_FILTERS, 'all'),
} as const satisfies UrlSchema;

/** One cluster or consumer group: the global keys (charts follow the global range). */
export const KafkaClusterQ = { ...CommonQ } as const satisfies UrlSchema;
export const KafkaGroupQ = { ...CommonQ } as const satisfies UrlSchema;

/**
 * The AWS resource list `/aws/resources` (ADR-0011 C-347): search (`q`, server-side), the
 * CloudWatch namespace (`namespace`) and the 12-digit AWS account (`account`).
 */
export const AwsResourcesQ = {
  ...CommonQ,
  q: textField('q'),
  namespace: textField('namespace'),
  account: textField('account'),
} as const satisfies UrlSchema;

/** One AWS resource `/aws/resources/:entityId`: the global keys (charts follow the range). */
export const AwsResourceQ = { ...CommonQ } as const satisfies UrlSchema;

/** The tabs of Administration > Integrations; `databases` is the database monitoring list. */
export const INTEGRATION_TABS = ['databases', 'aws', 'kafka', 'hosts'] as const;
export type IntegrationTab = (typeof INTEGRATION_TABS)[number];

export const AdminIntegrationsQ = {
  ...CommonQ,
  tab: enumField('tab', INTEGRATION_TABS, 'databases'),
} as const satisfies UrlSchema;
