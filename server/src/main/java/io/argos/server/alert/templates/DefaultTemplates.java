/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.Channels;
import io.argos.server.alert.rule.RuleSpec.Condition;
import io.argos.server.alert.rule.RuleSpec.EvaluationUnit;
import io.argos.server.alert.rule.RuleSpec.Kind;
import io.argos.server.alert.rule.RuleSpec.NoData;
import io.argos.server.alert.rule.RuleSpec.Operator;
import io.argos.server.alert.rule.RuleSpec.Recover;
import io.argos.server.alert.rule.RuleSpec.Target;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import io.argos.server.metricstore.api.Aggregation;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The 14 default alert rule templates of 01 Appendix A (F-S24, 12 §5.6), the JVM crash template of
 * ADR-0010 C-282 (2), the database status template of ADR-0011 C-295 (3) and the instance busy
 * template of ADR-0011 C-320 (12 §5.14.1, recommended) as code constants. A template has a key, a
 * version, a scope and one or more parts; a part is one rule (one metric). A template whose row of
 * Appendix A names two metrics has two parts (connection pool waiting and usage, agent and server
 * drops, certificate and token expiry), told apart by the metric. Rules made from a template record
 * {@code template_key} and {@code template_version}; when the version here rises, the rule shows
 * its differences ({@link TemplateDiff}) and is never overwritten.
 *
 * <p>Thresholds are the starting points of Appendix A ("임계치는 출발점이며 7일 미리보기로 조정"); every rule has
 * the 3-minute warm-up grace and a recovery threshold. Where Appendix A gives two durations for two
 * severities (heap 10 m / 5 m, pool 1 m / 2 m) the rule model has one {@code for}: the heap rule
 * uses the shorter (critical) one and the pool parts use one each (WO-25 assumption, reported).
 */
public final class DefaultTemplates {

  /** Template keys of Appendix A, in its order. */
  public static final String INSTANCE_DOWN = "instance_down";

  /**
   * Instance busy (12 §5.14.1, ADR-0011 C-320, recommended): the event rule {@code instance_busy}
   * fires a warning when the instance becomes BUSY (heartbeats stopped with GC or stall evidence)
   * and resolves when it is up again; past 60 s the instance is DOWN and {@link #INSTANCE_DOWN}
   * takes over.
   */
  public static final String INSTANCE_BUSY = "instance_busy";

  /** Error rate. */
  public static final String ERROR_RATE = "error_rate";

  /** Response time p95. */
  public static final String P95_LATENCY = "p95_latency";

  /** Active transactions. */
  public static final String ACTIVE_TRANSACTIONS = "active_transactions";

  /** Connection pool. */
  public static final String CONNECTION_POOL = "connection_pool";

  /** Heap. */
  public static final String HEAP = "heap";

  /** GC pause ratio. */
  public static final String GC_PAUSE = "gc_pause";

  /** Outgoing call timeouts. */
  public static final String EXT_TIMEOUT = "ext_timeout";

  /** Batch delay (created when the application's first BATCH transaction is seen). */
  public static final String BATCH_DELAY = "batch_delay";

  /** Collection drops. */
  public static final String COLLECTION = "collection";

  /** Server disk (server self rule). */
  public static final String SERVER_DISK = "server_disk";

  /** Ingest lag (server self rule). */
  public static final String INGEST_LAG = "ingest_lag";

  /** Channel failure (server self rule, event driven). */
  public static final String CHANNEL_FAILURE = "channel_failure";

  /** Certificate and token expiry (server self rule). */
  public static final String CERT_TOKEN_EXPIRY = "cert_token_expiry";

  /**
   * JVM crash (ADR-0010 C-282 (2)): a crash report of an instance. Applied only when an operator
   * chooses it ({@code applies_when} {@code manual}): never one of the recommended rules.
   */
  public static final String JVM_CRASH = "jvm_crash";

  /**
   * JDBC connection leak (12 §5.14.1, ADR-0011 C-310, recommended): a connection not closed or held
   * over the agent's threshold in the last 5 minutes on an instance, critical, a thread dump on
   * firing (the holding thread shows), resolved after 10 minutes without one.
   */
  public static final String JDBC_CONNECTION_LEAK = "jdbc_connection_leak";

