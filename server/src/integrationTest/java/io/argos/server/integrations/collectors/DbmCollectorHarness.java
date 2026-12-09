/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.runner.Connector;
import io.argos.server.integrations.spi.Capability;
import io.argos.server.integrations.spi.CollectionContext;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.ActivitySnapshot;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.DeadlockReport;
import io.argos.server.integrations.spi.dbm.IndexSnapshot;
import io.argos.server.integrations.spi.dbm.PlanSample;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.SettingsSnapshot;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.io.StringWriter;
import java.io.Writer;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What the DBM collector integration tests share (ADR-0011 C-306): recording sinks, a run of one
 * item the way the integrations runner does it (check, then collect within the item's budget; an
 * unavailable capability or a query failure becomes the result the runner would record), a log
 * capture and random passwords.
 */
public final class DbmCollectorHarness {
  private DbmCollectorHarness() {}

  private static final SecureRandom RANDOM = new SecureRandom();

  /** A random password (letters and digits, starting with a letter, 27 characters). */
  public static String password() {
    String alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    StringBuilder out = new StringBuilder("Ar9");
    for (int i = 0; i < 24; i++) {
      out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return out.toString();
  }

  /** A DBM sink that keeps everything (needs every text, wants every plan). */
  public static final class RecordingDbm implements DbmSink {
    public final List<QueryStatPoll> polls = new CopyOnWriteArrayList<>();
    public final List<ActivitySnapshot> activity = new CopyOnWriteArrayList<>();
    public final List<PlanSample> plans = new CopyOnWriteArrayList<>();
    public final List<SettingsSnapshot> settings = new CopyOnWriteArrayList<>();
    public final List<IndexSnapshot> indexes = new CopyOnWriteArrayList<>();
    public final List<DeadlockReport> deadlocks = new CopyOnWriteArrayList<>();

    @Override
    public void queryStats(TargetInfo target, QueryStatPoll poll) {
      polls.add(poll);
    }

    @Override
    public boolean needsText(TargetInfo target, String sourceId) {
      return true;
    }

    @Override
    public void activity(TargetInfo target, ActivitySnapshot snapshot) {
      activity.add(snapshot);
    }

    /** Which statements' plans are wanted (all by default). */
    public volatile java.util.function.Predicate<String> planFilter = t -> true;

    @Override
    public boolean wantsPlan(TargetInfo target, String statementText) {
      return planFilter.test(statementText);
    }

    @Override
    public void plan(TargetInfo target, PlanSample plan) {
      plans.add(plan);
    }

    @Override
    public void settings(TargetInfo target, SettingsSnapshot snapshot) {
      settings.add(snapshot);
    }

    @Override
    public void indexes(TargetInfo target, IndexSnapshot snapshot) {
      indexes.add(snapshot);
    }

    @Override
    public void deadlocks(TargetInfo target, List<DeadlockReport> reports) {
      deadlocks.addAll(reports);
    }

    /** Everything recorded as text (the secret checks). */
    public String dump() {
      return polls + "\n" + activity + "\n" + plans + "\n" + settings + "\n" + indexes + "\n"
          + deadlocks;
    }
  }

  /** A metric sink that keeps every point and accepts all. */
  public static final class RecordingMetrics implements MetricSink {
    public final List<List<MetricPoint>> batches = new CopyOnWriteArrayList<>();

    @Override
    public WriteResult write(List<MetricPoint> points) {
      batches.add(List.copyOf(points));
      return new WriteResult(points.size(), 0, 0);
    }

    /** The points of the last batch. */
    public List<MetricPoint> last() {
      return batches.isEmpty() ? List.of() : batches.get(batches.size() - 1);
    }

    /** The points of the last batch with a name. */
    public List<MetricPoint> last(String name) {
      return last().stream().filter(p -> p.name().equals(name)).toList();
    }

    /** The value of the only point of the last batch with a name and labels, or null. */
    public Double value(String name, Map<String, String> labels) {
      return last().stream()
          .filter(p -> p.name().equals(name) && p.labels().equals(labels))
          .map(MetricPoint::value)
          .findFirst()
          .orElse(null);
    }
  }

  /** One item run: the capability and the result the runner would record. */
  public record Run(Capability capability, ItemResult result) {

    /** Whether the result is OK. */
    public boolean ok() {
      return result.status() == ItemStatus.OK;
    }
  }

  /** The context of one item run. */
  private record Context(
      TargetInfo target,
      SqlSession sql,
      MetricSink metrics,
      DbmSink dbm,
      Clock clock,
      Duration budget,
      Instant deadline)
      implements CollectionContext {}

  /** What the item runs produced (results, hints, details, facts) and their exception texts. */
  public static final List<String> OUTPUTS = new CopyOnWriteArrayList<>();

  /**
   * Runs an item as the runner does: {@code check} (a failure becomes an unavailable capability
   * with the classified reason), then, unless unavailable, {@code collect} within half the item's
   * interval (at most 30 s); a query failure becomes a critical result with the classified reason,
   * an OK result under a degraded capability a warning.
   */
  public static Run run(
      CollectionItem item,
      Connector.Session session,
      TargetInfo target,
      MetricSink metrics,
      DbmSink dbm,
      Clock clock) {
    Capability cap;
    try {
      cap = item.check(session, target);
    } catch (SQLException e) {
      FailureClassifier.Failure f =
          FailureClassifier.classify(e, target.vendor(), FailureClassifier.Stage.QUERY, null);
      OUTPUTS.add(String.valueOf(e));
      cap = Capability.unavailable(f.reason(), f.hint());
    }
    return collect(item, cap, session, target, metrics, dbm, clock);
  }

  /** Runs {@code collect} under a capability already known (the runner checks once an hour). */
  public static Run collect(
      CollectionItem item,
      Capability cap,
      Connector.Session session,
      TargetInfo target,
      MetricSink metrics,
      DbmSink dbm,
      Clock clock) {
    ItemResult result;
    if (cap.state() == Capability.State.UNAVAILABLE) {
      result =
          ItemResult.warning(
              Objects.requireNonNullElse(cap.reason(), Reasons.PRIVILEGE_MISSING),
              Objects.requireNonNullElse(cap.hint(), Reasons.hint(Reasons.PRIVILEGE_MISSING)),
              null,
              Map.of("capability", cap.state().key()));
    } else {
      Duration half = item.defaultInterval().dividedBy(2);
      Duration budget = half.compareTo(Duration.ofSeconds(30)) > 0 ? Duration.ofSeconds(30) : half;
      Instant deadline = clock.instant().plus(budget);
      // the connector of the tests runs on the system clock; the items on the jumping test clock
      session.deadline(Instant.now().plus(budget));
      try {
        result = item.collect(new Context(target, session, metrics, dbm, clock, budget, deadline));
        if (cap.state() == Capability.State.DEGRADED && result.status() == ItemStatus.OK) {
          result =
              ItemResult.warning(
                  Objects.requireNonNullElse(cap.reason(), Reasons.PRIVILEGE_MISSING),
                  Objects.requireNonNullElse(cap.hint(), Reasons.hint(Reasons.PRIVILEGE_MISSING)),
                  null,
                  result.facts());
        }
      } catch (SQLException e) {
        FailureClassifier.Failure f =
            FailureClassifier.classify(e, target.vendor(), FailureClassifier.Stage.QUERY, null);
        OUTPUTS.add(String.valueOf(e));
        result = ItemResult.critical(f.reason(), f.hint(), f.detail());
      } finally {
        session.deadline(null);
      }
    }
    OUTPUTS.add(item.id() + " " + cap + " " + result);
    return new Run(cap, result);
  }

  /** A target of a test. */
  public static TargetInfo target(
      io.argos.server.integrations.TargetSpec spec, String name, String database) {
    return new TargetInfo(
        UUID.randomUUID(), name, spec.vendor(), spec.entityId(), spec.identityKey(), database);
  }

  /** Something that may throw. */
  @FunctionalInterface
  public interface ThrowingRunnable {
    void run() throws Exception;
  }

  /**
   * Runs {@code action} with an extra Log4j appender on the root logger and returns what was
   * logged.
   */
  public static String capturingLog(ThrowingRunnable action) throws Exception {
    try (LogCapture capture = captureLog()) {
      action.run();
      return capture.text();
    }
  }

  /**
   * Adds a Log4j appender to the root logger until closed: everything logged meanwhile, as text.
   * log4j-core is only on the runtime class path of the suite, hence the reflection.
   */
  public static LogCapture captureLog() throws Exception {
    return new LogCapture();
  }

  /** What the root logger wrote while it was open. */
  public static final class LogCapture implements AutoCloseable {
    private final String name = "dbm-collector-it-" + UUID.randomUUID();
    private final StringWriter writer = new StringWriter();
    private final Object context;
    private final Object root;
    private final Object appender;
    private boolean closed;

    private LogCapture() throws Exception {
      Class<?> logManager = Class.forName("org.apache.logging.log4j.LogManager");
      context = logManager.getMethod("getContext", boolean.class).invoke(null, false);
      Object config = context.getClass().getMethod("getConfiguration").invoke(context);
      Class<?> filter = Class.forName("org.apache.logging.log4j.core.Filter");
      appender =
          Class.forName("org.apache.logging.log4j.core.appender.WriterAppender")
              .getMethod(
                  "createAppender",
                  Class.forName("org.apache.logging.log4j.core.StringLayout"),
                  filter,
                  Writer.class,
                  String.class,
                  boolean.class,
                  boolean.class)
              .invoke(null, null, null, writer, name, false, true);
      appender.getClass().getMethod("start").invoke(appender);
      root = config.getClass().getMethod("getRootLogger").invoke(config);
      root.getClass()
          .getMethod(
              "addAppender",
              Class.forName("org.apache.logging.log4j.core.Appender"),
              Class.forName("org.apache.logging.log4j.Level"),
              filter)
          .invoke(root, appender, null, null);
      context.getClass().getMethod("updateLoggers").invoke(context);
    }

    /** What was logged so far. */
    public synchronized String text() {
      return writer.toString();
    }

    @Override
    public synchronized void close() {
      if (closed) {
        return;
      }
      closed = true;
      try {
        root.getClass().getMethod("removeAppender", String.class).invoke(root, name);
        context.getClass().getMethod("updateLoggers").invoke(context);
        appender.getClass().getMethod("stop").invoke(appender);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("the log capture could not be removed", e);
      }
    }
  }

  /**
   * The system clock moved forward by the jumps of a test: each item run jumps past the cost window
   * and every per-item interval, so no run is throttled, while database times stay near.
   */
  public static final class JumpClock extends Clock {
    private volatile Duration offset = Duration.ZERO;

    /** Moves the clock forward. */
    public void jump(Duration by) {
      offset = offset.plus(by);
    }

    @Override
    public java.time.ZoneId getZone() {
      return java.time.ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).plus(offset);
    }
  }

  /** Collects into a list (names of what failed) instead of stopping at the first. */
  public static List<String> missing(Map<String, Boolean> checks) {
    List<String> out = new ArrayList<>();
    checks.forEach(
        (k, v) -> {
          if (!v) {
            out.add(k);
          }
        });
    return out;
  }
}
