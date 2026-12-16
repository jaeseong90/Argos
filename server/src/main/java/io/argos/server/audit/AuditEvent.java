/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.audit;

/**
 * The audit event catalogue (16 §11.1 and §5.7; names per ADR-0010 C-106 (7); final list of WO-28:
 * 74 events, ADR-0010 C-231 (4), C-176 (1), C-220 (3); the heap dump events of C-282 (3)).
 *
 * <p>Differences from the 16 §11.1 table, pending its correction (fixed by {@code
 * AuditCatalogTest}, T-SV-044a): {@code CONFIG_CHANGE_ROLLED_BACK} is not an event (a rollback is
 * {@link #CONFIG_ROLLBACK}); {@link #EVENT_CREATED}, {@link #EVENT_DELETED}, {@link
 * #RETENTION_EMERGENCY_DROP}, {@link #ROLLUP_REBUILT}, {@link #CONSISTENCY_CHECKED}, {@link
 * #APDEX_REAPPLIED} and {@link #ADMIN_COMMAND_EXECUTED} are added. Every export of a list or a
 * single record is {@link #EXPORT_CSV} with {@code format=csv|json} in its detail; there is no
 * generic {@code EXPORT} name.
 *
 * <p>The catalogue is a public contract: the committed snapshot {@code audit-catalog.txt} (unit
 * test resources) must change in the same change as this enum. The {@code audit_logs.action} column
 * holds {@link #name()}.
 */
public enum AuditEvent {
  // Authentication (16 §11.1 group 인증): target user, sid, ip, user agent
  /** A login succeeded (a new session was issued). */
  LOGIN_SUCCESS,
  /** A login failed (unknown user, wrong password, disabled or locked account). */
  LOGIN_FAILED,
  /** Repeated failures locked the account (15, 30, 60 minutes). */
  ACCOUNT_LOCKED,
  /** An administrator unlocked the account. */
  ACCOUNT_UNLOCKED,
  /** The user logged out (the current session was revoked). */
  LOGOUT,
  /** A session was revoked; the reason names the hook (16 §7.4). */
  SESSION_REVOKED,
  /** A rotated refresh token was presented again: the whole family was revoked (16 §7.2). */
  SESSION_REUSE_DETECTED,
  /** A long kiosk session was issued (16 §7.5). */
  KIOSK_SESSION_ISSUED,
  /** The user changed their password. */
  PASSWORD_CHANGED,
  /** An administrator reset the password (must change at next login). */
  PASSWORD_RESET,
  /** A request was refused because the password must be changed first (16 §7.9). */
  MUST_CHANGE_ENFORCED,

