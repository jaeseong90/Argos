// SPDX-License-Identifier: Apache-2.0
//
// Translated labels of the audit log's closed lists (docs/16 §11, T-UI-008): actor types, results
// and event names (16 §11.1). The screen shows an event's readable label and keeps its stable code
// in the tooltip, the filter and the CSV; a code this UI does not know yet is shown as is.
import type { TFunction } from 'i18next';

import type { AuditRecord } from '../../../api/admin/audit';

type T = TFunction<['common', 'admin']>;

export function actorTypeLabel(t: T, type: AuditRecord['actor']['type']): string {
  switch (type) {
    case 'user':
      return t('admin:audit.actorType.user');
    case 'agent':
      return t('admin:audit.actorType.agent');
    case 'system':
      return t('admin:audit.actorType.system');
  }
}

export function auditResultLabel(t: T, result: AuditRecord['result']): string {
  switch (result) {
    case 'success':
      return t('admin:audit.result.success');
    case 'failure':
      return t('admin:audit.result.failure');
    case 'rejected':
      return t('admin:audit.result.rejected');
  }
}

/** i18n keys of the audit event codes (docs/16 §11.1, the server's AuditEvent). */
const AUDIT_ACTION_KEYS = {
  LOGIN_SUCCESS: 'admin:audit.action.loginSuccess',
  LOGIN_FAILED: 'admin:audit.action.loginFailed',
  ACCOUNT_LOCKED: 'admin:audit.action.accountLocked',
  ACCOUNT_UNLOCKED: 'admin:audit.action.accountUnlocked',
  LOGOUT: 'admin:audit.action.logout',
  SESSION_REVOKED: 'admin:audit.action.sessionRevoked',
  SESSION_REUSE_DETECTED: 'admin:audit.action.sessionReuseDetected',
  KIOSK_SESSION_ISSUED: 'admin:audit.action.kioskSessionIssued',
  PASSWORD_CHANGED: 'admin:audit.action.passwordChanged',
  PASSWORD_RESET: 'admin:audit.action.passwordReset',
  MUST_CHANGE_ENFORCED: 'admin:audit.action.mustChangeEnforced',
  TOKEN_ISSUED: 'admin:audit.action.tokenIssued',
  TOKEN_ROTATED: 'admin:audit.action.tokenRotated',
  TOKEN_REVOKED: 'admin:audit.action.tokenRevoked',
  TOKEN_EXPIRED: 'admin:audit.action.tokenExpired',
  HOST_TOKEN_ISSUED: 'admin:audit.action.hostTokenIssued',
  HOST_TOKEN_REVOKED: 'admin:audit.action.hostTokenRevoked',
  HOST_AGENT_RETIRED: 'admin:audit.action.hostAgentRetired',
  HOST_AGENT_BINDING_REFUSED: 'admin:audit.action.hostAgentBindingRefused',
  HOST_AGENT_REBOUND: 'admin:audit.action.hostAgentRebound',
  HOST_AGENT_PROFILE_CHANGED: 'admin:audit.action.hostAgentProfileChanged',
  HOST_AGENT_PROFILE_ASSIGNED: 'admin:audit.action.hostAgentProfileAssigned',
  HOST_AGENT_SETTINGS_REJECTED: 'admin:audit.action.hostAgentSettingsRejected',
  ENROLLMENT_CODE_CREATED: 'admin:audit.action.enrollmentCodeCreated',
  ENROLLMENT_CODE_REVOKED: 'admin:audit.action.enrollmentCodeRevoked',
  ENROLLMENT_USED: 'admin:audit.action.enrollmentUsed',
  ENROLLMENT_REFUSED: 'admin:audit.action.enrollmentRefused',
  AGENT_AUTH_FAILED: 'admin:audit.action.agentAuthFailed',
  AGENT_AUTH_BLOCKED: 'admin:audit.action.agentAuthBlocked',
  AGENT_SESSION_REJECTED: 'admin:audit.action.agentSessionRejected',
  USER_CREATED: 'admin:audit.action.userCreated',
  USER_UPDATED: 'admin:audit.action.userUpdated',
  USER_DISABLED: 'admin:audit.action.userDisabled',
  ROLE_CHANGED: 'admin:audit.action.roleChanged',
  APP_ACCESS_CHANGED: 'admin:audit.action.appAccessChanged',
  USER_EMAIL_CHANGED: 'admin:audit.action.userEmailChanged',
  TEAM_CREATED: 'admin:audit.action.teamCreated',
  TEAM_UPDATED: 'admin:audit.action.teamUpdated',
  TEAM_DELETED: 'admin:audit.action.teamDeleted',
  TEAM_MEMBERS_CHANGED: 'admin:audit.action.teamMembersChanged',
  TEAM_APPS_CHANGED: 'admin:audit.action.teamAppsChanged',
  TEAM_NOTIFICATION_CHANGED: 'admin:audit.action.teamNotificationChanged',
  TEAM_ENTITIES_CHANGED: 'admin:audit.action.teamEntitiesChanged',
  ENTITY_TAGS_CHANGED: 'admin:audit.action.entityTagsChanged',
  ENTITY_ALIAS_ADDED: 'admin:audit.action.entityAliasAdded',
  ENTITY_ALIAS_REMOVED: 'admin:audit.action.entityAliasRemoved',
  INTEGRATION_TARGET_CREATED: 'admin:audit.action.integrationTargetCreated',
  INTEGRATION_TARGET_UPDATED: 'admin:audit.action.integrationTargetUpdated',
  INTEGRATION_TARGET_DELETED: 'admin:audit.action.integrationTargetDeleted',
  INTEGRATION_TARGET_TESTED: 'admin:audit.action.integrationTargetTested',
  NDM_DEVICE_CREATED: 'admin:audit.action.ndmDeviceCreated',
  NDM_DEVICE_UPDATED: 'admin:audit.action.ndmDeviceUpdated',
  NDM_DEVICE_DELETED: 'admin:audit.action.ndmDeviceDeleted',
  NDM_DEVICE_IMPORTED: 'admin:audit.action.ndmDeviceImported',
  NDM_DEVICE_TESTED: 'admin:audit.action.ndmDeviceTested',
  NDM_CREDENTIAL_CREATED: 'admin:audit.action.ndmCredentialCreated',
  NDM_CREDENTIAL_UPDATED: 'admin:audit.action.ndmCredentialUpdated',
  NDM_CREDENTIAL_DELETED: 'admin:audit.action.ndmCredentialDeleted',
  NDM_INTERFACE_OVERRIDE: 'admin:audit.action.ndmInterfaceOverride',
  NDM_DEPENDENCY_CHANGED: 'admin:audit.action.ndmDependencyChanged',
  NDM_PROFILE_RELOADED: 'admin:audit.action.ndmProfileReloaded',
  NDM_DISCOVERY_RANGE_CREATED: 'admin:audit.action.ndmDiscoveryRangeCreated',
  NDM_DISCOVERY_RANGE_UPDATED: 'admin:audit.action.ndmDiscoveryRangeUpdated',
  NDM_DISCOVERY_RANGE_DELETED: 'admin:audit.action.ndmDiscoveryRangeDeleted',
  NDM_DISCOVERY_RUN: 'admin:audit.action.ndmDiscoveryRun',
  NDM_TRAP_SETTINGS_CHANGED: 'admin:audit.action.ndmTrapSettingsChanged',
  KAFKA_CLUSTER_CREATED: 'admin:audit.action.kafkaClusterCreated',
  KAFKA_CLUSTER_UPDATED: 'admin:audit.action.kafkaClusterUpdated',
  KAFKA_CLUSTER_DELETED: 'admin:audit.action.kafkaClusterDeleted',
  KAFKA_CLUSTER_TESTED: 'admin:audit.action.kafkaClusterTested',
  AWS_ACCOUNT_CREATED: 'admin:audit.action.awsAccountCreated',
  AWS_ACCOUNT_UPDATED: 'admin:audit.action.awsAccountUpdated',
  AWS_ACCOUNT_DELETED: 'admin:audit.action.awsAccountDeleted',
  AWS_ACCOUNT_TESTED: 'admin:audit.action.awsAccountTested',
  TOPOLOGY_MAP_CHANGED: 'admin:audit.action.topologyMapChanged',
  FACILITY_CHANGED: 'admin:audit.action.facilityChanged',
  FACILITY_IMPORTED: 'admin:audit.action.facilityImported',
  USER_SUBSCRIPTIONS_CHANGED: 'admin:audit.action.userSubscriptionsChanged',
  USER_DELETED: 'admin:audit.action.userDeleted',
  APP_CREATED: 'admin:audit.action.appCreated',
  APP_UPDATED: 'admin:audit.action.appUpdated',
  APP_DELETED: 'admin:audit.action.appDeleted',
  APP_APPROVED: 'admin:audit.action.appApproved',
  APP_REJECTED: 'admin:audit.action.appRejected',
  INSTANCE_ARCHIVED: 'admin:audit.action.instanceArchived',
  INSTANCE_DELETED: 'admin:audit.action.instanceDeleted',
  EVENT_CREATED: 'admin:audit.action.eventCreated',
  EVENT_DELETED: 'admin:audit.action.eventDeleted',
  COMMAND_REQUESTED: 'admin:audit.action.commandRequested',
  COMMAND_SENT: 'admin:audit.action.commandSent',
  COMMAND_COMPLETED: 'admin:audit.action.commandCompleted',
  COMMAND_REJECTED: 'admin:audit.action.commandRejected',
  COMMAND_EXPIRED: 'admin:audit.action.commandExpired',
  COMMAND_RESULT_VIEWED: 'admin:audit.action.commandResultViewed',
  HEAP_DUMP_REQUESTED: 'admin:audit.action.heapDumpRequested',
  HEAP_DUMP_DOWNLOADED: 'admin:audit.action.heapDumpDownloaded',
  HEAP_DUMP_DELETED: 'admin:audit.action.heapDumpDeleted',
  CONFIG_PUSH: 'admin:audit.action.configPush',
  CONFIG_ROLLBACK: 'admin:audit.action.configRollback',
  KILL_SWITCH: 'admin:audit.action.killSwitch',
  CUSTOM_METHOD_CHANGED: 'admin:audit.action.customMethodChanged',
  CONFIG_CHANGE_CREATED: 'admin:audit.action.configChangeCreated',
  CONFIG_CHANGE_APPLIED: 'admin:audit.action.configChangeApplied',
  SENSITIVE_VIEW: 'admin:audit.action.sensitiveView',
  EXPORT_CSV: 'admin:audit.action.exportCsv',
  AUDIT_LOG_VIEWED: 'admin:audit.action.auditLogViewed',
  AUDIT_LOG_EXPORTED: 'admin:audit.action.auditLogExported',
  PRIVACY_SETTING_CHANGED: 'admin:audit.action.privacySettingChanged',
  RETENTION_CHANGED: 'admin:audit.action.retentionChanged',
  RETENTION_EMERGENCY_DROP: 'admin:audit.action.retentionEmergencyDrop',
  PRIVACY_DELETE_REQUESTED: 'admin:audit.action.privacyDeleteRequested',
  PRIVACY_DELETE_COMPLETED: 'admin:audit.action.privacyDeleteCompleted',
  RULE_CREATED: 'admin:audit.action.ruleCreated',
  RULE_UPDATED: 'admin:audit.action.ruleUpdated',
  RULE_DELETED: 'admin:audit.action.ruleDeleted',
  RULE_DISABLED: 'admin:audit.action.ruleDisabled',
  RULE_ACKED: 'admin:audit.action.ruleAcked',
  RULE_UNACKED: 'admin:audit.action.ruleUnacked',
  MUTE_CREATED: 'admin:audit.action.muteCreated',
  MUTE_DELETED: 'admin:audit.action.muteDeleted',
  MAINTENANCE_CREATED: 'admin:audit.action.maintenanceCreated',
  MAINTENANCE_CHANGED: 'admin:audit.action.maintenanceChanged',
  MAINTENANCE_DELETED: 'admin:audit.action.maintenanceDeleted',
  INCIDENT_DECLARED: 'admin:audit.action.incidentDeclared',
  INCIDENT_UPDATED: 'admin:audit.action.incidentUpdated',
  INCIDENT_DELETED: 'admin:audit.action.incidentDeleted',
  SLO_CREATED: 'admin:audit.action.sloCreated',
  SLO_CHANGED: 'admin:audit.action.sloChanged',
  SLO_DELETED: 'admin:audit.action.sloDeleted',
  UI_MENU_CHANGED: 'admin:audit.action.uiMenuChanged',
  CHANNEL_CREATED: 'admin:audit.action.channelCreated',
  CHANNEL_UPDATED: 'admin:audit.action.channelUpdated',
  CHANNEL_DELETED: 'admin:audit.action.channelDeleted',
  CHANNEL_TEST_SENT: 'admin:audit.action.channelTestSent',
  CHANNEL_SIGNING_KEY_ROTATED: 'admin:audit.action.channelSigningKeyRotated',
  SETUP_COMPLETED: 'admin:audit.action.setupCompleted',
  TLS_RELOADED: 'admin:audit.action.tlsReloaded',
  MASTER_KEY_ROTATED: 'admin:audit.action.masterKeyRotated',
  SERVER_STARTED: 'admin:audit.action.serverStarted',
  MIGRATION_APPLIED: 'admin:audit.action.migrationApplied',
  ROLLUP_REBUILT: 'admin:audit.action.rollupRebuilt',
  CONSISTENCY_CHECKED: 'admin:audit.action.consistencyChecked',
  APDEX_REAPPLIED: 'admin:audit.action.apdexReapplied',
  ADMIN_COMMAND_EXECUTED: 'admin:audit.action.adminCommandExecuted',
} as const;

