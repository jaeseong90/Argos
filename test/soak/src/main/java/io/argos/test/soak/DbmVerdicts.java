/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.test.soak;

import io.argos.test.soak.SeriesMath.Point;
import io.argos.test.soak.SoakVerdicts.Criterion;
import io.argos.test.soak.SoakVerdicts.Verdict;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The Database Monitoring part of a soak run ({@code --dbm=postgres,mysql}, docs/21 §9: "24시간
 * soak(메모리·연결 누수 0, 대상 CPU 1% 미만 실측)", ADR-0011 C-306): the samples of the targets and the server,
 * and their verdicts.
 *
 * <ul>
 *   <li>T-SOAK-002a (invariant, every run): each target registered through the API, collecting,
 *       sampled and its query statistics stored.
 *   <li>T-SOAK-002b: the monitoring account's sessions on the target at most the account limit
 *       (PostgreSQL {@code CONNECTION LIMIT 5}, MySQL {@code MAX_USER_CONNECTIONS 3}, docs/21 §3.3)
 *       and not growing (the largest count of the last third of the run at most that of the first
 *       third).
 *   <li>T-SOAK-002c: the server's Database Monitoring heap (classes {@code io.argos.server.dbm.}
 *       and {@code io.argos.server.integrations.} of the class histogram) slope at most +50 KB/h,
 *       the agent heap limit of 18 §11.2.
 *   <li>T-SOAK-002d: the monitoring statements' time on the target at most 1 % of the wall time
 *       (docs/21 §3.3, the server's own {@code CostBudget}), read from the target's statistics
 *       ({@code pg_stat_statements} of the monitoring role, MySQL {@code
 *       events_statements_summary_by_user_by_event_name}). An upper bound of the CPU share of one
 *       core: statement time includes I/O and lock waits; the container's CPU time is a reference.
 * </ul>
 *
 * T-SOAK-002b to d are PASS or FAIL only for a run of at least 24 hours on the dedicated machine
 * ({@link SoakOptions#dbmInvalidReason()}); any other run reports them INVALID with the value and
 * its side of the limit, as the agent criteria of {@link SoakVerdicts}.
 */
public final class DbmVerdicts {

  /** docs/21 §3.3: the monitoring statements may take 1 % of the target's time. */
  public static final double TIME_SHARE_LIMIT = 0.01;

  /** The heap slope limit of 18 §11.2, applied to the server's Database Monitoring classes. */
  public static final double MEMORY_SLOPE_LIMIT = 50.0 * 1024;

  /** {@code CONNECTION LIMIT 5} of the PostgreSQL install SQL (PostgresInstallSql). */
  public static final int POSTGRES_SESSION_LIMIT = 5;

  /** {@code MAX_USER_CONNECTIONS 3} of the MySQL install SQL (docs/21 §3.3). */
  public static final int MYSQL_SESSION_LIMIT = 3;

  private static final String REQ = "C-306";

  private DbmVerdicts() {}

  /**
   * One sample of a target.
   *
   * @param seconds seconds since the measured window started
   * @param engine {@code postgres} or {@code mysql}
   * @param sessions sessions of the monitoring account (-1: not read)
   * @param monitorMs cumulative statement time of the monitoring account in ms (-1: not read)
   * @param cpuMicros cumulative CPU time of the target container in microseconds (-1: not read)
   */
  public record TargetSample(
      double seconds, String engine, long sessions, double monitorMs, long cpuMicros) {}

  /**
   * One class histogram of the server.
   *
   * @param seconds seconds since the measured window started
   * @param dbmBytes bytes of {@code io.argos.server.dbm.} instances
   * @param integrationsBytes bytes of {@code io.argos.server.integrations.} instances
   */
  public record ServerSample(double seconds, long dbmBytes, long integrationsBytes) {

    /** Both packages. */
    public long totalBytes() {
      return dbmBytes + integrationsBytes;
    }
  }

  /** What the run learned about one target besides its samples. */
  public static final class TargetFacts {
    final String engine;
    String image = "";
    String entityId;
    boolean collecting;
    long storedRows = -1;
    long workloadStatements;
    String error;

    TargetFacts(String engine) {
      this.engine = engine;
    }
  }

  /** The samples and facts of the run (filled by {@link DbmSoak}). */
  public static final class Results {
    final List<String> engines;
    final Map<String, TargetFacts> facts = new LinkedHashMap<>();
    final List<TargetSample> targets = new ArrayList<>();
    final List<ServerSample> server = new ArrayList<>();

    Results(List<String> engines) {
      this.engines = List.copyOf(engines);
      for (String e : engines) {
        facts.put(e, new TargetFacts(e));
      }
    }

    synchronized void add(TargetSample s) {
      targets.add(s);
    }

    synchronized void add(ServerSample s) {
      server.add(s);
    }

    synchronized List<TargetSample> targets(String engine) {
      return targets.stream().filter(t -> t.engine().equals(engine)).toList();
    }

    synchronized List<ServerSample> server() {
      return List.copyOf(server);
    }
  }

  /** The session limit of the monitoring account of an engine. */
  static int sessionLimit(String engine) {
    return engine.equals("mysql") ? MYSQL_SESSION_LIMIT : POSTGRES_SESSION_LIMIT;
  }

  /**
   * The share of the monitoring statements' time in the wall time between consecutive samples. An
   * interval whose counter went down (statistics reset or evicted) is left out.
   *
   * @param total the time of all intervals over their wall time (NaN without an interval)
   * @param max the largest interval share
   * @param cpu the time of all intervals over the container's CPU time of those intervals (NaN
   *     without CPU readings)
   * @param intervals intervals used
   * @param skipped intervals left out
   */
  record Share(double total, double max, double cpu, int intervals, int skipped) {}

  static Share share(List<TargetSample> samples) {
    double monitor = 0;
    double wall = 0;
    double max = 0;
    double cpuMonitor = 0;
    double cpu = 0;
    int used = 0;
    int skipped = 0;
    TargetSample prev = null;
    for (TargetSample s : samples) {
      if (s.monitorMs() < 0) {
        continue;
      }
      if (prev != null) {
        double dm = s.monitorMs() - prev.monitorMs();
        double dw = (s.seconds() - prev.seconds()) * 1000.0;
        if (dm < 0 || dw <= 0) {
          skipped++;
        } else {
          used++;
          monitor += dm;
          wall += dw;
          max = Math.max(max, dm / dw);
          if (s.cpuMicros() >= 0 && prev.cpuMicros() >= 0 && s.cpuMicros() > prev.cpuMicros()) {
            cpuMonitor += dm;
            cpu += (s.cpuMicros() - prev.cpuMicros()) / 1000.0;
          }
        }
      }
      prev = s;
    }
    return new Share(
        used == 0 ? Double.NaN : monitor / wall,
        max,
        cpu <= 0 ? Double.NaN : cpuMonitor / cpu,
        used,
        skipped);
  }

  /** Every Database Monitoring criterion of the run, in report order. */
  public static List<Criterion> evaluate(Results r, String invalidReason) {
    List<Criterion> c = new ArrayList<>();
    for (String engine : r.engines) {
      TargetFacts t = r.facts.get(engine);
      List<TargetSample> s = r.targets(engine);
      String measured =
          t == null
              ? null
              : "entity "
                  + (t.entityId == null ? "none" : t.entityId)
                  + (t.collecting ? ", collecting" : ", not collecting")
                  + ", "
                  + s.size()
                  + " samples, "
                  + (t.storedRows < 0 ? "stored rows not read" : t.storedRows + " stored rows")
                  + (t.error == null ? "" : ", " + t.error);
      boolean ok =
          t != null
              && t.entityId != null
              && t.collecting
              && t.error == null
              && !s.isEmpty()
              && t.storedRows > 0;
      c.add(
          invariant(
              "T-SOAK-002a",
              engine + ": target registered through the API, collecting and stored",
              "registered, ok, sampled, rows > 0",
              measured,
              ok));
    }
    for (String engine : r.engines) {
      List<Point> sessions = new ArrayList<>();
      for (TargetSample s : r.targets(engine)) {
        if (s.sessions() >= 0) {
          sessions.add(new Point(s.seconds(), s.sessions()));
        }
      }
      int limit = sessionLimit(engine);
      String measured = null;
      boolean ok = false;
      if (sessions.size() >= 3) {
        int third = sessions.size() / 3;
        double first = SeriesMath.max(sessions.subList(0, third));
        double last = SeriesMath.max(sessions.subList(sessions.size() - third, sessions.size()));
        double max = SeriesMath.max(sessions);
        measured =
            String.format(
                Locale.ROOT,
                "max %d (first third max %d, last third max %d) over %d points",
                (long) max,
                (long) first,
                (long) last,
                sessions.size());
        ok = max <= limit && last <= first;
      }
      c.add(
          resource(
              invalidReason,
              "T-SOAK-002b",
              engine + ": monitoring sessions on the target, no leak",
              "<= " + limit + " and the last third's maximum <= the first third's",
              measured,
              ok));
    }
    List<Point> heap = new ArrayList<>();
    for (ServerSample s : r.server()) {
      if (s.dbmBytes() >= 0 && s.integrationsBytes() >= 0) {
        heap.add(new Point(s.seconds(), s.totalBytes()));
      }
    }
    double slope = SeriesMath.slopePerHour(heap);
    c.add(
        resource(
            invalidReason,
            "T-SOAK-002c",
            "server Database Monitoring heap slope (io.argos.server.dbm. and"
                + " io.argos.server.integrations. of the class histogram, linear regression)",
            "<= +50 KB/h",
            heap.size() < 2
                ? null
                : String.format(
                    Locale.ROOT,
                    "%+.1f KB/h over %d points (first %.1f KB, max %.1f KB)",
                    slope / 1024,
                    heap.size(),
                    heap.get(0).value() / 1024,
                    SeriesMath.max(heap) / 1024),
            slope <= MEMORY_SLOPE_LIMIT));
    for (String engine : r.engines) {
      Share share = share(r.targets(engine));
      c.add(
          resource(
              invalidReason,
              "T-SOAK-002d",
              engine
                  + ": monitoring statement time on the target over the wall time (upper bound of"
                  + " the CPU share of one core)",
              "<= 1 %",
              share.intervals() == 0
                  ? null
                  : String.format(
                          Locale.ROOT,
                          "%.3f %% (largest interval %.3f %%, %d intervals",
                          share.total() * 100,
                          share.max() * 100,
                          share.intervals())
                      + (share.skipped() > 0 ? ", " + share.skipped() + " reset" : "")
                      + (Double.isNaN(share.cpu())
                          ? "; container CPU not read)"
                          : String.format(
                              Locale.ROOT,
                              "; %.2f %% of the container's CPU time, reference)",
                              share.cpu() * 100)),
              share.total() <= TIME_SHARE_LIMIT));
    }
    return c;
  }

  /** The report section: facts, series and the method. */
  public static String section(Results r, String invalidReason) {
    StringBuilder b = new StringBuilder();
    b.append("## Database Monitoring targets (docs/21 §9)\n\n");
    if (invalidReason != null) {
      b.append("T-SOAK-002b to d are judged only for 24 hours on the dedicated machine;")
          .append(" this run is INVALID for them: ")
          .append(invalidReason)
          .append(".\n\n");
    }
    b.append("| Engine | Image | Entity | Collecting | Workload statements | Stored rows |\n");
    b.append("|---|---|---|---|---|---|\n");
    for (String engine : r.engines) {
      TargetFacts t = r.facts.get(engine);
      b.append("| ")
          .append(engine)
          .append(" | `")
          .append(t.image)
          .append("` | ")
          .append(t.entityId == null ? "" : t.entityId)
          .append(" | ")
          .append(t.collecting ? "yes" : "no")
          .append(" | ")
          .append(t.workloadStatements)
          .append(" | ")
          .append(t.storedRows)
          .append(" |\n");
    }
    b.append("\n| Series | Points | First | Last | Min | Max |\n|---|---|---|---|---|---|\n");
    for (String engine : r.engines) {
      List<TargetSample> s = r.targets(engine);
      row(b, engine + " monitoring sessions", s.stream().map(TargetSample::sessions).toList());
      row(
          b,
          engine + " monitoring statement time (ms, cumulative)",
          s.stream().map(x -> (long) x.monitorMs()).toList());
      row(
          b,
          engine + " container CPU (ms, cumulative)",
          s.stream().map(x -> x.cpuMicros() < 0 ? -1L : x.cpuMicros() / 1000).toList());
    }
    List<ServerSample> server = r.server();
    row(b, "server io.argos.server.dbm. (bytes)", server.stream().map(x -> x.dbmBytes()).toList());
    row(
        b,
        "server io.argos.server.integrations. (bytes)",
        server.stream().map(x -> x.integrationsBytes()).toList());
    b.append('\n')
        .append("Method: the soak runner registers each target through the API with the install")
        .append(
            " SQL of `GET /api/v1/admin/integrations/install-sql` run as the superuser, default")
        .append(" items, and runs a small JDBC workload of its own (one connection). Every")
        .append(" ten-minute point (scaled) it reads the monitoring account's sessions")
        .append(" (`pg_stat_activity`, `information_schema.PROCESSLIST`), its cumulative statement")
        .append(" time (`pg_stat_statements` total_exec_time + total_plan_time of the role, MySQL")
        .append(" `events_statements_summary_by_user_by_event_name` SUM_TIMER_WAIT) and the")
        .append(" container's cgroup CPU time (`cpu.stat` usage_usec). Every hourly point (scaled)")
        .append(" it takes a class histogram of the server (`jcmd GC.class_histogram`, a full GC).")
        .append("\n\nLimits: statement time includes I/O and lock waits, so the time share is an")
        .append(
            " upper bound of the CPU share of one core (a target with more cores spends less of")
        .append(" its capacity); a statistics reset or eviction drops that interval; the histogram")
        .append(" counts the instances of those packages only (shallow sizes), not the arrays and")
        .append(" maps they hold, so a leak shows as a growing instance count rather than its full")
        .append(" size; the container CPU includes the workload and is a reference only.\n\n");
    return b.toString();
  }

  private static void row(StringBuilder b, String name, List<Long> values) {
    List<Long> v = values.stream().filter(x -> x >= 0).toList();
    if (v.isEmpty()) {
      b.append("| ").append(name).append(" | 0 | | | | |\n");
      return;
    }
    b.append("| ")
        .append(name)
        .append(" | ")
        .append(v.size())
        .append(" | ")
        .append(v.get(0))
        .append(" | ")
        .append(v.get(v.size() - 1))
        .append(" | ")
        .append(v.stream().mapToLong(Long::longValue).min().orElse(0))
        .append(" | ")
        .append(v.stream().mapToLong(Long::longValue).max().orElse(0))
        .append(" |\n");
  }

  private static Criterion invariant(
      String id, String title, String limit, String measured, boolean ok) {
    if (measured == null) {
      return new Criterion(
          id, REQ, title, limit, "not checked", true, Verdict.FAIL, "the check could not run");
    }
    return new Criterion(
        id, REQ, title, limit, measured, true, ok ? Verdict.PASS : Verdict.FAIL, "");
  }

  private static Criterion resource(
      String invalidReason, String id, String title, String limit, String measured, boolean ok) {
    if (measured == null) {
      return new Criterion(
          id, REQ, title, limit, "not measured", false, Verdict.INVALID, "not enough points");
    }
    if (invalidReason != null) {
      return new Criterion(
          id,
          REQ,
          title,
          limit,
          measured,
          false,
          Verdict.INVALID,
          "INVALID run ("
              + invalidReason
              + "); the value is "
              + (ok ? "within" : "over")
              + " the limit");
    }
    return new Criterion(
        id, REQ, title, limit, measured, false, ok ? Verdict.PASS : Verdict.FAIL, "");
  }
}