  // Tokens (16 §11.1 group 토큰): app, token prefix
  /**
   * An agent token was issued (prefix, expiry). Written today by {@code argos-compose.sh token
   * create} of the Compose installation (ADR-0010 C-173, C-199 (3)) with actor {@code system} /
   * {@code argos-compose}; the token API of WO-26 emits it too.
   */
  TOKEN_ISSUED,
  /** An agent token was rotated: the old one is {@code rotating} until its grace ends (WO-26). */
  TOKEN_ROTATED,
  /** An agent token was revoked; its live sessions were closed (WO-26). */
  TOKEN_REVOKED,
  /** An agent token passed its expiry or rotation grace; its live sessions were closed (WO-26). */
  TOKEN_EXPIRED,
  /** A host agent token was issued (name, prefix, expiry; ADR-0011 C-336, docs/27 section 4). */
  HOST_TOKEN_ISSUED,
  /** A host agent token was revoked; the OTLP intake refuses it within 5 s (ADR-0011 C-336). */
  HOST_TOKEN_REVOKED,
  /**
   * An administrator retired a host of the host agent (no more host_agent_up for it) or made a
   * retired host active again (the state is in the record; ADR-0011 C-336).
   */
  HOST_AGENT_RETIRED,
  /**
   * A host agent report was refused because the host is bound to another host token (host, the
   * presenting and the bound token's prefixes, address); at most one record an hour per host and
   * token (ADR-0011 C-339 (2)).
   */
  HOST_AGENT_BINDING_REFUSED,
  /**
   * An administrator rebound a host of the host agent: unbound, so that the next report binds it,
   * or bound to a given host token (ADR-0011 C-339 (2)).
   */
  HOST_AGENT_REBOUND,
  /**
   * An administrator created, changed or deleted a collection profile of the host agent (name,
   * description, the option lines before and after, the version; ADR-0011 C-342 (1)).
   */
  HOST_AGENT_PROFILE_CHANGED,
  /**
   * An administrator assigned a collection profile to hosts (or removed their assignment) or set
   * the default profile of a host token (ADR-0011 C-342 (1)).
   */
  HOST_AGENT_PROFILE_ASSIGNED,
  /**
   * A host refused the remote settings it was given (host, profile, version, the reason the host
   * reported); at most one record an hour per host and version (ADR-0011 C-342 (3)).
   */
  HOST_AGENT_SETTINGS_REJECTED,
  /**
   * An administrator created an enrollment code (kind, name, code prefix, maximum uses, expiry,
   * teams and profile or application and environment; never the code; ADR-0011 C-346).
   */
  ENROLLMENT_CODE_CREATED,
  /** An administrator revoked an enrollment code (prefix); the tokens it issued stay valid. */
  ENROLLMENT_CODE_REVOKED,
  /**
   * An installation exchanged an enrollment code (code prefix, kind, reported host name, address,
   * the issued host token's prefix or the application); one record per use (ADR-0011 C-346).
   */
  ENROLLMENT_USED,
  /**
   * An exchange was refused (reason: unknown, expired, exhausted, revoked, kind_mismatch, invalid,
   * blocked; address, code prefix when known); at most one record an hour per address and reason.
   */
  ENROLLMENT_REFUSED,
  /**
   * An agent presented a missing, unknown, revoked or expired token (ip, token prefix when one was
   * given). Rate limited per (event, client address or prefix) to {@code
   * argos.audit.agent-events-per-minute}; the suppressed count is in the next record (ADR-0010
   * C-158 (1)).
   */
  AGENT_AUTH_FAILED,
  /** A client address was blocked after repeated agent authentication failures (ip). */
  AGENT_AUTH_BLOCKED,
  /**
   * An agent Hello was refused after authentication (the reason is the code: unsupported protocol,
   * application not registered or pending approval, session limit, ...).
   */
  AGENT_SESSION_REJECTED,