  /**
   * Uncommitted work returned to the pool (C-310, C-311, recommended): a write returned without
   * commit or rollback in the last 5 minutes of the application, critical, a thread dump on firing.
   */
  public static final String JDBC_COMMIT_MISSING = "jdbc_commit_missing";

  /** JDBC statements not closed (C-310, manual): 10 or more in 10 minutes, warning. */
  public static final String JDBC_STATEMENT_LEAK = "jdbc_statement_leak";

  /** Excessive JDBC fetch (C-310, manual): one or more in 10 minutes, warning. */
  public static final String JDBC_FETCH_EXCESS = "jdbc_fetch_excess";

  /**
   * Stuck request (ADR-0010 C-285 (7)): the longest running transaction of the 5-second active
   * snapshot, warn 30 s, critical 60 s for 1 minute, a thread dump on critical. A recommended rule.
   */
  public static final String STUCK_REQUEST = "stuck_request";

  /**
   * Database status (ADR-0011 C-295 (3), docs/21 §7 "수집 상태"): the integration health metric {@code
   * argos_integration_status} (0 ok, 1 warning, 2 critical, 3 unknown) of every monitored database,
   * the worst item per {@code db_instance} (last value over 5 minutes, maximum across the items),
   * warn at 1, critical at 2 (unknown counts as critical: the status could not be determined), for
   * 2 minutes. A metric query rule without an application, applied only when an operator chooses
   * it.
   */
  public static final String DB_STATUS = "db_status";

  /**
   * Database connections near the limit (ADR-0011 C-306, docs/21 §7): {@code db_connection_usage}
   * (used over maximum, written by every engine collector) averaged over 15 minutes, warn at 0.8,
   * critical at 0.9. Manual, a metric query rule per {@code db_instance}.
   */
  public static final String DB_CONNECTIONS = "db_connections";

  /**
   * Replication lag (C-306): {@code db_replication_lag_seconds} of a replica above 60 s for 5
   * minutes (warn above 30 s). Manual.
   */
  public static final String DB_REPLICATION_LAG = "db_replication_lag";

  /**
   * Blocked sessions (C-306): {@code db_blocked_sessions} (activity samples) above 0 for 2 minutes
   * (warn), above 10 (critical). Manual.
   */
  public static final String DB_BLOCKED_SESSIONS = "db_blocked_sessions";

  /**
   * Long-running query (C-306): {@code db_longest_query_seconds} above 30 s (warn) or 300 s
   * (critical) for 1 minute. Manual.
   */
  public static final String DB_LONG_QUERY = "db_long_query";

  /**
   * Idle in transaction (C-306): {@code db_idle_in_transaction_max_seconds} above 300 s (warn) or
   * 1,800 s (critical). Manual.
   */
  public static final String DB_IDLE_IN_TRANSACTION = "db_idle_in_transaction";

  /**
   * Deadlocks (C-306): the increase of {@code db_deadlocks} over 5 minutes, warn at 1, critical at
   * 5. Manual.
   */
  public static final String DB_DEADLOCKS = "db_deadlocks";

  /**
   * Plan cost change (C-306, docs/21 §7 "계획 비용 변화"): {@code db_plan_cost_regressions}, counted by
   * the DBM core when a query gets a new plan that costs at least twice its cheapest known plan,
   * warn at 1 within 15 minutes. Manual.
   */
  public static final String DB_PLAN_REGRESSION = "db_plan_regression";

  /** The metric of the integration health checks (ADR-0011 C-295 (4)). */
  public static final String INTEGRATION_STATUS_METRIC = "argos_integration_status";

  /** Where a template part applies. */
  public enum Scope {
    /** Per application. */
    APP,
    /** Once for the server. */
    SERVER
  }

  /**
   * One part of a template: one rule.
   *
   * @param scope application or server
   * @param spec the rule with an empty target application (filled when applied)
   */
  public record Part(Scope scope, RuleSpec spec) {}

  /**
   * One template.
   *
   * @param key the template key
   * @param name the English name (the UI translates by key)
   * @param version the template version
   * @param appliesWhen when it is created: {@code always}, {@code batch} (first BATCH transaction),
   *     {@code server} (first server start) or {@code manual} (only when chosen, C-282 (2))
   * @param parts its rules
   */
  public record Template(
      String key, String name, int version, String appliesWhen, List<Part> parts) {

    /** Copies. */
    public Template {
      parts = List.copyOf(parts);
    }

    /** The part of {@code metric}, if any. */
    public Optional<Part> part(String metric) {
      return parts.stream().filter(p -> p.spec().metric().equals(metric)).findFirst();
    }
  }