/** Every audit event code this UI knows, in the order of docs/16 §11.1 (the action filter list). */
export const AUDIT_ACTION_CODES: readonly string[] = Object.keys(AUDIT_ACTION_KEYS);

/** Target types the server writes (its audit Target records), for the target type filter. */
export const AUDIT_TARGET_TYPES = [
  'app',
  'instance',
  'token',
  'pending_registration',
  'user',
  'session',
  'rule',
  'alert_event',
  'mute',
  'maintenance_window',
  'incident',
  'slo',
  'topology_map',
  'manual_link',
  'facility_site',
  'facility_room',
  'facility_rack',
  'facility_structure',
  'facility_rack_item',
  'channel',
  'config_change',
  'command',
  'event',
  'transaction',
  'view',
  'privacy_job',
  'retention',
  'partition',
  'setting',
  'audit_log',
  'address',
  'tls_listener',
  'master_key',
  'schema',
  'server',
  'host_token',
  'host',
  'kafka_cluster',
  'aws_account',
] as const;

export type AuditTargetType = (typeof AUDIT_TARGET_TYPES)[number];

/** The readable name of a target type, or the code itself for a type this UI does not know. */
export function auditTargetTypeLabel(t: T, type: string): string {
  return (AUDIT_TARGET_TYPES as readonly string[]).includes(type)
    ? t(`admin:audit.targetType.${type as AuditTargetType}`)
    : type;
}

/** The readable label of an audit event code, or null for a code this UI does not know. */
export function auditActionLabel(t: T, code: string): string | null {
  const key = (
    AUDIT_ACTION_KEYS as Readonly<
      Record<string, (typeof AUDIT_ACTION_KEYS)[keyof typeof AUDIT_ACTION_KEYS]>
    >
  )[code];
  return key === undefined ? null : t(key);
}