  // Users and roles (16 §11.1 group 사용자·역할): target user
  /** A user was created (administration API, setup wizard or unattended setup). */
  USER_CREATED,
  /** A user's settings changed (enabled, permissions, kiosk); before and after are recorded. */
  USER_UPDATED,
  /** A user was disabled (all sessions revoked). */
  USER_DISABLED,
  /** A user's role changed; before and after are recorded. */
  ROLE_CHANGED,
  /**
   * A user's application scope or its application and group grants changed (ADR-0010 C-276); before
   * and after are recorded ({@code app_scope}, {@code app_ids}, {@code app_groups}).
   */
  APP_ACCESS_CHANGED,
  /**
   * A user's e-mail address was set, changed or cleared, by an administrator or by the user
   * (ADR-0010 C-284 (4)); before and after record only whether an address is set ({@code
   * email_set}), never the address.
   */
  USER_EMAIL_CHANGED,
  /** A team was created (ADR-0010 C-284 (1)); target team, after: name, description. */
  TEAM_CREATED,
  /** A team's name or description changed; before and after are recorded. */
  TEAM_UPDATED,
  /** A team was deleted with its memberships and services; before: name, member and service ids. */
  TEAM_DELETED,
  /** A team's members changed; before and after are the member user ids. */
  TEAM_MEMBERS_CHANGED,
  /** A team's services changed; before and after are {@code app_ids} and {@code app_groups}. */
  TEAM_APPS_CHANGED,
  /**
   * A team's notification settings changed (ADR-0010 C-284 (5)); target team, before and after:
   * {@code channels}, {@code member_email}, {@code min_severity}, {@code include_resolved}.
   */
  TEAM_NOTIFICATION_CHANGED,
  /**
   * The database entities assigned to a team changed (ADR-0011 C-289, C-295 (1)); target team,
   * before and after: {@code entity_ids} (unsigned decimal strings).
   */
  TEAM_ENTITIES_CHANGED,
  /**
   * An entity's operator tags changed (ADR-0011 C-295 (1)); target entity (unsigned decimal id,
   * name), before and after: {@code tags}.
   */
  ENTITY_TAGS_CHANGED,
  /**
   * An alias was added to an entity (ADR-0011 C-301); target entity, after: {@code alias} and the
   * {@code merged} entity id when an entity under that key was merged into it.
   */
  ENTITY_ALIAS_ADDED,
  /** An alias of an entity was removed (ADR-0011 C-301); target entity, before: {@code alias}. */
  ENTITY_ALIAS_REMOVED,
  /**
   * A database monitoring target was registered (ADR-0011 C-295 (4), SEC-100); target
   * integration_target (id, name), after: vendor, variant, address, account, TLS mode, driver
   * selection, CA bundle digest; never the password.
   */
  INTEGRATION_TARGET_CREATED,
  /**
   * A database monitoring target was changed; before and after: the changed fields, {@code
   * password_changed} as a flag only.
   */
  INTEGRATION_TARGET_UPDATED,
  /** A database monitoring target was deleted with its encrypted password; before: its fields. */
  INTEGRATION_TARGET_DELETED,
  /**
   * A dry connection test ran (saved or unsaved values); target the address, the reason is the
   * outcome (status and reason code). Never the password or the database's message.
   */
  INTEGRATION_TARGET_TESTED,
  /**
   * A network device was registered (ADR-0011 C-307); after: namespace, address, port, name,
   * credential selection, profile pin, items, ping, source; never a secret.
   */
  NDM_DEVICE_CREATED,
  /** A network device's settings changed; before and after: the changed fields. */
  NDM_DEVICE_UPDATED,
  /** A network device was deleted with its inventory; before: its fields. */
  NDM_DEVICE_DELETED,
  /**
   * A CSV import of network devices ran (dry run or not); after: rows read, created, refused by
   * reason.
   */
  NDM_DEVICE_IMPORTED,
  /**
   * A connection test of a network device ran (saved or not); reason: the failed step's reason
   * code, target: the address.
   */
  NDM_DEVICE_TESTED,
  /**
   * An SNMP credential was created; after: name, version, usage, protocols, scope, priority, and
   * which secrets are set (never their values).
   */
  NDM_CREDENTIAL_CREATED,
  /**
   * An SNMP credential changed; before and after: changed fields, secrets as {@code *_changed}
   * flags only.
   */
  NDM_CREDENTIAL_UPDATED,
  /** An SNMP credential was deleted with its encrypted secrets; before: its fields. */
  NDM_CREDENTIAL_DELETED,
  /**
   * An operator override of a network interface changed (monitoring, speeds, critical, metric
   * groups); before and after.
   */
  NDM_INTERFACE_OVERRIDE,
  /**
   * The upstream devices of a network device changed (topology inhibition); before and after: the
   * parents.
   */
  NDM_DEPENDENCY_CHANGED,
  /** Network device profiles were reloaded; after: profiles loaded, files with errors. */
  NDM_PROFILE_RELOADED,
  /**
   * A network discovery range was created; after: ranges, exclusions, rate, schedule, credentials.
   */
  NDM_DISCOVERY_RANGE_CREATED,
  /** A network discovery range changed; before and after. */
  NDM_DISCOVERY_RANGE_UPDATED,
  /** A network discovery range was deleted; before: its fields. */
  NDM_DISCOVERY_RANGE_DELETED,
  /**
   * A network discovery run started (manual or scheduled) or finished; after: addresses, found,
   * new, duration.
   */
  NDM_DISCOVERY_RUN,
  /**
   * The SNMP trap settings changed (docs/24 section 8, ADR-0011 C-307): before and after the
   * listener switch, retention days, severity overrides (OID, severity, ignored) or the trap
   * varbind privacy mode; never a community, password or key (SEC-120).
   */
  NDM_TRAP_SETTINGS_CHANGED,
  /**
   * A Kafka cluster was registered for the Kafka integration (docs/27 section 3.2, ADR-0011 C-335);
   * target kafka_cluster (id, name), after: bootstrap servers, security protocol, SASL mechanism,
   * user, CA bundle digest, MSK ARN, role, interval, filters, watched topics, stall window,
   * expected brokers, teams; never the password (SEC-141).
   */
  KAFKA_CLUSTER_CREATED,
  /**
   * A Kafka cluster was changed; before and after: the changed fields, {@code password_changed} as
   * a flag only.
   */
  KAFKA_CLUSTER_UPDATED,
  /** A Kafka cluster was deleted with its encrypted password; before: its fields. */
  KAFKA_CLUSTER_DELETED,
  /**
   * A Kafka connection test ran (saved or unsaved values); target the cluster or the bootstrap
   * servers, the reason is the outcome (status and reason code). Never the password.
   */
  KAFKA_CLUSTER_TESTED,
  /**
   * An AWS account connection of the EC2 and MSK collection was registered (docs/27 section 3.1,
   * ADR-0011 C-334, SEC-141); target the connection, after: name, auth, regions, services, the
   * mapped tag keys, intervals and the cost cap. Never the secret access key (a flag says whether
   * one is stored).
   */
  AWS_ACCOUNT_CREATED,
  /** An AWS account connection was changed; before and after as for its creation. */
  AWS_ACCOUNT_UPDATED,
  /** An AWS account connection and its encrypted secret access key were deleted. */
  AWS_ACCOUNT_DELETED,
  /**
   * An AWS account connection test ran (saved or unsaved values); target the connection or its
   * name, the reason is the outcome (status and reason codes per region and service).
   */
  AWS_ACCOUNT_TESTED,
  /**
   * A saved topology map was created, replaced or deleted (docs/25 section 2.4, ADR-0011 C-322,
   * SEC-133); target the map, before and after: name, description, scope, layout mode and the count
   * of positions.
   */
  TOPOLOGY_MAP_CHANGED,
  /**
   * A facility site, room, rack, structure or rack item was created, changed or deleted (docs/25
   * section 3.4, SEC-133); target type {@code facility_<kind>} and the object, before and after:
   * the changed fields (names, labels, positions, the mounted entity id).
   */
  FACILITY_CHANGED,
  /**
   * A facility CSV import ran, dry run or not (docs/25 section 3.4, SEC-133); after: rows, created,
   * updated, failed and the sites, rooms and racks created; never the CSV text.
   */
  FACILITY_IMPORTED,
  /**
   * A user's personal alert subscriptions changed (C-284 (6)); target user, before and after: the
   * subscriptions ({@code kind}, {@code app_id}, {@code app_group}, {@code min_severity}, {@code
   * include_resolved}), never an address.
   */
  USER_SUBSCRIPTIONS_CHANGED,
  /**
   * A user was deleted (WO-26, ADR-0010 C-136 (3)): the row is anonymised and disabled, its
   * sessions revoked; the target name is the name it had.
   */
  USER_DELETED,