  private static final DefaultTemplates STANDARD = new DefaultTemplates(standardTemplates());

  private final List<Template> templates;

  /** Templates of a given list (tests: a bumped version). */
  public DefaultTemplates(List<Template> templates) {
    this.templates = List.copyOf(templates);
  }

  /** The templates of Appendix A. */
  public static DefaultTemplates standard() {
    return STANDARD;
  }

  /** Every template, in Appendix A order. */
  public List<Template> all() {
    return templates;
  }

  /** The template {@code key}. */
  public Optional<Template> get(String key) {
    return templates.stream().filter(t -> t.key().equals(key)).findFirst();
  }

  /**
   * The rule of a part for an application (or the server), validated by the rule codec (the
   * template constants must be valid rules).
   */
  public static RuleSpec instantiate(Template t, Part p, Integer appId, String env) {
    RuleSpec s = p.spec();
    Target target =
        new Target(
            p.scope() == Scope.SERVER ? null : Objects.requireNonNull(appId, "appId"),
            p.scope() == Scope.SERVER ? null : env,
            s.target().type(),
            s.target().ids());
    RuleSpec r = s.withTarget(target);
    RuleSpec withTemplate =
        new RuleSpec(
            r.name(),
            r.enabled(),
            t.key(),
            t.version(),
            r.target(),
            r.kind(),
            r.metric(),
            r.window(),
            r.forDuration(),
            r.evaluationUnit(),
            r.condition(),
            r.recover(),
            r.minSamples(),
            r.noData(),
            r.warmupGrace(),
            r.activeTime(),
            r.muteSchedules(),
            r.channels(),
            r.renotifyInterval(),
            r.runbookUrl(),
            r.messageTemplate(),
            r.labels(),
            r.options(),
            r.query());
    return RuleCodec.parse(RuleCodec.toJson(withTemplate));
  }

  // --- Appendix A
  // ---------------------------------------------------------------------------------

  private static List<Template> standardTemplates() {
    // Network device monitoring (ADR-0011 C-307 (8)): 17 manual templates after the others.
    List<Template> all = new java.util.ArrayList<>(apmAndDatabaseTemplates());
    all.addAll(NetworkTemplates.all());
    return List.copyOf(all);
  }

