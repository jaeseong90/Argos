/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ops.migration;

import static io.argos.server.ops.migration.MigrationApps.pg;
import static io.argos.server.ops.migration.MigrationApps.pgScalar;
import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.bootstrap.StartupSequence;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The server on empty PostgreSQL 16 and ClickHouse 26.8 (Testcontainers, pinned images): the
 * migration phases create every object of PostgreSQL V001 and ClickHouse V001, a second start
 * applies nothing (T-SV-001), the owner connections are closed after the phases and the runtime
 * pool runs as {@code argos_app} (C-11).
 */
@Tag("req:N-22")
@Tag("req:DSN-12-15")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MigrationStartupIT {

  /**
   * The PostgreSQL scripts of db/pg: V001 (13 §12, WO-20), V002 (authentication, WO-24) and V003
   * (dict_kind 'pool', ADR-0010 C-101, and apps.registered_from_app_id, C-155; WO-21), V004
   * (pending_registrations.home_app_id, WO-22), V005 ({@code reconcile_results}, WO-27) and V006
   * ({@code service_apdex_overrides}, WO-27), V007 (alert engine: {@code alert_states}, {@code
   * mutes}, WO-25), V008 (alert channels: {@code webhook_signing_keys}, WO-25) and V009 ({@code
   * alert_events.reason}, ADR-0010 C-227 (3), WO-38), V010 (agent token revocation columns), V011
   * (commands and config changes) and V012 (app management: {@code apps.app_packages}, soft delete,
   * WO-26), V013 (audit query indexes, application salts, WO-28), V014 (privacy job columns, audit
   * partition floor, WO-28), V015 ({@code dashboards}, user-defined dashboards, ADR-0010 C-266),
   * V016 ({@code error_issue_status} and {@code error_issue_history}, error issue status, C-266),
   * V017 (alert routing: {@code notification_policies}, {@code inhibition_rules}, {@code
   * alert_policy_history}, C-274), V018 (reports: {@code report_schedules}, {@code reports}, {@code
   * report_deliveries}, C-275), V019 (per-application user permissions: {@code users.app_scope},
   * {@code user_app_grants}, C-276), V020 (diagnostic command types and {@code profiling_sessions},
   * C-279), V021 ({@code crash_reports}, C-282 (2)), V022 ({@code heap_dumps} and the heap dump
   * command type, C-282 (3)), V023 (teams, members, team services, team dashboards and {@code
   * users.email}, C-284 (1) to (4)), V024 (team notification settings, personal alert subscriptions
   * and the delivery target columns, C-284 (5) to (7)), V025 (outage preparedness: {@code
   * maintenance_windows} replacing {@code mutes}, {@code alert_event_captures}, C-285 (2) to (6)),
   * V026 (incidents, C-285 (8)), V027 ({@code slos}, C-285 (9)).
   */
  static final List<String> PG_VERSIONS =
      List.of(
          "001",
          "002",
          "003",
          "004",
          "005",
          "006",
          "007",
          "008",
          "009",
          "010",
          "011",
          "012",
          "013",
          "014",
          "015",
          "016",
          "017",
          "018",
          "019",
          "020",
          "021",
          "022",
          "023",
          "024",
          "025",
          "026",
          "027",
          // V028: the entity catalog (ADR-0011 C-295 (1), C-301).
          "028",
          // V029: the series dictionary of the generic metric store (ADR-0011 C-295 (2)).
          "029",
          // V030: the database monitoring targets of the integrations runner (C-295 (4)).
          "030",
          // V031: group-by values of metric_query alert units (C-295 (3)).
          "031",
          // V032: Database Monitoring texts, settings, indexes and APM links (C-306).
          "032",
          // V033: Database Monitoring missing index suggestions (C-306).
          "033",
          // V034 to V036: network device monitoring (ADR-0011 C-307): credentials, devices and
          // the entity kinds (V034), inventory and dependencies (V035), discovery and the default
          // inhibition rules (V036).
          "034",
          "035",
          "036",
          // V037: SNMP trap severity overrides (ADR-0011 C-307, NDM-TRAP).
          "037",
          // V038: instances.status_cause, the liveness cause (ADR-0011 C-320, JP0-DOWN).
          "038",
          // V039: user_preferences, alert sound and desktop notification settings (C-313).
          "039",
          // V040: facility sites, rooms, racks, structures, rack items and saved topology maps
          // (ADR-0011 C-322, docs/25).
          "040",
          // V041: Database Monitoring events, replication roles, plan cost baselines and table
          // statistics (ADR-0011 C-323).
          "041",
          // V042: CloudWatch settings of AWS-hosted targets and RDS events (docs/21 section 5.4).
          "042",
          // V043: stored Database Monitoring recommendations (ADR-0011 C-326, docs/26 2.6).
          "043",
          // V044: manual topology links and saved map annotations (ADR-0011 C-327, docs/26 3.4).
          "044",
          // V045: the Kafka cluster, broker and consumer group entity kinds (ADR-0011
          // C-333).
          "045",
          // V046: the teams and affected entities of an incident (ADR-0011 C-337).
          "046",
          // V047: AWS account connections for EC2 and MSK (ADR-0011 C-334).
          "047",
          // V048: Kafka clusters of the Kafka integration and their teams (ADR-0011 C-335).
          "048",
          // V049: host agents and host tokens (ADR-0011 C-336).
          "049",
          // V050: host-to-token binding and the teams of a host token (ADR-0011 C-339, C-341).
          "050",
          // V051: nginx_5xx_rate in the default host inhibition (ADR-0011 C-340).
          "051",
          // V052: collection profiles and the settings sync of host agents (ADR-0011 C-342).
          "052",
          // V053: http_check_down and the host agent health templates in the default host
          // inhibition (ADR-0011 C-343 (2), (4)).
          "053",
          // V054: enrollment codes of the one-command installation (ADR-0011 C-346).
          "054",
          // V055: the aws_resource entity kind, generated external ids and the EC2 agent
          // templates in the default host inhibition (ADR-0011 C-347).
          "055");

  /**
   * The bundled ClickHouse scripts: V001, V002 (ingest columns, ADR-0010 C-144, WO-21), V003
   * ({@code instance_stat_1h}, C-212 (1), WO-27), V004 ({@code logs}, C-280) and V005 ({@code
   * gc_events}, C-282 (1)).
   */
  static final List<String> CH_VERSIONS =
      List.of(
          "V001",
          "V002",
          "V003",
          "V004",
          "V005",
          // V006: metric_point and its rollups (ADR-0011 C-295 (2)).
          "V006",
          // V007: the DBM tables (ADR-0011 C-306).
          "V007",
          // V008: xlog.jdbc_issues and the JDBC_ISSUE step type (ADR-0011 C-310).
          "V008",
          // V009: ndm_trap, the received SNMP traps (ADR-0011 C-307).
          "V009",
          // V010: ndm_event, the network device and interface state events (ADR-0011 C-307).
          "V010",
          // V011: the host agent's entity, source, file and attributes of logs (ADR-0011 C-340).
          "V011",
          // V012: host_processes, the host agent's top processes (ADR-0011 C-343 (1)).
          "V012");

  /**
   * The 13 §12 tables of V001 (ADR-0010 C-98) and {@code user_permissions} and {@code
   * login_failures_unknown} of V002 (WO-24), {@code reconcile_results} of V005 and {@code
   * service_apdex_overrides} of V006 (WO-27), {@code alert_states} and {@code mutes} of V007 and
   * {@code webhook_signing_keys} of V008 (WO-25), {@code app_config} of V011 (WO-26), {@code
   * dashboards} of V015 and {@code error_issue_status} and {@code error_issue_history} of V016
   * (ADR-0010 C-266).
   */
  static final List<String> PG_TABLES =
      List.of(
          "agent_tokens",
          // V025 (C-285 (6)): the automatic evidence of a critical firing.
          "alert_event_captures",
          "alert_events",
          "alert_policy_history",
          "alert_rule_history",
          "alert_rules",
          "alert_states",
          "app_config",
          "apps",
          "audit_logs",
          // V047 (ADR-0011 C-334): AWS account connections for EC2 and MSK.
          "aws_accounts",
          "ch_schema_history",
          "command_results",
          "commands",
          "config_change_results",
          "config_changes",
          "crash_reports",
          "dashboard_teams",
          "dashboards",
          // V032 (ADR-0011 C-306): Database Monitoring.
          "dbm_apm_links",
          // V041 (ADR-0011 C-323): events, plan baselines, roles and table statistics.
          "dbm_events",
          "dbm_indexes",
          // V033 (C-306): the optimizer's missing index suggestions.
          "dbm_missing_indexes",
          "dbm_plan_baselines",
          "dbm_query_text",
          // V043 (C-326): stored recommendations and the last evaluation per database.
          "dbm_recommendation_runs",
          "dbm_recommendations",
          "dbm_roles",
          "dbm_settings",
          "dbm_settings_history",
          "dbm_table_stats",
          "dictionary",
          // V028 (ADR-0011 C-295 (1), C-301): the entity catalog.
          // V054 (ADR-0011 C-346): enrollment codes and their uses.
          "enrollment_codes",
          "enrollment_uses",
          "entities",
          "entity_aliases",
          "entity_relations",
          "entity_sources",
          "entity_tags",
          "error_groups",
          "error_issue_history",
          "error_issue_status",
          "events",
          // V040 (ADR-0011 C-322): the facility views.
          "facility_rack_items",
          "facility_racks",
          "facility_rooms",
          "facility_sites",
          "facility_structures",
          "heap_dumps",
          // V052 (ADR-0011 C-342): collection profiles, their versions and hosts, the sync.
          "host_agent_profile_hosts",
          "host_agent_profile_versions",
          "host_agent_profiles",
          "host_agent_sync",
          // V049 (ADR-0011 C-336): host agents and host tokens.
          "host_agents",
          // V050 (ADR-0011 C-341 (1)): the teams of a host token.
          "host_token_teams",
          "host_tokens",
          "incident_alerts",
          "incident_apps",
          "incident_channels",
          // V046 (ADR-0011 C-337): the affected entities of an incident.
          "incident_entities",
          // V046 (ADR-0011 C-337): the teams of an incident.
          "incident_teams",
          "incident_timeline",
          "incidents",
          "inhibition_rules",
          "instances",
          // V030 (ADR-0011 C-295 (4)): database monitoring targets.
          // V042 (docs/21 section 5.4): the CloudWatch settings of AWS-hosted targets.
          "integration_cloudwatch",
          "integration_targets",
          // V048 (ADR-0011 C-335): Kafka clusters of the Kafka integration and their teams.
          "kafka_cluster_teams",
          "kafka_clusters",
          "login_failures_unknown",
          // V025 (C-285 (2)): maintenance windows; the V007 mutes table moved into it.
          "maintenance_windows",
          // V029 (ADR-0011 C-295 (2)): the generic metric store's series dictionary.
          "metric_names",
          "metric_series",
          // V034 to V036 (ADR-0011 C-307): network device monitoring.
          "ndm_credentials",
          "ndm_dependencies",
          "ndm_devices",
          "ndm_discovery_ranges",
          "ndm_discovery_results",
          "ndm_discovery_runs",
          "ndm_hardware",
          "ndm_interfaces",
          "ndm_ip_addresses",
          "ndm_neighbors",
          // V037 (ADR-0011 C-307, NDM-TRAP): trap severity overrides.
          "ndm_trap_overrides",
          "notification_channels",
          "notification_deliveries",
          "notification_policies",
          "pending_registrations",
          "privacy_jobs",
          "profiling_sessions",
          "reconcile_results",
          "report_deliveries",
          "report_schedules",
          "reports",
          "service_apdex_overrides",
          "settings",
          "slos",
          "team_apps",
          // V028 (ADR-0011 C-289): the databases of a team.
          "team_entities",
          "team_members",
          "team_notification_channels",
          "team_notification_settings",
          "teams",
          // V044 (ADR-0011 C-327): manual topology links.
          "topology_manual_links",
          // V040 (ADR-0011 C-322): saved network topology maps.
          "topology_maps",
          "user_alert_subscriptions",
          "user_app_grants",
          "user_permissions",
          // V039 (ADR-0011 C-313): alert sound and desktop notification settings.
          "user_preferences",
          "user_sessions",
          "users",
          "webhook_signing_keys");

  private static final Pattern CREATED =
      Pattern.compile(
          "^CREATE (?:TABLE|MATERIALIZED VIEW) IF NOT EXISTS argos\\.([a-z0-9_]+)",
          Pattern.MULTILINE);

  /** The start steps of the migration lane (other test configurations may add probe steps). */
  private static final Set<String> MIGRATION_STEPS =
      Set.of("postgres-flyway", "postgres-runtime-pool", "clickhouse-migration");

  private static ServerTestEnvironment env;
  private static final MigrationTimings TIMINGS =
      new MigrationTimings(
          "path-1-empty", "T-ST-052 path 1 and T-SV-001: empty databases, two starts");

  @BeforeAll
  static void startDatabases() {
    env = ServerTestEnvironment.start();
  }

  @AfterAll
  static void stopDatabases() {
    if (env != null) {
      env.close();
    }
    TIMINGS.write();
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-001/T-ST-052 empty databases: the first start creates every V001 object, the second"
          + " applies nothing and leaves both histories unchanged")
  void twoStartsOnEmptyDatabases() throws Exception {
    List<String> flywayBefore;
    List<String> chBefore;
    try (ConfigurableApplicationContext ctx = MigrationApps.start(env)) {
      PostgresMigrationPhase.Result flyway = ctx.getBean(PostgresMigrationPhase.class).lastResult();
      ClickHouseMigrationRunner.Result ch =
          ctx.getBean(ClickHouseMigrationPhase.class).lastResult();
      assertThat(flyway.migrationsExecuted()).isEqualTo(PG_VERSIONS.size());
      assertThat(flyway.schemaVersion()).isEqualTo(PG_VERSIONS.get(PG_VERSIONS.size() - 1));
      assertThat(ch.applied())
          .extracting(ClickHouseMigrationRunner.Applied::version)
          .containsExactlyElementsOf(CH_VERSIONS);
      TIMINGS.flyway("empty, start 1", flyway);
      TIMINGS.clickHouse("empty, start 1", ch);
      for (StartupSequence.StepResult r : ctx.getBean(StartupSequence.class).results()) {
        if (MIGRATION_STEPS.contains(r.name())) {
          TIMINGS.row(
              "empty, start 1",
              "phase",
              r.phase() + " " + r.name(),
              r.durationMillis(),
              "start step");
        }
      }
      assertThat(ctx.getBeanDefinitionNames())
          .as("no Flyway bean or auto-configuration: Flyway runs in the phase only")
          .noneMatch(n -> n.toLowerCase(Locale.ROOT).contains("flyway"));

      assertPostgresSchema();
      assertAlertEventReason();
      assertInstanceStatusCause();
      assertUserPreferences();
      assertFacilityTopology();
      assertClickHouseSchema();
      assertConnections(ctx);
      flywayBefore = flywayHistory();
      chBefore = chHistory();
    }

    long start = System.nanoTime();
    try (ConfigurableApplicationContext ctx = MigrationApps.start(env)) {
      long ms = (System.nanoTime() - start) / 1_000_000;
      assertThat(ctx.getBean(PostgresMigrationPhase.class).lastResult().migrationsExecuted())
          .isZero();
      ClickHouseMigrationRunner.Result ch =
          ctx.getBean(ClickHouseMigrationPhase.class).lastResult();
      assertThat(ch.applied()).isEmpty();
      assertThat(ch.recreated()).isFalse();
      assertThat(flywayHistory()).isEqualTo(flywayBefore);
      assertThat(chHistory()).isEqualTo(chBefore);
      for (StartupSequence.StepResult r : ctx.getBean(StartupSequence.class).results()) {
        if (MIGRATION_STEPS.contains(r.name())) {
          TIMINGS.row(
              "empty, start 2",
              "phase",
              r.phase() + " " + r.name(),
              r.durationMillis(),
              "nothing to apply");
        }
      }
      TIMINGS.row("empty, start 2", "server", "whole start (context refresh)", ms, "");
    }
  }

  private static void assertPostgresSchema() throws Exception {
    List<String> tables =
        pg(
            env,
            PgAccount.OWNER,
            "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                + " WHERE n.nspname = 'argos' AND c.relkind IN ('r', 'p') AND NOT c.relispartition"
                + " AND c.relname <> 'flyway_schema_history' ORDER BY 1");
    assertThat(tables).containsExactlyElementsOf(PG_TABLES);
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT c.relname FROM pg_class c JOIN pg_inherits i ON i.inhrelid = c.oid"
                    + " WHERE i.inhparent IN ('argos.alert_events'::regclass,"
                    + " 'argos.audit_logs'::regclass) ORDER BY 1"))
        .as("current and next two monthly partitions")
        .hasSize(6)
        .allMatch(n -> n.matches("(alert_events|audit_logs)_p\\d{6}"));
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT string_agg(e.enumlabel, ',' ORDER BY e.enumsortorder) FROM pg_enum e"
                    + " JOIN pg_type t ON t.oid = e.enumtypid WHERE t.typname = 'dict_kind'"))
        .as("C-16, and 'pool' of V003 (ADR-0010 C-101)")
        .isEqualTo(
            "service,sql,class,method,thread,host,frame,metric,error_group,db_target,app_version,"
                + "pool");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT data_type || ' ' || is_nullable FROM information_schema.columns"
                    + " WHERE table_schema = 'argos' AND table_name = 'apps'"
                    + " AND column_name = 'registered_from_app_id'"))
        .as("V003 apps.registered_from_app_id (ADR-0010 C-155)")
        .isEqualTo("integer YES");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT c.confdeltype::text || ' ' || r.relname || ' ' || a.attname"
                    + " FROM pg_constraint c JOIN pg_class r ON r.oid = c.confrelid"
                    + " JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = c.conkey[1]"
                    + " WHERE c.conrelid = 'argos.apps'::regclass AND c.contype = 'f'"))
        .as("its foreign key to apps(id), ON DELETE SET NULL (C-155 (5))")
        .isEqualTo("n apps registered_from_app_id");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT n.nspname FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace"
                    + " WHERE e.extname = 'pg_trgm'"))
        .isEqualTo("argos");
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'argos' AND indexname LIKE 'ix\\_%'"
                    + " AND tablename NOT LIKE '%\\_p______' ORDER BY 1"))
        .containsExactly(
            "ix_agent_tokens_app",
            // V025 (C-285 (6)): the captures of an event and their retention.
            "ix_alert_event_captures_created",
            "ix_alert_event_captures_event",
            "ix_alert_events_app_ts",
            "ix_alert_events_rule_ts",
            // V017 (C-274): the routing change history.
            "ix_alert_policy_history_changed",
            "ix_alert_rules_app",
            "ix_alert_states_active",
            // V013 (WO-28): audit query filters.
            "ix_audit_action_ts",
            "ix_audit_actor_ts",
            "ix_audit_target_ts",
            "ix_audit_ts",
            // V011 (WO-26): commands and config changes.
            "ix_commands_inflight",
            "ix_commands_instance_requested",
            "ix_commands_requested",
            "ix_config_change_results_awaiting",
            "ix_config_change_results_instance",
            "ix_config_changes_app_requested",
            // V021 (C-282 (2)): crash reports per application and per instance.
            "ix_crash_reports_app",
            "ix_crash_reports_instance",
            // V023 (C-284 (3)): the dashboards shared with a team.
            "ix_dashboard_teams_team",
            // V015 (C-266): user-defined dashboards.
            "ix_dashboards_owner_updated",
            "ix_dashboards_shared_updated",
            // V032 (ADR-0011 C-306): Database Monitoring links, query texts and settings history.
            "ix_dbm_apm_links_signature",
            // V041 (C-323): DBM events by entity, cluster and time, plan baselines by last seen.
            "ix_dbm_events_cluster",
            "ix_dbm_events_entity",
            "ix_dbm_events_ts",
            "ix_dbm_plan_baselines_seen",
            "ix_dbm_query_text_last_seen",
            // V043 (C-326): open recommendations by database, resolved ones by resolution time.
            "ix_dbm_recommendations_open",
            "ix_dbm_recommendations_resolved",
            "ix_dbm_settings_history_changed",
            "ix_dbm_settings_history_entity",
            "ix_deliveries_channel_sent",
            "ix_deliveries_event",
            "ix_deliveries_sent",
            // V028 (ADR-0011 C-295 (1)): the db_target rows of the entity catalog's backfill.
            "ix_dictionary_db_target",
            "ix_dictionary_last_seen",
            "ix_dictionary_text_trgm",
            // V054 (ADR-0011 C-346): codes by kind, the open codes of the 1-minute wipe and the
            // 100-code limit, and the latest uses of a code.
            "ix_enrollment_codes_kind",
            "ix_enrollment_codes_open",
            "ix_enrollment_uses_code",
            // V028: the entity catalog's aliases and incoming relations.
            "ix_entity_aliases_entity",
            "ix_entity_relations_to",
            // V016 (C-266): error issue status and its history.
            "ix_error_issue_history_group",
            "ix_error_issue_status_app_status",
            "ix_events_app_ts",
            // V040 (ADR-0011 C-322): rack items of a rack and of an entity, structures of a room.
            "ix_facility_rack_items_entity",
            "ix_facility_rack_items_rack",
            "ix_facility_structures_room",
            // V022 (C-282 (3)): heap dumps per instance and the open ones.
            "ix_heap_dumps_instance",
            "ix_heap_dumps_open",
            // V052 (ADR-0011 C-342): the hosts of a profile, the sync rows of a token.
            "ix_host_agent_profile_hosts_profile",
            "ix_host_agent_sync_token",
            // V049 (ADR-0011 C-336): revoked host tokens.
            "ix_host_tokens_revoked",
            // V026 (C-285 (8)): incidents, their applications, alerts and timeline.
            "ix_incident_alerts_event",
            "ix_incident_apps_app",
            // V046 (ADR-0011 C-337): the incidents of a team.
            "ix_incident_teams_team",
            "ix_incident_timeline_incident",
            "ix_incidents_open",
            "ix_incidents_started",
            "ix_instances_app_status",
            "ix_login_failures_unknown_last_failed",
            // V025 (C-285 (2)): maintenance windows by end (the V007 mutes index went with mutes).
            "ix_maintenance_windows_ends",
            // V029 (ADR-0011 C-295 (2)): the series of a name and of an entity, by last_seen.
            "ix_metric_series_entity",
            "ix_metric_series_last_seen",
            "ix_metric_series_name_entity",
            // V034 to V036 (ADR-0011 C-307): network device monitoring.
            "ix_ndm_dependencies_parent",
            "ix_ndm_devices_engine",
            "ix_ndm_discovery_results_seen",
            "ix_ndm_discovery_runs_range",
            "ix_ndm_interfaces_entity",
            "ix_ndm_ip_addresses_address",
            "ix_pending_registrations_last_attempt",
            // V014 (WO-28): unfinished privacy deletion jobs.
            "ix_privacy_jobs_open",
            // V020 (C-279): profiling sessions per instance and by status.
            "ix_profiling_sessions_instance",
            "ix_profiling_sessions_status",
            "ix_reconcile_results_day",
            // V018 (C-275): reports, their schedules and deliveries.
            "ix_report_deliveries_report",
            "ix_report_deliveries_schedule",
            "ix_reports_app_created",
            "ix_reports_created",
            "ix_reports_schedule",
            // V027 (C-285 (9)): the SLOs of a team.
            "ix_slos_team",
            // V023 (C-284 (1)): the teams of an application, of a group and of a user.
            "ix_team_apps_app",
            "ix_team_apps_group",
            // V028 (ADR-0011 C-289): the teams of an entity.
            "ix_team_entities_entity",
            "ix_team_members_user",
            // V024 (C-284 (5)): the teams that use a channel.
            "ix_team_notification_channels_channel",
            // V044 (ADR-0011 C-327): the manual topology links of a device, either end.
            "ix_topology_manual_links_a",
            "ix_topology_manual_links_b",
            "ix_user_sessions_family",
            "ix_user_sessions_user");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT count(*) FROM pg_tables WHERE schemaname = 'argos'"
                    + " AND tableowner <> current_user"))
        .as("the owner owns every table")
        .isEqualTo("0");
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'argos'"
                    + " AND tablename = 'integration_targets' ORDER BY 1"))
        .as("V030 (ADR-0011 C-295 (4)): one target per server instance, names unique ignoring case")
        .containsExactly(
            "integration_targets_pkey",
            "ux_integration_targets_identity",
            "ux_integration_targets_name_lower");
    String installedBy =
        pgScalar(
            env,
            PgAccount.OWNER,
            "SELECT installed_by FROM argos.flyway_schema_history WHERE version = '001'");
    assertThat(installedBy).isEqualTo(PgAccount.OWNER.user());
  }

  /**
   * V038 (T-SV-379a, ADR-0011 C-320): {@code instances.status_cause} VARCHAR(32), nullable, with
   * its column comment; {@code instances.status} still has no CHECK, so {@code BUSY} is stored as
   * is; the commands CHECKs take {@code active_profile} and its codes {@code not_active} and {@code
   * not_found} (C-319); running the script again changes nothing. The probe row is rolled back.
   */
  private static void assertInstanceStatusCause() throws Exception {
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT data_type || ' ' || character_maximum_length || ' ' || is_nullable"
                    + " FROM information_schema.columns WHERE table_schema = 'argos'"
                    + " AND table_name = 'instances' AND column_name = 'status_cause'"))
        .isEqualTo("character varying 32 YES");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT col_description('argos.instances'::regclass, a.attnum) FROM pg_attribute a"
                    + " WHERE a.attrelid = 'argos.instances'::regclass"
                    + " AND a.attname = 'status_cause'"))
        .contains("stream_closed")
        .contains("no_reconnect_after_restart");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT count(*) FROM pg_constraint WHERE conrelid = 'argos.instances'::regclass"
                    + " AND contype = 'c'"))
        .as("no CHECK on instances: BUSY needs no schema change")
        .isEqualTo("0");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                    + " WHERE conrelid = 'argos.commands'::regclass AND conname = 'ck_commands_type'"))
        .as("V038 adds the command type active_profile (C-319)")
        .contains("'active_profile'")
        .contains("'heap_dump'");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint"
                    + " WHERE conrelid = 'argos.commands'::regclass"
                    + " AND conname = 'ck_commands_error_code'"))
        .as("V038 adds the failure codes of active_profile (C-319)")
        .contains("'not_active'")
        .contains("'not_found'")
        .contains("'insufficient_space'");
    String script;
    try (var in =
        MigrationStartupIT.class.getResourceAsStream("/db/pg/V038__instance_status_cause.sql")) {
      assertThat(in).isNotNull();
      script = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
    try (Connection c = env.connect(PgAccount.OWNER)) {
      c.setAutoCommit(false);
      try (Statement st = c.createStatement()) {
        st.execute(script);
        st.executeUpdate("INSERT INTO argos.apps (name, env) VALUES ('v045-probe', 'prod')");
        st.executeUpdate(
            "INSERT INTO argos.instances (app_id, name, status, status_cause) SELECT id,"
                + " 'v045:1', 'BUSY', 'gc_pressure' FROM argos.apps WHERE name = 'v045-probe'");
      } finally {
        c.rollback();
      }
    }
  }

  /**
   * V039 (T-SV-379a, ADR-0011 C-313): {@code user_preferences} keyed by the user with ON DELETE
   * CASCADE, {@code prefs} JSONB that must be an object of at most 4 KiB (23514 otherwise),
   * argos_app may write it and argos_backup read it; running the script again changes nothing. The
   * probe rows are rolled back.
   */
  private static void assertUserPreferences() throws Exception {
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT string_agg(column_name || ' ' || data_type, ',' ORDER BY ordinal_position)"
                    + " FROM information_schema.columns WHERE table_schema = 'argos'"
                    + " AND table_name = 'user_preferences'"))
        .isEqualTo("user_id uuid,prefs jsonb,updated_at timestamp with time zone");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT confdeltype FROM pg_constraint WHERE conrelid ="
                    + " 'argos.user_preferences'::regclass AND contype = 'f'"))
        .as("ON DELETE CASCADE")
        .isEqualTo("c");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT has_table_privilege('argos_app', 'argos.user_preferences',"
                    + " 'INSERT,UPDATE,DELETE') AND has_table_privilege('argos_backup',"
                    + " 'argos.user_preferences', 'SELECT')"))
        .isEqualTo("t");
    String script;
    try (var in =
        MigrationStartupIT.class.getResourceAsStream("/db/pg/V039__user_preferences.sql")) {
      assertThat(in).isNotNull();
      script = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
    try (Connection c = env.connect(PgAccount.OWNER)) {
      c.setAutoCommit(false);
      try (Statement st = c.createStatement()) {
        st.execute(script);
        st.executeUpdate(
            "INSERT INTO argos.users (id, username, password_hash, role) VALUES"
                + " ('00000000-0000-4000-8000-000000000046', 'v046-probe', 'x', 'VIEWER')");
        st.executeUpdate(
            "INSERT INTO argos.user_preferences (user_id, prefs) VALUES"
                + " ('00000000-0000-4000-8000-000000000046', '{\"alert_scope\": \"my_teams\"}')");
        st.execute("SAVEPOINT too_large");
        try {
          st.executeUpdate(
              "UPDATE argos.user_preferences SET prefs = jsonb_build_object('x', repeat('a', 5000))"
                  + " WHERE user_id = '00000000-0000-4000-8000-000000000046'");
          throw new AssertionError("a prefs object above 4 KiB was stored");
        } catch (java.sql.SQLException e) {
          assertThat(e.getSQLState()).isEqualTo("23514");
          st.execute("ROLLBACK TO SAVEPOINT too_large");
        }
        st.executeUpdate(
            "DELETE FROM argos.users WHERE id = '00000000-0000-4000-8000-000000000046'");
        try (ResultSet rs =
            st.executeQuery(
                "SELECT count(*) FROM argos.user_preferences"
                    + " WHERE user_id = '00000000-0000-4000-8000-000000000046'")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).as("deleted with the user").isZero();
        }
      } finally {
        c.rollback();
      }
    }
  }

  /**
   * V040 (T-SV-400, ADR-0011 C-322): the five facility tables cascade from the site down, names are
   * unique ignoring case within their parent, the grid, U and JSON limits are CHECKs (23514),
   * argos_app may write and argos_backup read every table, deleting an entity keeps its rack item
   * as a deleted target (entity_id cleared, deleted_entity_id and the last name kept), and running
   * the script again changes nothing. The probe rows are rolled back.
   */
  private static void assertFacilityTopology() throws Exception {
    for (String t :
        List.of(
            "facility_sites",
            "facility_rooms",
            "facility_racks",
            "facility_structures",
            "facility_rack_items",
            "topology_maps")) {
      assertThat(
              pgScalar(
                  env,
                  PgAccount.OWNER,
                  "SELECT has_table_privilege('argos_app', 'argos."
                      + t
                      + "',"
                      + " 'SELECT,INSERT,UPDATE,DELETE') AND has_table_privilege('argos_backup',"
                      + " 'argos."
                      + t
                      + "', 'SELECT') AND NOT has_table_privilege('argos_backup',"
                      + " 'argos."
                      + t
                      + "', 'INSERT')"))
          .as(t + " grants")
          .isEqualTo("t");
    }
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT r.relname::text || ' ' || c.confdeltype::text FROM pg_constraint c"
                    + " JOIN pg_class r ON r.oid = c.conrelid JOIN pg_class f ON f.oid = c.confrelid"
                    + " WHERE c.contype = 'f' AND f.relname LIKE 'facility\\_%' ORDER BY 1"))
        .as("rooms, racks, structures and items go with their parent")
        .containsExactly(
            "facility_rack_items c",
            "facility_racks c",
            "facility_rooms c",
            "facility_structures c");
    String script;
    try (var in =
        MigrationStartupIT.class.getResourceAsStream("/db/pg/V040__facility_topology.sql")) {
      assertThat(in).isNotNull();
      script = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
    String site = "00000000-0000-4000-8000-000000000400";
    String room = "00000000-0000-4000-8000-000000000401";
    String rack = "00000000-0000-4000-8000-000000000402";
    try (Connection c = env.connect(PgAccount.OWNER)) {
      c.setAutoCommit(false);
      try (Statement st = c.createStatement()) {
        st.execute(script);
        st.executeUpdate(
            "INSERT INTO argos.facility_sites (id, name) VALUES ('" + site + "', 'Seoul DC')");
        st.executeUpdate(
            "INSERT INTO argos.facility_rooms (id, site_id, name, grid_cols, grid_rows) VALUES ('"
                + room
                + "', '"
                + site
                + "', 'Hall A', 20, 10)");
        st.executeUpdate(
            "INSERT INTO argos.facility_racks (id, room_id, name, x, y) VALUES ('"
                + rack
                + "', '"
                + room
                + "', 'A01', 0, 0)");
        st.executeUpdate(
            "INSERT INTO argos.entities (entity_id, kind, identity_key, name) VALUES"
                + " (400400400, 'host', 'v040-probe', 'db-host-01')");
        st.executeUpdate(
            "INSERT INTO argos.facility_rack_items (id, rack_id, u_start, u_size, face, kind,"
                + " entity_id) VALUES ('00000000-0000-4000-8000-000000000403', '"
                + rack
                + "', 10, 2, 'front', 'device', 400400400)");
        for (String bad :
            List.of(
                "INSERT INTO argos.facility_sites (id, name) VALUES"
                    + " ('00000000-0000-4000-8000-000000000409', 'SEOUL dc')",
                "INSERT INTO argos.facility_rooms (id, site_id, name, grid_cols, grid_rows) VALUES"
                    + " ('00000000-0000-4000-8000-000000000409', '"
                    + site
                    + "', 'Hall B', 61, 10)",
                "INSERT INTO argos.facility_racks (id, room_id, name, x, y, u_height) VALUES"
                    + " ('00000000-0000-4000-8000-000000000409', '"
                    + room
                    + "', 'A02', 1, 0, 61)",
                "INSERT INTO argos.facility_rack_items (id, rack_id, u_start, u_size, face, kind)"
                    + " VALUES ('00000000-0000-4000-8000-000000000409', '"
                    + rack
                    + "', 1, 1, 'front', 'blank')",
                "INSERT INTO argos.topology_maps (id, name, scope) VALUES"
                    + " ('00000000-0000-4000-8000-000000000409', 'Core', '[]')")) {
          st.execute("SAVEPOINT bad");
          try {
            st.executeUpdate(bad);
            throw new AssertionError("stored: " + bad);
          } catch (java.sql.SQLException e) {
            assertThat(e.getSQLState()).as(bad).isIn("23505", "23514");
            st.execute("ROLLBACK TO SAVEPOINT bad");
          }
        }
        st.executeUpdate("DELETE FROM argos.entities WHERE entity_id = 400400400");
        try (ResultSet rs =
            st.executeQuery(
                "SELECT entity_id IS NULL, deleted_entity_id, label FROM"
                    + " argos.facility_rack_items WHERE id = '00000000-0000-4000-8000-000000000403'")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getBoolean(1)).as("entity_id cleared").isTrue();
          assertThat(rs.getLong(2)).isEqualTo(400400400L);
          assertThat(rs.getString(3)).as("the last name kept").isEqualTo("db-host-01");
        }
        st.executeUpdate("DELETE FROM argos.facility_sites WHERE id = '" + site + "'");
        try (ResultSet rs =
            st.executeQuery(
                "SELECT (SELECT count(*) FROM argos.facility_rooms)"
                    + " + (SELECT count(*) FROM argos.facility_racks)"
                    + " + (SELECT count(*) FROM argos.facility_rack_items)")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).as("deleted with the site").isZero();
        }
      } finally {
        c.rollback();
      }
    }
  }

  /**
   * V009 (ADR-0010 C-227 (3), WO-38): {@code alert_events.reason VARCHAR(16)} NULL with a
   * closed-list CHECK on the partitioned parent and every partition; NULL and the listed codes are
   * accepted, any other value is refused (23514); running the script again changes nothing. The
   * probe rows are rolled back.
   */
  private static void assertAlertEventReason() throws Exception {
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT data_type || ' ' || character_maximum_length || ' ' || is_nullable"
                    + " FROM information_schema.columns WHERE table_schema = 'argos'"
                    + " AND table_name = 'alert_events' AND column_name = 'reason'"))
        .isEqualTo("character varying 16 YES");
    String checks =
        "SELECT count(*) FROM pg_constraint c JOIN pg_class r ON r.oid = c.conrelid"
            + " WHERE c.conname = 'ck_alert_events_reason' AND c.contype = 'c'"
            + " AND (r.oid = 'argos.alert_events'::regclass OR r.oid IN (SELECT inhrelid"
            + " FROM pg_inherits WHERE inhparent = 'argos.alert_events'::regclass))";
    assertThat(pgScalar(env, PgAccount.OWNER, checks))
        .as("the parent and its three monthly partitions")
        .isEqualTo("4");
    String script;
    try (var in =
        MigrationStartupIT.class.getResourceAsStream("/db/pg/V009__alert_event_reason.sql")) {
      assertThat(in).isNotNull();
      script = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
    try (Connection c = env.connect(PgAccount.OWNER)) {
      c.setAutoCommit(false);
      try (Statement st = c.createStatement()) {
        java.util.UUID rule = java.util.UUID.randomUUID();
        st.executeUpdate(
            "INSERT INTO argos.alert_rules (id, name, enabled, spec) VALUES ('"
                + rule
                + "', 'v009 probe', false, '{}'::jsonb)");
        for (String reason :
            List.of(
                "NULL",
                "'condition'",
                "'cleared'",
                "'escalated'",
                "'acked'",
                "'resolved'",
                "'target_gone'",
                "'rule_disabled'",
                "'rule_deleted'",
                "'no_data'",
                "'data_returned'",
                // V025 (ADR-0010 C-285 (4)): an acknowledgement taken back and one expired.
                "'unacked'",
                "'ack_expired'")) {
          st.executeUpdate(probeEvent(rule, reason));
        }
        java.sql.Savepoint sp = c.setSavepoint();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> st.executeUpdate(probeEvent(rule, "'flapping'")))
            .isInstanceOfSatisfying(
                java.sql.SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23514"))
            .hasMessageContaining("ck_alert_events_reason");
        c.rollback(sp);
        st.execute(script);
        try (ResultSet rs = st.executeQuery(checks)) {
          rs.next();
          assertThat(rs.getInt(1)).as("the script again: no second constraint").isEqualTo(4);
        }
        try (ResultSet rs =
            st.executeQuery(
                "SELECT count(*), count(reason) FROM argos.alert_events WHERE rule_id = '"
                    + rule
                    + "'")) {
          rs.next();
          assertThat(rs.getInt(1)).isEqualTo(13);
          assertThat(rs.getInt(2)).isEqualTo(12);
        }
      } finally {
        c.rollback();
      }
    }
  }

  private static String probeEvent(java.util.UUID rule, String reason) {
    return "INSERT INTO argos.alert_events (id, rule_id, from_state, to_state, ts, reason) VALUES"
        + " (gen_random_uuid(), '"
        + rule
        + "', 'OK', 'PENDING', now(), "
        + reason
        + ")";
  }

  private static void assertClickHouseSchema() {
    MigrationSource source = MigrationApps.bundled();
    MigrationCatalog catalog = MigrationCatalog.load(source, new SchemaTemplates(source));
    Set<String> expected = new LinkedHashSet<>();
    for (SchemaScript script : catalog.scripts()) {
      for (String statement :
          SchemaTemplates.render(script.expanded(), SchemaParameters.defaults())) {
        Matcher m = CREATED.matcher(statement);
        if (m.find()) {
          expected.add(m.group(1));
        }
      }
    }
    assertThat(expected)
        .as(
            "5 raw + 12 rollup tables + 12 views of V001, instance_stat_1h and its view of V003,"
                + " logs of V004, gc_events of V005, metric_point with 2 rollups and 2 views of V006,"
                + " 6 DBM tables, dbm_query_stat's 2 rollups and 2 views of V007, ndm_trap of V009,"
                + " ndm_event of V010, host_processes of V012")
        .hasSize(51)
        .contains(
            "instance_stat_1h",
            "instance_stat_1h_mv",
            "logs",
            "gc_events",
            "metric_point",
            "metric_point_1m_mv",
            "metric_point_1h_mv",
            "dbm_query_stat",
            "dbm_query_stat_1m_mv",
            "dbm_query_stat_1h_mv",
            "dbm_procedure_stat",
            "dbm_activity",
            "dbm_plan",
            "dbm_plan_sample",
            "dbm_deadlock",
            "ndm_trap",
            "ndm_event",
            "host_processes");
    ClickHouseHttp migrator = env.clickHouse(Account.MIGRATOR);
    Set<String> actual = new LinkedHashSet<>();
    for (List<String> row :
        migrator.rows("SELECT name FROM system.tables WHERE database = 'argos' ORDER BY name")) {
      actual.add(row.get(0));
    }
    assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(
            migrator.scalar(
                "SELECT engine FROM system.tables WHERE database = 'argos' AND name = 'app_stat_1m_mv'"))
        .isEqualTo("MaterializedView");
    // T-SV-379b (V008, ADR-0011 C-310): the appended column with its default and the step type
    // Enum extended in place, every earlier value keeping its number.
    assertThat(
            migrator.rows(
                "SELECT type, default_kind, default_expression FROM system.columns WHERE database"
                    + " = 'argos' AND table = 'xlog' AND name = 'jdbc_issues'"))
        .containsExactly(List.of("UInt8", "DEFAULT", "0"));
    assertThat(
            migrator.scalar(
                "SELECT type FROM system.columns WHERE database = 'argos' AND table ="
                    + " 'profile_step' AND name = 'type'"))
        .isEqualTo(
            "Enum8('SQL' = 1, 'DBC' = 2, 'COMMIT' = 3, 'ROLLBACK' = 4, 'HTTP' = 5, 'METHOD' = 6,"
                + " 'ASYNC' = 7, 'ERROR' = 8, 'STACK' = 9, 'MESSAGE' = 10, 'SUMMARY' = 11,"
                + " 'JDBC_ISSUE' = 12)");
  }

  private static void assertConnections(ConfigurableApplicationContext ctx) throws Exception {
    DataSource pool = ctx.getBean(DataSource.class);
    try (Connection c = pool.getConnection();
        Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT current_user, current_setting('application_name'),"
                    + " has_schema_privilege('argos', 'CREATE')")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString(1))
          .as("the runtime DataSource is argos_app (C-11)")
          .isEqualTo("argos_app");
      assertThat(rs.getString(2)).isEqualTo("argos-server");
      assertThat(rs.getBoolean(3)).as("no DDL on schema argos").isFalse();
    }
    // User and application name of the other sessions are visible to every role.
    List<String> sessions =
        pg(
            env,
            PgAccount.OWNER,
            "SELECT coalesce(usename, '?') || '/' || coalesce(application_name, '?')"
                + " FROM pg_stat_activity WHERE datname = 'argos' AND pid <> pg_backend_pid()");
    assertThat(sessions)
        .as("the migration data sources are closed after their phases (C-11)")
        .noneMatch(s -> s.startsWith(PgAccount.OWNER.user() + "/"))
        .noneMatch(s -> s.endsWith("/argos-server-migration"))
        .anyMatch(s -> s.equals("argos_app/argos-server"));
  }

  private static List<String> flywayHistory() throws Exception {
    return pg(
        env,
        PgAccount.OWNER,
        "SELECT installed_rank || ' ' || coalesce(version, '-') || ' ' || checksum || ' '"
            + " || installed_on || ' ' || success FROM argos.flyway_schema_history ORDER BY 1");
  }

  private static List<String> chHistory() throws Exception {
    return pg(
        env,
        PgAccount.APP,
        "SELECT version || ' ' || checksum || ' ' || applied_at || ' ' || success"
            + " FROM argos.ch_schema_history ORDER BY version");
  }

  @Test
  @Order(2)
  @DisplayName(
      "13 §17 #4 and #5 as seen by the runner account: max_partition_size_to_drop = 0 is in effect;"
          + " DateTime64 TTL with and without toDateTime()")
  void openItems() {
    ClickHouseHttp migrator = env.clickHouse(Account.MIGRATOR);
    List<String> report = new ArrayList<>();
    // #4: the migrator has no grant on system.server_settings (users.d); the value the server
    // loaded is read from its merged configuration (config.xml + config.d/argos.xml).
    assertThat(migrator.failure("SELECT value FROM system.server_settings LIMIT 1"))
        .as("argos_migrator cannot read system.server_settings")
        .isPresent();
    for (String setting : List.of("max_partition_size_to_drop", "max_table_size_to_drop")) {
      var exec =
          env.clickHouseServer()
              .execAsClickHouse(
                  "clickhouse",
                  "extract-from-config",
                  "--config-file",
                  "/etc/clickhouse-server/config.xml",
                  "--key",
                  setting);
      String value = exec.getStdout().strip();
      report.add(setting + " = " + value + " (merged server configuration)");
      assertThat(value).as(setting).isEqualTo("0");
    }
    // #5: V001 casts DateTime64 TTL columns (toDateTime(ts)); check what 26.8 does without the
    // cast.
    String probe = "argos.zz_ttl_probe_" + Long.toHexString(System.nanoTime());
    var withoutCast =
        migrator.failure(
            "CREATE TABLE IF NOT EXISTS "
                + probe
                + " (ts DateTime64(3, 'UTC')) ENGINE = MergeTree ORDER BY ts"
                + " TTL ts + INTERVAL 1 DAY");
    report.add(
        "DateTime64 TTL without toDateTime(): "
            + (withoutCast.isEmpty() ? "accepted" : "refused: " + withoutCast.get().getMessage()));
    migrator.execute("DROP TABLE IF EXISTS " + probe + " SYNC");
    var withCast =
        migrator.failure(
            "CREATE TABLE IF NOT EXISTS "
                + probe
                + " (ts DateTime64(3, 'UTC')) ENGINE = MergeTree ORDER BY ts"
                + " TTL toDateTime(ts) + INTERVAL 1 DAY");
    report.add(
        "DateTime64 TTL with toDateTime(): " + (withCast.isEmpty() ? "accepted" : "refused"));
    migrator.execute("DROP TABLE IF EXISTS " + probe + " SYNC");
    assertThat(withCast).isEmpty();
    assertThat(
            migrator.scalar(
                "SELECT engine_full FROM system.tables WHERE database = 'argos' AND name = 'xlog'"))
        .contains("TTL toDateTime(ts) + toIntervalDay(30)");
    report.forEach(TIMINGS::note);
  }

  @Test
  @Order(3)
  @DisplayName(
      "13 §10: a lost ClickHouse database with an intact PostgreSQL history is created again at"
          + " the next start")
  void clickHouseResetIsRecreated() throws Exception {
    env.clickHouse(Account.MIGRATOR).execute("DROP DATABASE IF EXISTS argos SYNC");
    List<String> before =
        pg(env, PgAccount.APP, "SELECT version FROM argos.ch_schema_history ORDER BY 1");

    try (ConfigurableApplicationContext ctx = MigrationApps.start(env, null, Map.of())) {
      ClickHouseMigrationRunner.Result ch =
          ctx.getBean(ClickHouseMigrationPhase.class).lastResult();
      assertThat(ch.recreated()).isTrue();
      assertThat(ch.applied())
          .extracting(ClickHouseMigrationRunner.Applied::version)
          .containsExactlyElementsOf(CH_VERSIONS);
      TIMINGS.clickHouse("ClickHouse reset", ch);
    }
    assertThat(
            MigrationApps.chCount(
                env, "SELECT count() FROM system.tables WHERE database = 'argos'"))
        .as(
            "V001: 5 raw tables, 12 rollups, 12 views; V003: instance_stat_1h and its view;"
                + " V004: logs; V005: gc_events; V006: metric_point, 2 rollups, 2 views; V007: 6 DBM"
                + " tables, 2 rollups, 2 views; V009: ndm_trap; V010: ndm_event; V012:"
                + " host_processes")
        .isEqualTo(51);
    assertThat(pg(env, PgAccount.APP, "SELECT version FROM argos.ch_schema_history ORDER BY 1"))
        .isEqualTo(before);
  }

  @Test
  @Order(4)
  @Tag("req:C-307")
  @DisplayName(
      "T-SV-326a T-SV-326b T-SV-326c T-SV-326d network devices (PG V034 to V036): tables and unique"
          + " keys, SNMP secrets only as envelopes, the dependency trigger refuses cycles and chains"
          + " over 8 devices, the default inhibition rules once")
  void networkDeviceSchema() throws Exception {
    // a: tables and keys.
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'argos'"
                    + " AND table_name LIKE 'ndm\\_%' AND table_name NOT LIKE 'ndm\\_trap%'"
                    + " ORDER BY 1"))
        .containsExactly(
            "ndm_credentials",
            "ndm_dependencies",
            "ndm_devices",
            "ndm_discovery_ranges",
            "ndm_discovery_results",
            "ndm_discovery_runs",
            "ndm_hardware",
            "ndm_interfaces",
            "ndm_ip_addresses",
            "ndm_neighbors");
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'argos' AND indexdef LIKE"
                    + " 'CREATE UNIQUE INDEX%' AND tablename IN ('ndm_devices', 'ndm_credentials',"
                    + " 'ndm_discovery_ranges') ORDER BY 1"))
        .contains(
            "ux_ndm_credentials_name_lower",
            "ux_ndm_devices_entity",
            "ux_ndm_devices_identity",
            "ux_ndm_discovery_ranges_name");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT count(*) FROM pg_constraint WHERE conrelid = 'argos.ndm_devices'::regclass"
                    + " AND contype = 'u'"))
        .as("UNIQUE (namespace, address, port)")
        .isEqualTo("1");
    // b: the secrets are envelopes (bytea) and no column holds them in plain text.
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT column_name || ' ' || data_type FROM information_schema.columns WHERE"
                    + " table_schema = 'argos' AND table_name = 'ndm_credentials' AND (column_name"
                    + " LIKE '%community%' OR column_name LIKE '%key%' OR column_name LIKE"
                    + " '%pass%' OR column_name LIKE '%secret%') ORDER BY 1"))
        .containsExactly("auth_key_enc bytea", "community_enc bytea", "priv_key_enc bytea");
    // c: the dependency trigger (V035).
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      String id = java.util.UUID.randomUUID().toString();
      ids.add(id);
      MigrationApps.pgExecute(
          env,
          PgAccount.OWNER,
          "INSERT INTO argos.ndm_devices (id, entity_id, identity_key, namespace, address,"
              + " display_name) VALUES ('"
              + id
              + "', "
              + (9_000_000_000L + i)
              + ", 't-sv-326-"
              + id
              + "', 't-sv-326', '192.0.2."
              + (10 + i)
              + "', 'mig-"
              + i
              + "')");
    }
    // d1 -> d0, d2 -> d1, ... d7 -> d6: eight devices in one chain.
    for (int i = 1; i < 8; i++) {
      MigrationApps.pgExecute(env, PgAccount.OWNER, dependency(ids.get(i), ids.get(i - 1)));
    }
    String ninth = dependency(ids.get(8), ids.get(7));
    assertThat(sqlState(ninth)).as("a ninth device in the chain").isEqualTo("23514");
    assertThat(sqlState(dependency(ids.get(0), ids.get(7)))).as("a cycle").isEqualTo("23514");
    assertThat(
            sqlState(
                "INSERT INTO argos.ndm_dependencies (child_device_id, parent_device_id, source)"
                    + " VALUES ('"
                    + ids.get(0)
                    + "', '"
                    + ids.get(0)
                    + "', 'admin')"))
        .as("itself")
        .isEqualTo("23514");
    // LLDP suggestions are not part of chains.
    MigrationApps.pgExecute(
        env,
        PgAccount.OWNER,
        "INSERT INTO argos.ndm_dependencies (child_device_id, parent_device_id, source) VALUES ('"
            + ids.get(8)
            + "', '"
            + ids.get(7)
            + "', 'lldp_suggested')");
    MigrationApps.pgExecute(
        env, PgAccount.OWNER, "DELETE FROM argos.ndm_devices WHERE namespace = 't-sv-326'");
    assertThat(
            pgScalar(
                env,
                PgAccount.OWNER,
                "SELECT count(*) FROM argos.ndm_dependencies d JOIN argos.ndm_devices n ON"
                    + " n.id = d.child_device_id WHERE n.namespace = 't-sv-326'"))
        .isEqualTo("0");
    // d: the default inhibition rules exist once after the second start of test 1.
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT id::text FROM argos.inhibition_rules WHERE id::text LIKE '6e646d00-%'"
                    + " ORDER BY 1"))
        .containsExactly(
            "6e646d00-0000-4000-8000-000000000001",
            "6e646d00-0000-4000-8000-000000000002",
            "6e646d00-0000-4000-8000-000000000003",
            "6e646d00-0000-4000-8000-000000000004");
    assertThat(
            pg(
                env,
                PgAccount.OWNER,
                "SELECT version FROM argos.flyway_schema_history WHERE version IN ('034', '035',"
                    + " '036') ORDER BY 1"))
        .containsExactly("034", "035", "036");
  }

  private static String dependency(String child, String parent) {
    return "INSERT INTO argos.ndm_dependencies (child_device_id, parent_device_id, source) VALUES"
        + " ('"
        + child
        + "', '"
        + parent
        + "', 'admin')";
  }

  /** The SQLSTATE of a refused statement, or "ok". */
  private static String sqlState(String sql) {
    try {
      MigrationApps.pgExecute(env, PgAccount.OWNER, sql);
      return "ok";
    } catch (java.sql.SQLException e) {
      return e.getSQLState();
    }
  }
}