  // Applications and instances (16 §11.1 group 앱·인스턴스; WO-26 lane C): app, env
  /** An application was created by an administrator ({@code POST /apps}). */
  APP_CREATED,
  /**
   * An application's settings changed ({@code PATCH /apps/{appId}}, a service Apdex T override);
   * the changed fields before and after are recorded.
   */
  APP_UPDATED,
  /** An application was deleted: its tokens revoked, sessions closed, data left to its TTL. */
  APP_DELETED,
  /** A queued registration was approved: the application exists and a token was issued. */
  APP_APPROVED,
  /** A queued registration was rejected (the request row is deleted). */
  APP_REJECTED,
  /** An instance was archived by an operator. */
  INSTANCE_ARCHIVED,
  /** An archived instance was deleted by an administrator. */
  INSTANCE_DELETED,
  /**
   * A deploy marker or custom event was created ({@code POST /events}, 14 §4.12 {@code
   * event.create}); the actor is the user, or the agent token's prefix (02 C-12). Not in the 16
   * §11.1 table yet (reported to the PM with WO-26).
   */
  EVENT_CREATED,
  /** A deploy marker or custom event was deleted ({@code DELETE /events/{eventId}}). */
  EVENT_DELETED,

  // Commands (16 §11.1 group 명령·설정, §5.7; WO-26 lane B): instance, command id; never a result
  // body or an argument value
  /** A command was requested and queued (type, instance). */
  COMMAND_REQUESTED,
  /** A queued command was sent on the instance's session. */
  COMMAND_SENT,
  /** A command's result was received and stored encrypted (size, truncated). */
  COMMAND_COMPLETED,
  /**
   * A command was refused: by the server before it was queued (role, offline, one in flight, rate
   * limit) or by the agent ({@code REJECTED}, {@code COOLDOWN}); the reason is the code.
   */
  COMMAND_REJECTED,
  /** A command expired: not sent within its TTL, no result in time, or its session ended. */
  COMMAND_EXPIRED,
  /** A command's result was viewed (requester or administrator). */
  COMMAND_RESULT_VIEWED,
  /**
   * A heap dump was requested (ADR-0010 C-282 (3), SEC-94): instance, command id; besides {@link
   * #COMMAND_REQUESTED}.
   */
  HEAP_DUMP_REQUESTED,
  /** A stored heap dump was downloaded (decrypted): instance, command id, bytes. */
  HEAP_DUMP_DOWNLOADED,
  /** A stored heap dump was deleted by an administrator (its file and data key are destroyed). */
  HEAP_DUMP_DELETED,
  /**
   * A configuration change was pushed ({@code apply()}): keys, before and after (secret-like values
   * masked), the instances that are not sent a key because their allow list does not name it.
   */
  CONFIG_PUSH,
  /** A configuration change was reverted: a new change with the previous values (revert_of). */
  CONFIG_ROLLBACK,
  /** The kill switch was turned on ({@code enabled=false}) or off for an app's instances. */
  KILL_SWITCH,
  /**
   * A configuration change touched the custom method instrumentation keys of an application (16
   * §5.7); recorded besides {@link #CONFIG_PUSH} once its instances answered (applied: success,
   * refused: rejected; ADR-0010 C-238 (8)), with only those keys (before and after masked like
   * {@link #CONFIG_PUSH}: class and method patterns) and {@code _outcome} (counts, per-instance
   * status and rejection code).
   */
  CUSTOM_METHOD_CHANGED,

