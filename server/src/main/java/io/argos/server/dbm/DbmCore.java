/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import io.argos.server.config.ArgosProperties;
import io.argos.server.dbm.text.Identifiers;
import io.argos.server.dbm.text.PlanDocuments;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.dbm.text.XmlMasker;
import io.argos.server.ingest.hash.Xxh3;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.ActivitySnapshot;
import io.argos.server.integrations.spi.dbm.DbRoles;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.DeadlockReport;
import io.argos.server.integrations.spi.dbm.IndexInfo;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.MissingIndex;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.ProcedureStatRow;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.ServerSetting;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.SettingsSnapshot;
import io.argos.server.integrations.spi.dbm.TableStat;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.privacy.settings.PrivacySettingsService;
import io.argos.server.storage.api.Table;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import io.argos.sql.SqlNormalizer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The Database Monitoring core (docs/21 sections 2 to 4 and 6, ADR-0011 C-306): the {@link DbmSink}
 * of the engine collectors.
 *
 * <ul>
 *   <li>Statement statistics: the increase per row since the previous poll ({@link DeltaEngine}),
 *       the signature of each row from its masked text (computed once per row and kept), the top
 *       200 signatures by total time per window and one "other queries" row (signature 0) for the
 *       rest ({@link TopQueries}), stored in {@code dbm_query_stat}; module statistics in {@code
 *       dbm_procedure_stat}; masked texts in PostgreSQL {@code dbm_query_text}.
 *   <li>Activity: masked and signed samples, root blockers ({@link ActivityAnalysis}) in {@code
 *       dbm_activity} and the derived {@code db_*} metrics through the metric store.
 *   <li>Plans (hourly caps per query and per plan), settings with their change history (secret
 *       values masked), indexes and deadlock reports (de-duplicated, masked).
 * </ul>
 *
 * <p>Nothing raw is kept: every SQL text, plan and report is masked before it leaves this class,
 * and the client address follows the server's IP collection mode. The collectors never wait for
 * storage: ClickHouse rows go to {@link DbmWriter}'s queues and PostgreSQL writes to one bounded
 * worker; a full queue drops and counts. Invalid input is dropped and counted, never thrown.
 */
@Component
public class DbmCore implements DbmSink, DisposableBean {

  /** Row keys with a known signature per target. */
  static final int MAX_KNOWN = 20_000;

  /** Signatures whose text was stored recently, per target. */
  static final int MAX_TEXT_SEEN = 50_000;

  /** How often the last use of a stored text is moved forward. */
  static final Duration TEXT_TOUCH = Duration.ofHours(1);

  /** Plans the core asks for per query and hour (docs/21 section 2). */
  static final int PLANS_PER_QUERY_HOUR = 60;

  /** Plan samples kept per query, plan and hour (docs/21 section 2). */
  static final int SAMPLES_PER_PLAN_HOUR = 15;

  /** How often a known plan document is written again (its last_seen). */
  static final Duration PLAN_REWRITE = Duration.ofMinutes(10);

  /** Plan cap entries per target. */
  static final int MAX_PLAN_KEYS = 10_000;

  /** Plans of one query remembered for the cost regression check. */
  static final int MAX_PLANS_PER_QUERY = 32;

  /** A new plan at least this many times the cheapest known cost of its query is a regression. */
  static final double PLAN_REGRESSION_FACTOR = 2.0;

  /** Tables with scan statistics kept per database entity (ADR-0011 C-323). */
  static final int MAX_TABLE_STATS = 20_000;

  /**
   * How long after a plan cost change its ratio series is written as 0 at every statistics poll, so
   * a plan cost change alert resolves after its window (C-323).
   */
  static final Duration PLAN_CHANGE_TAIL = Duration.ofHours(1);

  /** Queries with a recent plan cost change remembered per target. */
  static final int MAX_RECENT_PLAN_CHANGES = 200;

  /** How often a plan baseline row is written again while its plans are read. */
  static final Duration BASELINE_TOUCH = Duration.ofDays(1);

  /** How often the last role of a database is written again while unchanged. */
  static final Duration ROLE_TOUCH = Duration.ofHours(1);

  /** Deadlock ids remembered per target. */
  static final int MAX_DEADLOCK_IDS = 2_000;

  /** Deadlock reports per call. */
  static final int MAX_DEADLOCKS_PER_CALL = 200;

  /** Participants kept per deadlock. */
  static final int MAX_PARTICIPANTS = 32;

  /** Masked deadlock report size kept. */
  static final int MAX_REPORT_CHARS = 64 * 1024;

  /** Statement rows and module rows per poll. */
  static final int MAX_POLL_ROWS = 50_000;

  /** Settings per snapshot. */
  public static final int MAX_SETTINGS = 5_000;

  /** Setting value length kept. */
  static final int MAX_SETTING_VALUE = 4_096;

  /** Indexes per snapshot. */
  static final int MAX_INDEXES = 20_000;

  /** Columns per index and length of one. */
  static final int MAX_INDEX_COLUMNS = 64;

  /** Missing index suggestions kept per database entity. */
  static final int MAX_MISSING_INDEXES = 200;

  static final int MAX_INDEX_COLUMN_CHARS = 512;

  /** Activity text cache entries per target (hash of the raw text, never the text). */
  static final int MAX_ACTIVITY_CACHE = 5_000;

  /** Blockers listed per session. */
  static final int MAX_BLOCKED_BY = 64;

  /** Targets with state at most (a removed target's state is dropped on {@link #forget}). */
  static final int MAX_TARGETS = 5_000;

  /** State not used for this long is dropped. */
  static final Duration STATE_IDLE = Duration.ofHours(2);

  /** PostgreSQL write tasks waiting at most. */
  static final int PG_QUEUE = 1_000;

  /** The delta key of a poll's overflow row. */
  static final String OVERFLOW_ID = "\u0000overflow";

  /** How long the IP mode is cached. */
  static final Duration IP_MODE_TTL = Duration.ofMinutes(1);

  private static final Logger LOG = LoggerFactory.getLogger(DbmCore.class);
  private static final SqlNormalizer NORMALIZER = SqlNormalizer.defaults();

  private final DbmWriter writer;
  private final @Nullable DbmRepository repository;
  private final ObjectProvider<MetricSink> metrics;
  private final ObjectProvider<PrivacySettingsService> privacy;
  private final String defaultIpMode;
  private final Clock clock;
  private final MeterRegistry meters;
  private final ThreadPoolExecutor pg;
  private final Map<UUID, TargetState> states = new ConcurrentHashMap<>();
  private final Map<String, Counter> dropped = new ConcurrentHashMap<>();
  private volatile String ipMode;
  private volatile long ipModeAtMs = Long.MIN_VALUE;
  private volatile long lastSweepMs;

  /** The bean of the server. */
  @Autowired
  public DbmCore(
      DbmWriter writer,
      ObjectProvider<DbmRepository> repository,
      ObjectProvider<MetricSink> metrics,
      ObjectProvider<PrivacySettingsService> privacy,
      ArgosProperties properties,
      Clock clock,
      MeterRegistry meters) {
    this(
        writer,
        repository.getIfAvailable(),
        metrics,
        privacy,
        properties.privacy().defaultIpMode().name().toLowerCase(Locale.ROOT),
        clock,
        meters);
  }