  private static List<Template> apmAndDatabaseTemplates() {
    Duration m1 = Duration.ofMinutes(1);
    Duration s5 = Duration.ofSeconds(5);
    return List.of(
        new Template(
            INSTANCE_DOWN,
            "Instance down",
            1,
            "always",
            List.of(
                app(
                    "Instance down",
                    "instance_state",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    m1,
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 1.0),
                    null,
                    0))),
        new Template(
            INSTANCE_BUSY,
            "Instance unresponsive (busy)",
            1,
            "always",
            List.of(
                app(
                    "Instance unresponsive (busy)",
                    "instance_busy",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    m1,
                    Duration.ZERO,
                    new Condition(Operator.GTE, 1.0, null),
                    null,
                    0))),
        new Template(
            ERROR_RATE,
            "Error rate",
            1,
            "always",
            List.of(
                app(
                    "Error rate",
                    "error_rate",
                    TargetType.APP,
                    EvaluationUnit.APP,
                    m1,
                    Duration.ofMinutes(5),
                    new Condition(Operator.GTE, 0.05, 0.20),
                    new Recover(0.02, Duration.ofMinutes(2)),
                    20))),
        new Template(
            P95_LATENCY,
            "Response time p95",
            2,
            "always",
            List.of(
                capture(
                    "Response time p95",
                    "response_time_p95",
                    TargetType.APP,
                    EvaluationUnit.APP,
                    m1,
                    Duration.ofMinutes(5),
                    new Condition(Operator.GTE, 3000.0, 10000.0),
                    new Recover(2000.0, Duration.ofMinutes(2)),
                    20))),
        new Template(
            ACTIVE_TRANSACTIONS,
            "Active transactions",
            2,
            "always",
            List.of(
                capture(
                    "Active transactions",
                    "active_ratio_to_max_threads",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    s5,
                    m1,
                    new Condition(Operator.GTE, null, 0.8),
                    new Recover(0.5, null),
                    0))),
        new Template(
            CONNECTION_POOL,
            "Connection pool",
            2,
            "always",
            List.of(
                capture(
                    "Connection pool waiting",
                    "jdbc_pool_waiting",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    s5,
                    m1,
                    new Condition(Operator.GTE, 1.0, null),
                    new Recover(0.0, null),
                    0),
                capture(
                    "Connection pool usage",
                    "jdbc_pool_usage_ratio",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    s5,
                    Duration.ofMinutes(2),
                    new Condition(Operator.GTE, null, 1.0),
                    null,
                    0))),
        new Template(
            STUCK_REQUEST,
            "Stuck request",
            1,
            "always",
            List.of(
                capture(
                    "Stuck request",
                    "active_longest_ms",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    s5,
                    m1,
                    new Condition(Operator.GTE, 30000.0, 60000.0),
                    new Recover(10000.0, null),
                    0))),
        new Template(
            HEAP,
            "Heap",
            1,
            "always",
            List.of(
                app(
                    "Heap usage",
                    "jvm_heap_used_ratio",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    s5,
                    Duration.ofMinutes(5),
                    new Condition(Operator.GTE, 0.85, 0.95),
                    new Recover(0.75, null),
                    0))),
        new Template(
            GC_PAUSE,
            "GC pause ratio",
            1,
            "always",
            List.of(
                app(
                    "GC pause ratio",
                    "jvm_gc_pause_ratio",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    m1,
                    Duration.ofMinutes(5),
                    new Condition(Operator.GTE, 0.10, 0.30),
                    new Recover(0.05, null),
                    0))),
        new Template(
            EXT_TIMEOUT,
            "External call timeouts",
            1,
            "always",
            List.of(
                app(
                    "External call timeouts",
                    "ext_call_timeout_ratio",
                    TargetType.EXT_HOST,
                    EvaluationUnit.APP,
                    m1,
                    Duration.ofMinutes(3),
                    new Condition(Operator.GTE, 0.10, 0.50),
                    new Recover(0.02, null),
                    10))),
        new Template(
            BATCH_DELAY,
            "Batch delay",
            1,
            "batch",
            List.of(
                new Part(
                    Scope.APP,
                    spec(
                        "Batch delay",
                        "batch_elapsed_seconds",
                        new Target(null, null, TargetType.SERVICE, List.of()),
                        Kind.BATCH,
                        EvaluationUnit.APP,
                        s5,
                        Duration.ZERO,
                        new Condition(Operator.GT, 1800.0, null),
                        new Recover(1800.0, Duration.ZERO),
                        0)))),
        new Template(
            COLLECTION,
            "Collection",
            1,
            "always",
            List.of(
                app(
                    "Agent drops",
                    "argos_agent_dropped_total",
                    TargetType.APP,
                    EvaluationUnit.APP,
                    m1,
                    Duration.ofMinutes(5),
                    new Condition(Operator.GTE, 1.0, null),
                    new Recover(0.0, null),
                    0),
                server(
                    "Server drops",
                    "argos_server_dropped_total",
                    m1,
                    Duration.ofMinutes(5),
                    new Condition(Operator.GTE, 1.0, null),
                    new Recover(0.0, null)))),
        new Template(
            SERVER_DISK,
            "Server disk",
            1,
            "server",
            List.of(
                server(
                    "Server disk",
                    "argos_server_disk_usage_ratio",
                    m1,
                    Duration.ofMinutes(10),
                    new Condition(Operator.GTE, 0.80, 0.90),
                    new Recover(0.75, null)))),
        new Template(
            INGEST_LAG,
            "Ingest lag",
            1,
            "server",
            List.of(
                server(
                    "Ingest lag",
                    "argos_server_ingest_lag_seconds",
                    m1,
                    Duration.ofMinutes(5),
                    new Condition(Operator.GTE, 30.0, null),
                    new Recover(5.0, null)))),
        new Template(
            CHANNEL_FAILURE,
            "Channel failure",
            1,
            "server",
            List.of(
                server(
                    "Channel failure",
                    "argos_notification_failures_total",
                    m1,
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 1.0),
                    null))),
        new Template(
            CERT_TOKEN_EXPIRY,
            "Certificate and token expiry",
            1,
            "server",
            List.of(
                server(
                    "Server certificate expiry",
                    "argos_server_tls_cert_expiry_days",
                    Duration.ofHours(1),
                    Duration.ZERO,
                    new Condition(Operator.LTE, 30.0, 7.0),
                    new Recover(31.0, Duration.ZERO)),
                server(
                    "Agent token expiry",
                    "agent_token_expiry_days",
                    Duration.ofHours(1),
                    Duration.ZERO,
                    new Condition(Operator.LTE, 30.0, 7.0),
                    new Recover(31.0, Duration.ZERO)))),
        new Template(
            JVM_CRASH,
            "JVM crash",
            1,
            "manual",
            List.of(
                app(
                    "JVM crash",
                    "jvm_crashes",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    Duration.ofMinutes(10),
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 1.0),
                    null,
                    0))),
        new Template(
            JDBC_CONNECTION_LEAK,
            "JDBC connection leak",
            1,
            "always",
            List.of(
                capture(
                    "JDBC connection leak",
                    "jdbc_connection_leaks",
                    TargetType.APP,
                    EvaluationUnit.INSTANCE,
                    Duration.ofMinutes(5),
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 1.0),
                    new Recover(0.0, Duration.ofMinutes(10)),
                    0))),
        new Template(
            JDBC_COMMIT_MISSING,
            "Uncommitted work returned to pool",
            1,
            "always",
            List.of(
                capture(
                    "Uncommitted work returned to pool",
                    "jdbc_commit_missing",
                    TargetType.APP,
                    EvaluationUnit.APP,
                    Duration.ofMinutes(5),
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 1.0),
                    new Recover(0.0, Duration.ofMinutes(10)),
                    0))),
        new Template(
            JDBC_STATEMENT_LEAK,
            "JDBC statements not closed",
            1,
            "manual",
            List.of(
                app(
                    "JDBC statements not closed",
                    "jdbc_statement_leaks",
                    TargetType.APP,
                    EvaluationUnit.APP,
                    Duration.ofMinutes(10),
                    Duration.ZERO,
                    new Condition(Operator.GTE, 10.0, null),
                    new Recover(0.0, Duration.ofMinutes(10)),
                    0))),
        new Template(
            JDBC_FETCH_EXCESS,
            "Excessive JDBC fetch",
            1,
            "manual",
            List.of(
                app(
                    "Excessive JDBC fetch",
                    "jdbc_fetch_excess",
                    TargetType.APP,
                    EvaluationUnit.APP,
                    Duration.ofMinutes(10),
                    Duration.ZERO,
                    new Condition(Operator.GTE, 1.0, null),
                    new Recover(0.0, Duration.ofMinutes(10)),
                    0))),
        new Template(
            DB_STATUS,
            "Database status",
            1,
            "manual",
            List.of(
                new Part(
                    Scope.SERVER,
                    spec(
                            "Database status",
                            "metric_query",
                            new Target(null, null, TargetType.METRIC, List.of()),
                            Kind.HTTP,
                            EvaluationUnit.APP,
                            Duration.ofMinutes(5),
                            Duration.ofMinutes(2),
                            new Condition(Operator.GTE, 1.0, 2.0),
                            null,
                            0)
                        .withQuery(
                            new RuleSpec.MetricQuerySpec(
                                INTEGRATION_STATUS_METRIC,
                                java.util.Map.of(),
                                Aggregation.LAST,
                                Aggregation.MAX,
                                List.of("db_instance")))))),
        database(
            DB_CONNECTIONS,
            "Database connections",
            "db_connection_usage",
            Aggregation.AVG,
            Duration.ofMinutes(15),
            Duration.ZERO,
            new Condition(Operator.GT, 0.8, 0.9)),
        database(
            DB_REPLICATION_LAG,
            "Database replication lag",
            "db_replication_lag_seconds",
            Aggregation.AVG,
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            new Condition(Operator.GT, 30.0, 60.0)),
        database(
            DB_BLOCKED_SESSIONS,
            "Database blocked sessions",
            "db_blocked_sessions",
            Aggregation.AVG,
            Duration.ofMinutes(1),
            Duration.ofMinutes(2),
            new Condition(Operator.GT, 0.0, 10.0)),
        database(
            DB_LONG_QUERY,
            "Database long-running query",
            "db_longest_query_seconds",
            Aggregation.MAX,
            Duration.ofMinutes(1),
            Duration.ofMinutes(1),
            new Condition(Operator.GT, 30.0, 300.0)),
        database(
            DB_IDLE_IN_TRANSACTION,
            "Database idle in transaction",
            "db_idle_in_transaction_max_seconds",
            Aggregation.MAX,
            Duration.ofMinutes(1),
            Duration.ZERO,
            new Condition(Operator.GT, 300.0, 1800.0)),
        database(
            DB_DEADLOCKS,
            "Database deadlocks",
            "db_deadlocks",
            Aggregation.SUM,
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GTE, 1.0, 5.0)),
        database(
            DB_PLAN_REGRESSION,
            "Database plan cost change",
            "db_plan_cost_regressions",
            Aggregation.SUM,
            Duration.ofMinutes(15),
            Duration.ZERO,
            new Condition(Operator.GTE, 1.0, null)));
  }

  /**
   * A database template (ADR-0011 C-306, docs/21 §7): one server-scope metric query rule over a
   * {@code db_*} metric of every monitored database, one alert unit per {@code db_instance} (the
   * maximum across the series of a database), applied only when an operator chooses it.
   */
  private static Template database(
      String key,
      String name,
      String metric,
      Aggregation timeAggregation,
      Duration window,
      Duration forDuration,
      Condition condition) {
    return new Template(
        key,
        name,
        1,
        "manual",
        List.of(
            new Part(
                Scope.SERVER,
                spec(
                        name,
                        "metric_query",
                        new Target(null, null, TargetType.METRIC, List.of()),
                        Kind.HTTP,
                        EvaluationUnit.APP,
                        window,
                        forDuration,
                        condition,
                        null,
                        0)
                    .withQuery(
                        new RuleSpec.MetricQuerySpec(
                            metric,
                            java.util.Map.of(),
                            timeAggregation,
                            Aggregation.MAX,
                            List.of("db_instance"))))));
  }

  private static Part app(
      String name,
      String metric,
      TargetType type,
      EvaluationUnit unit,
      Duration window,
      Duration forDuration,
      Condition condition,
      Recover recover,
      int minSamples) {
    return new Part(
        Scope.APP,
        spec(
            name,
            metric,
            new Target(null, null, type, List.of()),
            Kind.HTTP,
            unit,
            window,
            forDuration,
            condition,
            recover,
            minSamples));
  }

  /**
   * An application part that captures a thread dump when it becomes critical (ADR-0010 C-285 (6):
   * the active, pool, response time and stuck request templates).
   */
  private static Part capture(
      String name,
      String metric,
      TargetType type,
      EvaluationUnit unit,
      Duration window,
      Duration forDuration,
      Condition condition,
      Recover recover,
      int minSamples) {
    Part p = app(name, metric, type, unit, window, forDuration, condition, recover, minSamples);
    return new Part(
        p.scope(),
        p.spec()
            .withOptions(
                new RuleSpec.Options(
                    0, RuleSpec.Capture.THREAD_DUMP, RuleSpec.DeclareIncident.OFF)));
  }

  private static Part server(
      String name,
      String metric,
      Duration window,
      Duration forDuration,
      Condition condition,
      Recover recover) {
    return new Part(
        Scope.SERVER,
        spec(
            name,
            metric,
            new Target(null, null, TargetType.SERVER, List.of()),
            Kind.HTTP,
            EvaluationUnit.APP,
            window,
            forDuration,
            condition,
            recover,
            0));
  }

  private static RuleSpec spec(
      String name,
      String metric,
      Target target,
      Kind kind,
      EvaluationUnit unit,
      Duration window,
      Duration forDuration,
      Condition condition,
      Recover recover,
      int minSamples) {
    return new RuleSpec(
        name,
        true,
        null,
        null,
        target,
        kind,
        metric,
        window,
        forDuration,
        unit,
        condition,
        recover,
        minSamples,
        NoData.IGNORE,
        RuleCodec.DEFAULT_WARMUP,
        List.of(),
        List.of(),
        Channels.NONE,
        RuleCodec.DEFAULT_RENOTIFY,
        null,
        null);
  }
}