  // Configuration change control (16 §11.1 group 설정 변경 통제; WO-26 lane B): app, change id
  /** A configuration change was proposed (reason, diff); not applied yet. */
  CONFIG_CHANGE_CREATED,
  /**
   * The results of a configuration change are in (every pushed instance answered, timed out or went
   * offline): per-instance status and rejected keys, never values.
   */
  CONFIG_CHANGE_APPLIED,

  // Sensitive views (16 §11.1 group 민감 열람; WO-23): type, tx_id
  /**
   * Sensitive data was shown: {@code type = sql_params_full} for bind parameters in {@code full}
   * mode (16 §6.7, 14 §7.3); {@code env_dump} and {@code thread_dump} for command results (16 §5.7,
   * WO-26; a thread stack counts as a thread dump), with the command id.
   */
  SENSITIVE_VIEW,

  // Exports (16 §11.1 group 내보내기; WO-23): view, filters, rows
  /**
   * A list or a single record was exported (14 §4.17, SEC-63): the view, the filter names, the row
   * count and {@code format=csv|json} (ADR-0010 C-176 (1)).
   */
  EXPORT_CSV,
  /** The audit log was queried ({@code GET /admin/audit}): the filters and the row count. */
  AUDIT_LOG_VIEWED,
  /** The audit log was exported ({@code GET /admin/audit/export}): the filters and the rows. */
  AUDIT_LOG_EXPORTED,

  // Privacy and retention (16 §11.1 group 개인정보·보존; WO-28)
  /** The server's privacy defaults changed ({@code PUT /admin/settings/privacy}). */
  PRIVACY_SETTING_CHANGED,
  /** A retention period changed ({@code PUT /admin/settings/retention}): before and after. */
  RETENTION_CHANGED,
  /**
   * The emergency retention dropped a daily partition because the disk was above the emergency
   * ratio (13 §8): table, partition, disk ratio.
   */
  RETENTION_EMERGENCY_DROP,
  /**
   * A privacy deletion was requested: subject type, the SHA-256 of the value (never the value),
   * range, job id.
   */
  PRIVACY_DELETE_REQUESTED,
  /** A privacy deletion job ended: status, tables and rows affected. */
  PRIVACY_DELETE_COMPLETED,