  DbmCore(
      DbmWriter writer,
      @Nullable DbmRepository repository,
      ObjectProvider<MetricSink> metrics,
      ObjectProvider<PrivacySettingsService> privacy,
      String defaultIpMode,
      Clock clock,
      MeterRegistry meters) {
    this.writer = Objects.requireNonNull(writer, "writer");
    this.repository = repository;
    this.metrics = metrics;
    this.privacy = privacy;
    this.defaultIpMode = defaultIpMode;
    this.ipMode = defaultIpMode;
    this.clock = Objects.requireNonNull(clock, "clock");
    this.meters = Objects.requireNonNull(meters, "meters");
    this.pg =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(PG_QUEUE),
            r -> {
              Thread t = new Thread(r, "argos-dbm-pg");
              t.setDaemon(true);
              return t;
            });
  }

  // --- statement statistics --------------------------------------------------------------------

  @Override
  public void queryStats(TargetInfo target, QueryStatPoll poll) {
    try {
      doQueryStats(target, poll);
    } catch (RuntimeException e) {
      failed("query_stats", e);
    }
  }

  private void doQueryStats(TargetInfo target, QueryStatPoll poll) {
    TargetState st = state(target);
    planChangeTail(st, target.entityId(), poll.at());
    int dialect = SqlSignatures.dialect(target.vendor());
    long entityId = target.entityId();
    Instant at = poll.at();
    long tsSeconds = at.getEpochSecond();
    List<DbmRepository.TextRow> texts = new ArrayList<>();
    List<Long> touch = new ArrayList<>();
    Map<TopQueries.Key, TopQueries.Agg> rows;
    List<ProcedureOut> procedures = new ArrayList<>();
    synchronized (st) {
      Map<String, QueryStatRow> bySource = new HashMap<>();
      List<DeltaEngine.Input> inputs = new ArrayList<>(Math.min(poll.rows().size(), MAX_POLL_ROWS));
      for (QueryStatRow r : poll.rows()) {
        if (bySource.size() >= MAX_POLL_ROWS) {
          drop("query_stats", "row_cap");
          continue;
        }
        if (!valid(r)) {
          drop("query_stats", "invalid");
          continue;
        }
        if (bySource.putIfAbsent(r.sourceId(), r) != null) {
          drop("query_stats", "duplicate");
          continue;
        }
        if (!st.known.containsKey(r.sourceId()) && r.text() != null) {
          SqlSignatures.Signed s =
              SqlSignatures.sign(
                  r.text(), dialect, r.textTruncated(), entityId + ":" + r.sourceId());
          st.known.put(
              r.sourceId(),
              new Known(
                  s.signature(), s.truncated() || s.unparsed(), Identifiers.clean(r.database())));
          if (st.textDue(s.signature(), at)) {
            texts.add(textRow(entityId, s, procedureName(r.procedure()), at));
          }
        }
        inputs.add(
            new DeltaEngine.Input(
                r.sourceId(),
                r.entrySince(),
                r.calls(),
                r.totalTimeMs(),
                r.rows(),
                r.errors(),
                r.extra()));
      }
      QueryStatRow overflow = poll.overflow();
      if (overflow != null && valid(overflow)) {
        inputs.add(
            new DeltaEngine.Input(
                OVERFLOW_ID,
                overflow.entrySince(),
                overflow.calls(),
                overflow.totalTimeMs(),
                overflow.rows(),
                overflow.errors(),
                overflow.extra()));
      }
      DeltaEngine.Result result =
          st.statements.apply(at, poll.statsResetAt(), inputs, poll.truncated());
      if (result.untracked() > 0) {
        drop("query_stats", "untracked", result.untracked());
      }
      st.lastTruncated = poll.truncated();
      TopQueries top = new TopQueries();
      for (DeltaEngine.Delta d : result.deltas()) {
        QueryStatRow r = bySource.get(d.sourceId());
        Known k = r == null ? null : st.known.get(d.sourceId());
        TopQueries.Key key =
            k == null
                ? new TopQueries.Key(0, "", "")
                : new TopQueries.Key(
                    k.signature(), Identifiers.clean(r.database()), Identifiers.clean(r.user()));
        top.add(key, d.calls(), d.totalTimeMs(), d.rows(), d.errors(), d.present(), d.extra());
      }
      rows = top.rows(TopQueries.TOP);
      Set<Long> signatures = new HashSet<>();
      for (TopQueries.Key key : rows.keySet()) {
        if (key.signature() != 0
            && signatures.add(key.signature())
            && st.touchDue(key.signature(), at)) {
          touch.add(key.signature());
        }
      }
      procedures(st, poll, procedures);
    }
    for (Map.Entry<TopQueries.Key, TopQueries.Agg> e : rows.entrySet()) {
      TopQueries.Key k = e.getKey();
      TopQueries.Agg a = e.getValue();
      writer.add(
          Table.DBM_QUERY_STAT,
          b -> {
            b.i64(entityId);
            b.i64(k.signature());
            b.i32((int) tsSeconds);
            b.string(k.database());
            b.string(k.user());
            b.i64(a.calls);
            b.f64(a.totalTimeMs);
            b.i64(a.rows);
            b.i64(a.errors);
            b.i64(a.present);
            for (double x : a.extra) {
              b.f64(x);
            }
          });
    }
    for (ProcedureOut p : procedures) {
      writer.add(
          Table.DBM_PROCEDURE_STAT,
          b -> {
            b.i64(entityId);
            b.i32((int) tsSeconds);
            b.string(p.database());
            b.string(p.schema());
            b.string(p.name());
            b.string(p.type());
            b.i64(p.delta().calls());
            b.f64(p.delta().totalTimeMs());
            b.i64(p.delta().present());
            double[] x = p.delta().extra();
            b.f64(x[QueryStatColumn.WORKER_TIME_MS.bit()]);
            b.f64(x[QueryStatColumn.LOGICAL_READS.bit()]);
            b.f64(x[QueryStatColumn.PHYSICAL_READS.bit()]);
            b.f64(x[QueryStatColumn.LOGICAL_WRITES.bit()]);
            b.f64(x[QueryStatColumn.SPILLS.bit()]);
          });
    }
    storeTexts(texts);
    if (!touch.isEmpty()) {
      pg("text_touch", r -> r.touchTexts(entityId, touch, at));
    }
  }

  private record ProcedureOut(
      String database, String schema, String name, String type, DeltaEngine.Delta delta) {}

  private void procedures(TargetState st, QueryStatPoll poll, List<ProcedureOut> out) {
    if (poll.procedures().isEmpty()) {
      return;
    }
    Map<String, ProcedureStatRow> bySource = new HashMap<>();
    List<DeltaEngine.Input> inputs = new ArrayList<>();
    for (ProcedureStatRow p : poll.procedures()) {
      if (bySource.size() >= MAX_POLL_ROWS) {
        drop("procedure_stats", "row_cap");
        continue;
      }
      if (p.sourceId().isBlank()
          || p.name().isBlank()
          || p.calls() < 0
          || !finiteNonNegative(p.totalTimeMs())) {
        drop("procedure_stats", "invalid");
        continue;
      }
      if (bySource.putIfAbsent(p.sourceId(), p) != null) {
        drop("procedure_stats", "duplicate");
        continue;
      }
      inputs.add(
          new DeltaEngine.Input(
              p.sourceId(), p.entrySince(), p.calls(), p.totalTimeMs(), 0, null, clean(p.extra())));
    }
    DeltaEngine.Result result =
        st.procedures.apply(poll.at(), poll.statsResetAt(), inputs, poll.truncated());
    for (DeltaEngine.Delta d : result.deltas()) {
      ProcedureStatRow p = bySource.get(d.sourceId());
      if (p != null) {
        out.add(
            new ProcedureOut(
                Identifiers.clean(p.database()),
                Identifiers.clean(p.schema()),
                Identifiers.clean(p.name()),
                Identifiers.clean(p.type()),
                d));
      }
    }
  }

  @Override
  public boolean needsText(TargetInfo target, String sourceId) {
    TargetState st = states.get(target.id());
    if (st == null || sourceId == null) {
      return true;
    }
    synchronized (st) {
      return !st.known.containsKey(sourceId);
    }
  }

  // --- activity -------------------------------------------------------------------------------

  @Override
  public void activity(TargetInfo target, ActivitySnapshot snapshot) {
    try {
      doActivity(target, snapshot);
    } catch (RuntimeException e) {
      failed("activity", e);
    }
  }

  private record SessionOut(ActivityAnalysis.Session session, long signature, boolean truncated) {}

  private void doActivity(TargetInfo target, ActivitySnapshot snapshot) {
    TargetState st = state(target);
    int dialect = SqlSignatures.dialect(target.vendor());
    long entityId = target.entityId();
    Instant at = snapshot.at();
    long tsSeconds = at.getEpochSecond();
    ActivityAnalysis.Result result = ActivityAnalysis.analyse(at, snapshot.sessions());
    List<SessionOut> sessions = new ArrayList<>(result.sessions().size());
    List<DbmRepository.TextRow> texts = new ArrayList<>();
    synchronized (st) {
      for (ActivityAnalysis.Session s : result.sessions()) {
        SessionSample sample = s.sample();
        Known k = sample.sourceId() == null ? null : st.known.get(sample.sourceId());
        String text = sample.text();
        if (k == null && text != null && !text.isBlank()) {
          long rawHash = Xxh3.hash64(text) ^ (sample.textTruncated() ? 1 : 0);
          k = st.activityCache.get(rawHash);
          if (k == null) {
            String key =
                entityId + ":" + (sample.sourceId() == null ? "activity" : sample.sourceId());
            SqlSignatures.Signed signed =
                SqlSignatures.sign(text, dialect, sample.textTruncated(), key);
            k = new Known(signed.signature(), signed.truncated() || signed.unparsed());
            st.activityCache.put(rawHash, k);
            if (st.textDue(signed.signature(), at)) {
              texts.add(textRow(entityId, signed, null, at));
            }
          }
        }
        sessions.add(new SessionOut(s, k == null ? 0 : k.signature(), k != null && k.truncated()));
      }
    }
    boolean truncated = snapshot.truncated() || result.cut();
    writer.add(
        Table.DBM_ACTIVITY,
        b -> {
          b.i64(entityId);
          b.i32((int) tsSeconds);
          b.u8(2);
          b.string("");
          b.string("");
          b.string("");
          b.string("");
          b.string("");
          b.u8(4);
          b.u8(0);
          b.u8(0);
          b.string("");
          b.i64(0);
          b.string("");
          b.u8(0);
          b.i64(-1);
          b.i64(-1);
          b.i64(-1);
          b.varint(0);
          b.i32(0);
          b.u8(0);
          b.i32(result.total());
          b.i32(result.active());
          b.i32(result.blocked());
          b.i32(result.idleInTransaction());
          b.u8(truncated ? 1 : 0);
        });
    String mode = ipMode();
    for (SessionOut o : sessions) {
      ActivityAnalysis.Session s = o.session();
      SessionSample x = s.sample();
      List<String> blockedBy = new ArrayList<>();
      for (String id : x.blockedBy()) {
        if (blockedBy.size() >= MAX_BLOCKED_BY) {
          break;
        }
        blockedBy.add(Identifiers.clean(id));
      }
      String address = Identifiers.clientAddress(x.clientAddress(), mode);
      writer.add(
          Table.DBM_ACTIVITY,
          b -> {
            b.i64(entityId);
            b.i32((int) tsSeconds);
            b.u8(1);
            b.string(Identifiers.clean(x.sessionId()));
            b.string(Identifiers.clean(x.database()));
            b.string(Identifiers.clean(x.user()));
            b.string(Identifiers.clean(x.applicationName()));
            b.string(address);
            b.u8(stateCode(x.state()));
            b.u8(x.background() ? 1 : 0);
            b.u8(waitCode(x.waitGroup()));
            b.string(Identifiers.clean(x.waitEvent()));
            b.i64(o.signature());
            b.string(Identifiers.clean(x.sourceId()));
            b.u8(o.truncated() ? 1 : 0);
            b.i64(s.statementElapsedMs());
            b.i64(s.transactionElapsedMs());
            b.i64(s.stateElapsedMs());
            b.varint(blockedBy.size());
            for (String id : blockedBy) {
              b.string(id);
            }
            b.i32(s.blockingCount());
            b.u8(s.rootBlocker() ? 1 : 0);
            b.i32(0);
            b.i32(0);
            b.i32(0);
            b.i32(0);
            b.u8(0);
          });
    }
    storeTexts(texts);
    derivedMetrics(entityId, at, result);
  }

  private void derivedMetrics(long entityId, Instant at, ActivityAnalysis.Result r) {
    MetricSink sink = metrics.getIfAvailable();
    if (sink == null) {
      return;
    }
    List<MetricPoint> points = new ArrayList<>();
    for (WaitGroup g : WaitGroup.values()) {
      points.add(
          new MetricPoint(
              entityId,
              "db_active_sessions",
              Map.of("wait_group", g.name().toLowerCase(Locale.ROOT)),
              MetricKind.GAUGE,
              "1",
              at,
              r.activeByGroup().getOrDefault(g, 0)));
    }
    points.add(gauge(entityId, "db_blocked_sessions", "1", at, r.blocked()));
    points.add(
        gauge(entityId, "db_blocking_duration_max_seconds", "s", at, r.blockingMaxSeconds()));
    points.add(gauge(entityId, "db_longest_query_seconds", "s", at, r.longestQuerySeconds()));
    points.add(
        gauge(
            entityId,
            "db_idle_in_transaction_max_seconds",
            "s",
            at,
            r.idleInTransactionMaxSeconds()));
    sink.write(points);
  }

  private static MetricPoint gauge(long entityId, String name, String unit, Instant at, double v) {
    return new MetricPoint(entityId, name, Map.of(), MetricKind.GAUGE, unit, at, v);
  }

  static int stateCode(SessionState s) {
    return switch (s) {
      case ACTIVE -> 1;
      case IDLE_IN_TRANSACTION -> 2;
      case IDLE -> 3;
      case OTHER -> 4;
    };
  }

  static int waitCode(@Nullable WaitGroup g) {
    if (g == null) {
      return 0;
    }
    return switch (g) {
      case CPU -> 1;
      case IO -> 2;
      case LOCK -> 3;
      case COMMIT_LOG -> 4;
      case NETWORK -> 5;
      case OTHER -> 6;
    };
  }

  // --- plans ----------------------------------------------------------------------------------

  @Override
  public boolean wantsPlan(TargetInfo target, String statementText) {
    try {
      if (statementText == null || statementText.isBlank()) {
        return false;
      }
      SqlSignatures.Signed s =
          SqlSignatures.sign(
              statementText,
              SqlSignatures.dialect(target.vendor()),
              false,
              target.entityId() + ":plan");
      if (s.unparsed() || s.truncated()) {
        return false;
      }
      TargetState st = state(target);
      long now = clock.millis();
      synchronized (st) {
        return st.planAsks.allow(s.signature(), now, PLANS_PER_QUERY_HOUR);
      }
    } catch (RuntimeException e) {
      failed("plan", e);
      return false;
    }
  }

  @Override
  public void plan(TargetInfo target, PlanSample plan) {
    try {
      doPlan(target, plan);
    } catch (RuntimeException e) {
      failed("plan", e);
    }
  }

  private void doPlan(TargetInfo target, PlanSample plan) {
    if (plan.plan().length() > PlanDocuments.MAX_PLAN_CHARS) {
      drop("plan", "too_large");
      return;
    }
    int dialect = SqlSignatures.dialect(target.vendor());
    long entityId = target.entityId();
    SqlSignatures.Signed s =
        SqlSignatures.sign(plan.statementText(), dialect, false, entityId + ":plan");
    if (s.unparsed() || s.truncated()) {
      drop("plan", "text_unusable");
      return;
    }
    String masked = PlanDocuments.mask(plan.format(), plan.plan(), dialect);
    if (masked == null) {
      drop("plan", "unreadable");
      return;
    }
    TargetState st = state(target);
    Instant at = plan.at();
    long now = clock.millis();
    long querySignature;
    long planSignature = PlanDocuments.signature(plan.format(), masked, plan.vendorPlanHash());
    boolean writeDocument;
    boolean textDue;
    String database;
    synchronized (st) {
      Known k = plan.sourceId() == null ? null : st.known.get(plan.sourceId());
      querySignature = k != null && !k.truncated() ? k.signature() : s.signature();
      database = k == null ? "" : k.database();
      long key = Xxh3.hash64(querySignature + ":" + planSignature);
      if (!st.planSamples.allow(key, now, SAMPLES_PER_PLAN_HOUR)) {
        drop("plan", "cap");
        return;
      }
      Long written = st.planWritten.get(key);
      writeDocument = written == null || now - written >= PLAN_REWRITE.toMillis();
      if (writeDocument) {
        st.planWritten.put(key, now);
      }
      textDue = querySignature == s.signature() && st.textDue(s.signature(), at);
    }
    planCost(st, entityId, querySignature, planSignature, plan.totalCost(), database, at);
    double cost = plan.totalCost() == null ? Double.NaN : plan.totalCost();
    double estimated = plan.estimatedRows() == null ? Double.NaN : plan.estimatedRows();
    long tsSeconds = at.getEpochSecond();
    long qs = querySignature;
    if (writeDocument) {
      String hash = Identifiers.clean(plan.vendorPlanHash());
      writer.add(
          Table.DBM_PLAN,
          b -> {
            b.i64(entityId);
            b.i64(qs);
            b.i64(planSignature);
            b.i32((int) tsSeconds);
            b.string(plan.format().name().toLowerCase(Locale.ROOT));
            b.string(masked);
            b.string(hash);
            b.f64(cost);
            b.f64(estimated);
          });
    }
    writer.add(
        Table.DBM_PLAN_SAMPLE,
        b -> {
          b.i64(entityId);
          b.i64(qs);
          b.i64(planSignature);
          b.i32((int) tsSeconds);
          b.f64(cost);
          b.f64(estimated);
        });
    if (textDue) {
      storeTexts(List.of(textRow(entityId, s, null, at)));
    }
  }

  /**
   * The plan cost change check of one plan sample (ADR-0011 C-323) on the PostgreSQL worker: the
   * query's baseline (cheapest plan and the plans known) is read from {@code dbm_plan_baselines}
   * the first time after a start, so a restart keeps it; without PostgreSQL it runs here, in
   * memory.
   */
  private void planCost(
      TargetState st,
      long entityId,
      long querySignature,
      long planSignature,
      @Nullable Double cost,
      String database,
      Instant at) {
    if (repository == null) {
      checkPlanCost(null, st, entityId, querySignature, planSignature, cost, database, at);
      return;
    }
    pg(
        "plan_baseline",
        r -> checkPlanCost(r, st, entityId, querySignature, planSignature, cost, database, at));
  }

  /** Compares a plan with its query's baseline; a change writes an event and the ratio series. */
  void checkPlanCost(
      @Nullable DbmRepository r,
      TargetState st,
      long entityId,
      long querySignature,
      long planSignature,
      @Nullable Double cost,
      String database,
      Instant at) {
    PlanCosts c;
    synchronized (st) {
      c = st.planCosts.get(querySignature);
    }
    if (c == null) {
      PlanCosts loaded = new PlanCosts();
      DbmRepository.BaselineRow row = r == null ? null : r.baseline(entityId, querySignature);
      if (row != null) {
        loaded.plans.addAll(row.plans());
        loaded.cheapest = row.cheapestCost();
        loaded.cheapestPlan = row.cheapestPlan();
        loaded.writtenAtMs = row.seenAt().toEpochMilli();
      }
      synchronized (st) {
        c = st.planCosts.computeIfAbsent(querySignature, k -> loaded);
      }
    }
    PlanCosts.Change change;
    DbmRepository.BaselineRow write = null;
    long now = at.toEpochMilli();
    synchronized (st) {
      change = c.record(planSignature, cost);
      if (c.dirty || now - c.writtenAtMs >= BASELINE_TOUCH.toMillis()) {
        if (Double.isFinite(c.cheapest)) {
          write =
              new DbmRepository.BaselineRow(
                  querySignature, c.cheapestPlan, c.cheapest, List.copyOf(c.plans), at);
        }
        c.dirty = false;
        c.writtenAtMs = now;
      }
      if (change != null) {
        st.recentPlanChanges.put(querySignature, new RecentPlanChange(database, now));
      }
    }
    if (r != null && write != null) {
      r.upsertBaseline(entityId, write);
    }
    if (change == null) {
      return;
    }
    if (r != null) {
      r.insertEvent(
          new DbmRepository.EventRow(
              0,
              entityId,
              null,
              at,
              "plan_cost_change",
              null,
              null,
              querySignature,
              planSignature,
              change.previousPlan(),
              change.cost(),
              change.previousCost(),
              change.ratio(),
              database));
    }
    MetricSink sink = metrics.getIfAvailable();
    if (sink != null) {
      sink.write(
          List.of(
              planChangePoint(entityId, querySignature, database, at, change.ratio()),
              // Version 1 of the plan cost change template counted this untagged series.
              new MetricPoint(
                  entityId, "db_plan_cost_regressions", Map.of(), MetricKind.COUNTER, "1", at, 1)));
    }
  }

  private static MetricPoint planChangePoint(
      long entityId, long querySignature, String database, Instant at, double ratio) {
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put("query_signature", SqlSignatures.format(querySignature));
    labels.put("db_entity", Long.toUnsignedString(entityId));
    if (!database.isEmpty()) {
      labels.put("database", database);
    }
    return new MetricPoint(
        entityId, "db_plan_cost_change_ratio", labels, MetricKind.GAUGE, "1", at, ratio);
  }

  /**
   * The 0 points of the plan cost change series of a target's recent changes (an hour after each),
   * written at every statistics poll so the alert's window empties and it resolves.
   */
  private void planChangeTail(TargetState st, long entityId, Instant at) {
    List<MetricPoint> points = new ArrayList<>();
    long now = at.toEpochMilli();
    synchronized (st) {
      if (st.recentPlanChanges.isEmpty()) {
        return;
      }
      var it = st.recentPlanChanges.entrySet().iterator();
      while (it.hasNext()) {
        Map.Entry<Long, RecentPlanChange> e = it.next();
        long age = now - e.getValue().atMs();
        if (age > PLAN_CHANGE_TAIL.toMillis()) {
          it.remove();
        } else if (age > 0) {
          points.add(planChangePoint(entityId, e.getKey(), e.getValue().database(), at, 0));
        }
      }
    }
    MetricSink sink = metrics.getIfAvailable();
    if (sink != null && !points.isEmpty()) {
      sink.write(points);
    }
  }

  // --- replication roles --------------------------------------------------------------------

  /**
   * The replication role a target's metrics item read this cycle (ADR-0011 C-323): compared with
   * the last one ({@code dbm_roles}, so a failover while the server was down still counts), a
   * change is a {@code role_change} event; {@code db_role_changes} is 1 then and 0 otherwise, so
   * the role change alert resolves after its window. An unknown role is ignored.
   */
  @Override
  public void role(TargetInfo target, String role, @Nullable Long clusterEntityId, Instant at) {
    try {
      String normalized = DbRoles.normalize(role);
      if (normalized == null) {
        return;
      }
      TargetState st = state(target);
      long entityId = target.entityId();
      if (repository == null) {
        checkRole(null, st, entityId, normalized, clusterEntityId, at);
        return;
      }
      pg("role", r -> checkRole(r, st, entityId, normalized, clusterEntityId, at));
    } catch (RuntimeException e) {
      failed("role", e);
    }
  }

  void checkRole(
      @Nullable DbmRepository r,
      TargetState st,
      long entityId,
      String role,
      @Nullable Long clusterEntityId,
      Instant at) {
    String before;
    boolean loaded;
    synchronized (st) {
      before = st.role;
      loaded = st.roleLoaded;
    }
    Instant changedAt = null;
    if (!loaded) {
      DbmRepository.RoleRow row = r == null ? null : r.roles(List.of(entityId)).get(entityId);
      before = row == null ? null : row.role();
      changedAt = row == null ? null : row.changedAt();
    }
    boolean changed = before != null && !before.equals(role);
    long now = at.toEpochMilli();
    boolean write;
    synchronized (st) {
      if (!loaded) {
        st.roleChangedAt = changedAt;
        st.roleLoaded = true;
      }
      if (changed) {
        st.roleChangedAt = at;
      }
      write = changed || !loaded || now - st.roleWrittenAtMs >= ROLE_TOUCH.toMillis();
      if (write) {
        st.roleWrittenAtMs = now;
      }
      st.role = role;
      changedAt = st.roleChangedAt;
    }
    if (r != null && write) {
      r.upsertRole(new DbmRepository.RoleRow(entityId, role, changedAt, at));
    }
    if (r != null && changed) {
      r.insertEvent(
          new DbmRepository.EventRow(
              0,
              entityId,
              clusterEntityId,
              at,
              "role_change",
              before,
              role,
              null,
              null,
              null,
              null,
              null,
              null,
              ""));
    }
    MetricSink sink = metrics.getIfAvailable();
    if (sink != null) {
      Map<String, String> labels = new LinkedHashMap<>();
      labels.put("db_entity", Long.toUnsignedString(entityId));
      labels.put("role", role);
      sink.write(
          List.of(
              new MetricPoint(
                  entityId,
                  "db_role_changes",
                  labels,
                  MetricKind.COUNTER,
                  "1",
                  at,
                  changed ? 1 : 0)));
    }
  }

  /** The last role of a target this server read, or null. */
  public @Nullable String lastRole(UUID targetId) {
    TargetState st = states.get(targetId);
    if (st == null) {
      return null;
    }
    synchronized (st) {
      return st.role;
    }
  }

  // --- settings and indexes ---------------------------------------------------------------------

  @Override
  public void settings(TargetInfo target, SettingsSnapshot settings) {
    try {
      long entityId = target.entityId();
      Map<String, DbmRepository.SettingRow> rows = new LinkedHashMap<>();
      for (ServerSetting s : settings.settings()) {
        if (rows.size() >= MAX_SETTINGS) {
          drop("settings", "row_cap");
          break;
        }
        String name = Identifiers.clean(s.name());
        if (name.isEmpty()) {
          drop("settings", "invalid");
          continue;
        }
        boolean secret = Identifiers.secretSetting(name);
        rows.putIfAbsent(
            name,
            new DbmRepository.SettingRow(
                name,
                settingValue(s.value(), secret),
                emptyToNull(Identifiers.clean(s.unit())),
                settingValue(s.defaultValue(), secret),
                emptyToNull(Identifiers.clean(s.source())),
                s.pendingRestart(),
                null));
      }
      Instant at = settings.at();
      pg("settings", r -> replaceSettings(r, entityId, rows, at));
    } catch (RuntimeException e) {
      failed("settings", e);
    }
  }

  /** Compares with the stored settings and replaces them (on the PostgreSQL worker). */
  static void replaceSettings(
      DbmRepository r, long entityId, Map<String, DbmRepository.SettingRow> rows, Instant at) {
    Map<String, DbmRepository.SettingRow> before = r.settings(entityId, MAX_SETTINGS);
    List<DbmRepository.SettingRow> next = new ArrayList<>(rows.size());
    List<DbmRepository.HistoryRow> history = new ArrayList<>();
    boolean first = before.isEmpty();
    for (DbmRepository.SettingRow s : rows.values()) {
      DbmRepository.SettingRow old = before.get(s.name());
      Instant changedAt = null;
      if (old != null) {
        changedAt = old.valueChangedAt();
        if (!Objects.equals(old.value(), s.value())) {
          changedAt = at;
          history.add(new DbmRepository.HistoryRow(s.name(), old.value(), s.value(), at));
        }
      } else if (!first) {
        changedAt = at;
        history.add(new DbmRepository.HistoryRow(s.name(), null, s.value(), at));
      }
      next.add(
          new DbmRepository.SettingRow(
              s.name(),
              s.value(),
              s.unit(),
              s.defaultValue(),
              s.source(),
              s.pendingRestart(),
              changedAt));
    }
    if (!first) {
      for (DbmRepository.SettingRow old : before.values()) {
        if (!rows.containsKey(old.name())) {
          history.add(new DbmRepository.HistoryRow(old.name(), old.value(), null, at));
        }
      }
    }
    r.replaceSettings(entityId, next, history, at);
  }

  static @Nullable String settingValue(@Nullable String value, boolean secret) {
    if (value == null) {
      return null;
    }
    if (secret) {
      return value.isEmpty() ? "" : Identifiers.SECRET;
    }
    StringBuilder out = new StringBuilder(Math.min(value.length(), MAX_SETTING_VALUE));
    for (int i = 0; i < value.length() && out.length() < MAX_SETTING_VALUE; i++) {
      char c = value.charAt(i);
      if (!Character.isISOControl(c) || c == '\t') {
        out.append(c);
      }
    }
    return out.toString();
  }

  @Override
  public void indexes(TargetInfo target, IndexSnapshot indexes) {
    try {
      long entityId = target.entityId();
      int dialect = SqlSignatures.dialect(target.vendor());
      List<DbmRepository.IndexRow> rows = new ArrayList<>();
      Set<List<String>> keys = new HashSet<>();
      for (IndexInfo i : indexes.indexes()) {
        if (rows.size() >= MAX_INDEXES) {
          drop("indexes", "row_cap");
          break;
        }
        String database = Identifiers.clean(i.database());
        String schema = Identifiers.clean(i.schema());
        String table = Identifiers.clean(i.table());
        String index = Identifiers.clean(i.index());
        if (table.isEmpty()
            || index.isEmpty()
            || !keys.add(List.of(database, schema, table, index))) {
          drop("indexes", "invalid");
          continue;
        }
        List<String> columns = new ArrayList<>();
        for (String c : i.columns()) {
          if (columns.size() >= MAX_INDEX_COLUMNS) {
            break;
          }
          columns.add(indexColumn(c, dialect));
        }
        rows.add(
            new DbmRepository.IndexRow(
                database,
                schema,
                table,
                index,
                columns,
                i.unique(),
                i.primary(),
                i.scans() == null || i.scans() < 0 ? null : i.scans(),
                i.sizeBytes() == null || i.sizeBytes() < 0 ? null : i.sizeBytes(),
                indexes.at()));
      }
      List<DbmRepository.MissingIndexRow> missing = missingIndexes(indexes);
      List<DbmRepository.TableStatRow> tables = tableStats(indexes);
      pg(
          "indexes",
          r -> {
            r.replaceIndexes(entityId, rows);
            r.replaceMissingIndexes(entityId, missing);
            if (!tables.isEmpty()) {
              r.replaceTableStats(entityId, tables);
            }
          });
    } catch (RuntimeException e) {
      failed("indexes", e);
    }
  }

  /**
   * The table scan statistics of a snapshot (ADR-0011 C-323): names cleaned, negative numbers
   * dropped, duplicates dropped, at most {@value #MAX_TABLE_STATS}.
   */
  List<DbmRepository.TableStatRow> tableStats(IndexSnapshot indexes) {
    List<DbmRepository.TableStatRow> out = new ArrayList<>();
    Set<List<String>> keys = new HashSet<>();
    for (TableStat t : indexes.tables()) {
      if (out.size() >= MAX_TABLE_STATS) {
        drop("indexes", "row_cap");
        break;
      }
      String database = Identifiers.clean(t.database());
      String schema = Identifiers.clean(t.schema());
      String table = Identifiers.clean(t.table());
      if (table.isEmpty() || !keys.add(List.of(database, schema, table))) {
        drop("indexes", "invalid");
        continue;
      }
      out.add(
          new DbmRepository.TableStatRow(
              database,
              schema,
              table,
              nonNegative(t.liveRows()),
              nonNegative(t.seqScans()),
              nonNegative(t.seqRowsRead()),
              nonNegative(t.indexScans()),
              nonNegative(t.sizeBytes()),
              indexes.at()));
    }
    return out;
  }

  private static @Nullable Long nonNegative(@Nullable Long v) {
    return v == null || v < 0 ? null : v;
  }

  /** The optimizer's suggestions of a snapshot: names cleaned, numbers checked, at most 200. */
  List<DbmRepository.MissingIndexRow> missingIndexes(IndexSnapshot indexes) {
    List<DbmRepository.MissingIndexRow> out = new ArrayList<>();
    for (MissingIndex m : indexes.missing()) {
      if (out.size() >= MAX_MISSING_INDEXES) {
        drop("indexes", "row_cap");
        break;
      }
      String table = Identifiers.clean(m.table());
      List<String> equality = columnNames(m.equalityColumns());
      List<String> inequality = columnNames(m.inequalityColumns());
      if (table.isEmpty()
          || m.seeks() < 0
          || m.scans() < 0
          || (equality.isEmpty() && inequality.isEmpty())) {
        drop("indexes", "invalid");
        continue;
      }
      out.add(
          new DbmRepository.MissingIndexRow(
              Identifiers.clean(m.database()),
              Identifiers.clean(m.schema()),
              table,
              equality,
              inequality,
              columnNames(m.includedColumns()),
              m.seeks(),
              m.scans(),
              nonNegative(m.avgTotalUserCost()),
              percent(m.avgUserImpact()),
              indexes.at()));
    }
    return out;
  }

  /** Column names (never expressions): cleaned, empty ones dropped, at most 64. */
  static List<String> columnNames(List<String> names) {
    List<String> out = new ArrayList<>();
    for (String n : names) {
      String c = Identifiers.clean(n);
      if (!c.isEmpty() && out.size() < MAX_INDEX_COLUMNS) {
        out.add(c);
      }
    }
    return out;
  }

  private static @Nullable Double nonNegative(@Nullable Double v) {
    return v == null || !Double.isFinite(v) || v < 0 ? null : v;
  }

  private static @Nullable Double percent(@Nullable Double v) {
    return v == null || !Double.isFinite(v) || v < 0 ? null : Math.min(v, 100.0);
  }

  /** A plain column name as is; an expression (which may hold literals) masked. */
  static String indexColumn(@Nullable String column, int dialect) {
    if (column == null) {
      return "";
    }
    String c = column.strip();
    boolean plain = !c.isEmpty();
    for (int i = 0; i < c.length() && plain; i++) {
      char ch = c.charAt(i);
      plain = Character.isLetterOrDigit(ch) || ch == '_' || ch == '$' || ch == '.' || ch == '"';
    }
    String out = plain ? c : NORMALIZER.normalize(c, dialect);
    out = Identifiers.clean(out);
    return out.length() > MAX_INDEX_COLUMN_CHARS ? out.substring(0, MAX_INDEX_COLUMN_CHARS) : out;
  }

  // --- deadlocks ------------------------------------------------------------------------------

  @Override
  public void deadlocks(TargetInfo target, List<DeadlockReport> reports) {
    try {
      doDeadlocks(target, reports);
    } catch (RuntimeException e) {
      failed("deadlocks", e);
    }
  }

  private record ParticipantOut(DeadlockReport.Participant p, long signature) {}

  private void doDeadlocks(TargetInfo target, List<DeadlockReport> reports) {
    if (reports == null || reports.isEmpty()) {
      return;
    }
    TargetState st = state(target);
    int dialect = SqlSignatures.dialect(target.vendor());
    long entityId = target.entityId();
    int n = 0;
    for (DeadlockReport report : reports) {
      if (++n > MAX_DEADLOCKS_PER_CALL) {
        drop("deadlocks", "row_cap");
        continue;
      }
      String id = Identifiers.clean(report.id());
      if (id.isEmpty()) {
        drop("deadlocks", "invalid");
        continue;
      }
      List<ParticipantOut> participants = new ArrayList<>();
      List<DbmRepository.TextRow> texts = new ArrayList<>();
      synchronized (st) {
        if (!st.deadlockIds.add(id)) {
          continue;
        }
        st.trimDeadlockIds();
        for (DeadlockReport.Participant p : report.processes()) {
          if (participants.size() >= MAX_PARTICIPANTS) {
            break;
          }
          long signature = 0;
          String text = p.statementText();
          if (text != null && !text.isBlank()) {
            SqlSignatures.Signed s =
                SqlSignatures.sign(text, dialect, false, entityId + ":deadlock");
            signature = s.signature();
            if (st.textDue(signature, report.at())) {
              texts.add(textRow(entityId, s, null, report.at()));
            }
          }
          participants.add(new ParticipantOut(p, signature));
        }
      }
      String masked = "";
      boolean reportTruncated = false;
      if (report.rawReport() != null && !report.rawReport().isEmpty()) {
        String m =
            report.rawReport().length() > PlanDocuments.MAX_PLAN_CHARS
                ? null
                : XmlMasker.mask(report.rawReport(), dialect);
        if (m == null) {
          reportTruncated = true;
        } else if (m.length() > MAX_REPORT_CHARS) {
          masked = m.substring(0, MAX_REPORT_CHARS);
          reportTruncated = true;
        } else {
          masked = m;
        }
      }
      String reportText = masked;
      boolean cut = reportTruncated;
      long ms = report.at().toEpochMilli();
      String victim = Identifiers.clean(report.victimSessionId());
      writer.add(
          Table.DBM_DEADLOCK,
          b -> {
            b.i64(entityId);
            b.i64(ms);
            b.string(id);
            b.string(victim);
            b.varint(participants.size());
            for (ParticipantOut p : participants) {
              b.string(Identifiers.clean(p.p().sessionId()));
            }
            b.varint(participants.size());
            for (ParticipantOut p : participants) {
              b.u8(p.p().victim() ? 1 : 0);
            }
            b.varint(participants.size());
            for (ParticipantOut p : participants) {
              b.string(Identifiers.clean(p.p().database()));
            }
            b.varint(participants.size());
            for (ParticipantOut p : participants) {
              b.string(Identifiers.clean(p.p().user()));
            }
            b.varint(participants.size());
            for (ParticipantOut p : participants) {
              b.string(Identifiers.clean(p.p().applicationName()));
            }
            b.varint(participants.size());
            for (ParticipantOut p : participants) {
              b.string(Identifiers.clean(p.p().waitResource()));
            }
            b.varint(participants.size());
            for (ParticipantOut p : participants) {
              b.string(Identifiers.clean(p.p().lockMode()));
            }
            b.varint(participants.size());
            for (ParticipantOut p : participants) {
              b.i64(p.signature());
            }
            b.string(reportText);
            b.u8(cut ? 1 : 0);
          });
      storeTexts(texts);
    }
  }

  // --- lifecycle ------------------------------------------------------------------------------

  @Override
  public void forget(UUID targetId) {
    if (targetId != null) {
      states.remove(targetId);
    }
  }

  /** Targets with in-memory state. */
  int targets() {
    return states.size();
  }

  /** Whether the last statistics poll of a target was cut (shown on the collection status). */
  public boolean lastPollTruncated(UUID targetId) {
    TargetState st = states.get(targetId);
    if (st == null) {
      return false;
    }
    synchronized (st) {
      return st.lastTruncated;
    }
  }

  /** Waits until the PostgreSQL writes queued so far are done (tests). */
  boolean awaitPostgres(Duration timeout) throws InterruptedException {
    long end = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < end) {
      if (pg.getQueue().isEmpty() && pg.getActiveCount() == 0) {
        return true;
      }
      Thread.sleep(20);
    }
    return false;
  }

  @Override
  public void destroy() throws InterruptedException {
    pg.shutdown();
    if (!pg.awaitTermination(10, TimeUnit.SECONDS)) {
      pg.shutdownNow();
    }
  }

  // --- helpers --------------------------------------------------------------------------------

  private TargetState state(TargetInfo target) {
    long now = clock.millis();
    if (now - lastSweepMs > Duration.ofMinutes(10).toMillis()) {
      lastSweepMs = now;
      states.values().removeIf(s -> now - s.usedMs > STATE_IDLE.toMillis());
    }
    TargetState st = states.get(target.id());
    if (st == null) {
      if (states.size() >= MAX_TARGETS) {
        throw new IllegalStateException("too many targets");
      }
      st = states.computeIfAbsent(target.id(), id -> new TargetState());
    }
    st.usedMs = now;
    return st;
  }

  private static boolean valid(QueryStatRow r) {
    return !r.sourceId().isBlank()
        && r.sourceId().length() <= 1024
        && r.calls() >= 0
        && finiteNonNegative(r.totalTimeMs())
        && r.rows() >= 0
        && (r.errors() == null || r.errors() >= 0)
        && validExtra(r.extra());
  }

  private static boolean validExtra(Map<QueryStatColumn, Double> extra) {
    for (Double v : extra.values()) {
      if (!finiteNonNegative(v)) {
        return false;
      }
    }
    return true;
  }

  private static Map<QueryStatColumn, Double> clean(Map<QueryStatColumn, Double> extra) {
    if (validExtra(extra)) {
      return extra;
    }
    Map<QueryStatColumn, Double> out = new HashMap<>();
    extra.forEach(
        (k, v) -> {
          if (finiteNonNegative(v)) {
            out.put(k, v);
          }
        });
    return out;
  }

  private static boolean finiteNonNegative(double v) {
    return Double.isFinite(v) && v >= 0;
  }

  private static @Nullable String procedureName(@Nullable String procedure) {
    String p = Identifiers.clean(procedure);
    return p.isEmpty() ? null : p;
  }

  private static @Nullable String emptyToNull(String s) {
    return s.isEmpty() ? null : s;
  }

  private static DbmRepository.TextRow textRow(
      long entityId, SqlSignatures.Signed s, @Nullable String procedure, Instant at) {
    return new DbmRepository.TextRow(
        entityId, s.signature(), s.text(), s.truncated(), s.command(), procedure, at, at);
  }

  private void storeTexts(List<DbmRepository.TextRow> texts) {
    if (!texts.isEmpty()) {
      List<DbmRepository.TextRow> copy = List.copyOf(texts);
      pg("texts", r -> r.upsertTexts(copy));
    }
  }

  private interface PgWrite {
    void run(DbmRepository repository);
  }

  private void pg(String kind, PgWrite write) {
    DbmRepository r = repository;
    if (r == null) {
      return;
    }
    try {
      pg.execute(
          () -> {
            try {
              write.run(r);
            } catch (RuntimeException e) {
              drop(kind, "write_failed");
              LOG.warn(
                  "A Database Monitoring write to PostgreSQL failed ({}): {}",
                  kind,
                  e.getClass().getName());
            }
          });
    } catch (RejectedExecutionException e) {
      drop(kind, "queue_full");
    }
  }

  private String ipMode() {
    long now = clock.millis();
    if (now - ipModeAtMs < IP_MODE_TTL.toMillis()) {
      return ipMode;
    }
    ipModeAtMs = now;
    PrivacySettingsService service = privacy.getIfAvailable();
    if (service == null) {
      ipMode = defaultIpMode;
      return ipMode;
    }
    try {
      ipMode = service.defaultIpMode().mode();
    } catch (RuntimeException e) {
      LOG.debug("Reading the IP mode failed: {}", e.getClass().getName());
    }
    return ipMode;
  }

  private void drop(String kind, String reason) {
    drop(kind, reason, 1);
  }

  private void drop(String kind, String reason, int count) {
    dropped
        .computeIfAbsent(
            kind + "|" + reason,
            k ->
                Counter.builder("argos.dbm.input.dropped")
                    .description(
                        "Database Monitoring input the core did not keep, by kind and reason")
                    .tag("kind", kind)
                    .tag("reason", reason)
                    .register(meters))
        .increment(count);
  }

  private void failed(String kind, RuntimeException e) {
    drop(kind, "error");
    LOG.warn("Database Monitoring input failed ({}): {}", kind, e.getClass().getName());
  }

  /** What the core keeps of a statement row key. */
  record Known(long signature, boolean truncated, String database) {

    Known(long signature, boolean truncated) {
      this(signature, truncated, "");
    }
  }

  /** A per-key hourly allowance. */
  static final class HourlyCap {
    private final LinkedHashMap<Long, ArrayDeque<Long>> keys = new LinkedHashMap<>();
    private final int maxKeys;

    HourlyCap(int maxKeys) {
      this.maxKeys = maxKeys;
    }

    boolean allow(long key, long nowMs, int perHour) {
      ArrayDeque<Long> times = keys.get(key);
      if (times == null) {
        if (keys.size() >= maxKeys) {
          expire(nowMs);
          if (keys.size() >= maxKeys) {
            return false;
          }
        }
        times = new ArrayDeque<>();
        keys.put(key, times);
      }
      while (!times.isEmpty() && nowMs - times.peekFirst() >= 3_600_000L) {
        times.pollFirst();
      }
      if (times.size() >= perHour) {
        return false;
      }
      times.addLast(nowMs);
      return true;
    }

    private void expire(long nowMs) {
      keys.values().removeIf(t -> t.isEmpty() || nowMs - t.peekLast() >= 3_600_000L);
    }

    int size() {
      return keys.size();
    }
  }

  /** The state of one target; guarded by its own monitor. */
  static final class TargetState {
    final DeltaEngine statements = new DeltaEngine();
    final DeltaEngine procedures = new DeltaEngine();
    final Map<String, Known> known = lru(MAX_KNOWN);
    final Map<Long, Known> activityCache = lru(MAX_ACTIVITY_CACHE);
    final Map<Long, Long> textSeen = lru(MAX_TEXT_SEEN);
    final HourlyCap planAsks = new HourlyCap(MAX_PLAN_KEYS);
    final HourlyCap planSamples = new HourlyCap(MAX_PLAN_KEYS);
    final Map<Long, Long> planWritten = lru(MAX_PLAN_KEYS);
    final Map<Long, PlanCosts> planCosts = lru(MAX_PLAN_KEYS);
    final Map<Long, RecentPlanChange> recentPlanChanges = lru(MAX_RECENT_PLAN_CHANGES);
    final LinkedHashSet<String> deadlockIds = new LinkedHashSet<>();
    boolean lastTruncated;
    @Nullable String role;
    boolean roleLoaded;
    @Nullable Instant roleChangedAt;
    long roleWrittenAtMs = Long.MIN_VALUE / 2;
    volatile long usedMs;

    /** Whether the text of {@code signature} is to be stored now (first time or stale). */
    boolean textDue(long signature, Instant at) {
      Long seen = textSeen.get(signature);
      long now = at.toEpochMilli();
      if (seen != null && now - seen < TEXT_TOUCH.toMillis()) {
        return false;
      }
      textSeen.put(signature, now);
      return true;
    }

    /** Whether the last use of a stored text is to be moved now. */
    boolean touchDue(long signature, Instant at) {
      Long seen = textSeen.get(signature);
      long now = at.toEpochMilli();
      if (seen != null && now - seen < TEXT_TOUCH.toMillis()) {
        return false;
      }
      textSeen.put(signature, now);
      return true;
    }

    void trimDeadlockIds() {
      while (deadlockIds.size() > MAX_DEADLOCK_IDS) {
        deadlockIds.remove(deadlockIds.iterator().next());
      }
    }

    private static <K, V> Map<K, V> lru(int max) {
      return new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
          return size() > max;
        }
      };
    }
  }

  /** A recent plan cost change of a query: its database and when. */
  record RecentPlanChange(String database, long atMs) {}

  /**
   * The plans of one query: the signatures seen (oldest first, at most {@link
   * #MAX_PLANS_PER_QUERY}) and the cheapest plan with its cost; the baseline row of {@code
   * dbm_plan_baselines}.
   */
  static final class PlanCosts {
    final LinkedHashSet<Long> plans = new LinkedHashSet<>();
    double cheapest = Double.POSITIVE_INFINITY;
    long cheapestPlan;
    boolean dirty;
    long writtenAtMs = Long.MIN_VALUE / 2;

    /**
     * A plan cost change.
     *
     * @param previousPlan the cheapest plan before
     * @param previousCost its cost
     * @param cost the new plan's cost
     * @param ratio cost / previous cost
     */
    record Change(long previousPlan, double previousCost, double cost, double ratio) {}

    /**
     * Records a plan of the query; a change when the plan is new for the query and costs at least
     * {@link #PLAN_REGRESSION_FACTOR} times the cheapest plan seen before (the first plan of a
     * query is the baseline, never a change).
     */
    @Nullable Change record(long planSignature, @Nullable Double cost) {
      boolean known = !plans.add(planSignature);
      if (!known) {
        dirty = true;
        if (plans.size() > MAX_PLANS_PER_QUERY) {
          plans.remove(plans.iterator().next());
        }
      }
      if (cost == null || !Double.isFinite(cost) || cost <= 0) {
        return null;
      }
      Change change = null;
      if (!known && Double.isFinite(cheapest) && cost >= cheapest * PLAN_REGRESSION_FACTOR) {
        change = new Change(cheapestPlan, cheapest, cost, cost / cheapest);
      }
      if (cost < cheapest) {
        cheapest = cost;
        cheapestPlan = planSignature;
        dirty = true;
      }
      return change;
    }
  }

  /** Used by tests: the signatures of the known rows of a target. */
  Collection<Known> known(UUID targetId) {
    TargetState st = states.get(targetId);
    if (st == null) {
      return List.of();
    }
    synchronized (st) {
      return List.copyOf(st.known.values());
    }
  }
}