  // Alert rules, acknowledgements and mutes (16 §11.1 group 알림; WO-25): target rule or mute
  /** An alert rule was created (by hand, as a clone or from a template). */
  RULE_CREATED,
  /** An alert rule was changed or enabled (the version after the change). */
  RULE_UPDATED,
  /** An alert rule was deleted (kept for its history, soft delete). */
  RULE_DELETED,
  /** An alert rule was disabled. */
  RULE_DISABLED,
  /** A firing alert was acknowledged (F-S26); the note is not recorded, only its length. */
  RULE_ACKED,
  /** A one-off mute was created (target, range; the reason is not recorded, only its length). */
  MUTE_CREATED,
  /** A one-off mute was deleted. */
  MUTE_DELETED,
  /**
   * An acknowledgement was taken back: ACKED became FIRING again (ADR-0010 C-285 (4)); the note is
   * not recorded.
   */
  RULE_UNACKED,
  /**
   * A maintenance window was created (ADR-0010 C-285 (2)): scope ids, schedule; the reason is not
   * recorded, only its length.
   */
  MAINTENANCE_CREATED,
  /** A maintenance window was changed or ended early (before and after, ids and times only). */
  MAINTENANCE_CHANGED,
  /** A maintenance window was deleted. */
  MAINTENANCE_DELETED,

  // Alert channels (16 §11.1 group 알림; WO-25 lane B): target channel
  /** A notification channel was created (type and masked target only, never the secret). */
  CHANNEL_CREATED,
  /** A notification channel was changed (the names of the changed fields only). */
  CHANNEL_UPDATED,
  /** A notification channel was deleted (its secrets are destroyed). */
  CHANNEL_DELETED,
  /** A test notification was sent to a channel; the reason is the outcome (status, error code). */
  CHANNEL_TEST_SENT,
  /** A webhook signing key was rotated; the previous key stays valid for 7 days (16 §8.4). */
  CHANNEL_SIGNING_KEY_ROTATED,

  // SLOs (16 §11.1 group 알림, ADR-0010 C-285 (9)): target slo (id, name); operator text and ids
  /** An SLO was created (its fields). */
  SLO_CREATED,
  /** An SLO was changed (the changed fields, before and after). */
  SLO_CHANGED,
  /** An SLO was deleted with its alert rules (its fields and the deleted rule ids). */
  SLO_DELETED,

  // Incidents (16 §11.1 group 알림, ADR-0010 C-285 (8)): target incident (id, INC-<n>); texts as
  // lengths only
  /** An incident was declared (by hand, from an alert, or automatically with actor system). */
  INCIDENT_DECLARED,
  /**
   * An incident was changed (status, severity, commander, applications, channels, start, texts as
   * lengths), a note was added or deleted, or an alert was linked or unlinked by a user ({@code
   * after.change}).
   */
  INCIDENT_UPDATED,
  /** An incident was deleted with its notes and links (administrators). */
  INCIDENT_DELETED,

  // System (16 §11.1 group 시스템)
  /** The first administrator was created through the setup token or unattended setup (SEC-47). */
  SETUP_COMPLETED,
  /** A TLS certificate was reloaded (listener, new expiry), by the file watch or the API. */
  TLS_RELOADED,
  /** Stored secrets were re-encrypted with a new master key (key ids only, rows per table). */
  MASTER_KEY_ROTATED,
  /** The server finished starting (version). */
  SERVER_STARTED,
  /** A PostgreSQL or ClickHouse schema version was applied (store, version). */
  MIGRATION_APPLIED,
  /**
   * The menu display setting changed ({@code PUT /admin/ui/menu}, ADR-0011 C-332 (1), SEC-139):
   * hidden areas and screens before and after. Hiding is display only, never a permission.
   */
  UI_MENU_CHANGED,

  // Operations (argos-admin and the nightly jobs; ADR-0010 C-220 (3))
  /** Rollup partitions were rebuilt ({@code argos-admin rollup rebuild}): date, tables, digests. */
  ROLLUP_REBUILT,
  /** A consistency check ran (nightly job or {@code argos-admin consistency check}). */
  CONSISTENCY_CHECKED,
  /** Apdex T was re-applied to stored transactions ({@code argos-admin apdex reapply}). */
  APDEX_REAPPLIED,
  /**
   * An {@code argos-admin} subcommand without an event of its own ran: target type {@code cli},
   * target name the subcommand.
   */
  ADMIN_COMMAND_EXECUTED
}
