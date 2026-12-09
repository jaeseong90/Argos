/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.collectors.CostBudget;
import io.argos.server.integrations.collectors.CounterDeltas;
import io.argos.server.integrations.collectors.TargetStates;
import io.argos.server.integrations.collectors.TokenBucket;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.integrations.spi.TargetInfo;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What the PostgreSQL items of one runner share: per target, the {@link PostgresProbe} (read by the
 * first item's check after a connection or each hour, reused by the others for {@link #PROBE_TTL}),
 * the target's {@link CostBudget}, counter baselines, the EXPLAIN rate limit and the short list of
 * normalized statement texts the plans item explains on 16+ ({@link PostgresTargetState}).
 */
public final class PostgresShared {

  /** How long a probe is reused (the checks of one cycle run within it). */
  public static final Duration PROBE_TTL = Duration.ofSeconds(5);

  private final TargetStates<PostgresTargetState> states;
  private final Clock clock;

  /** Shared state on the system clock. */
  public PostgresShared() {
    this(Clock.systemUTC());
  }

  /** Shared state on a clock (tests). */
  public PostgresShared(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.states = new TargetStates<>(() -> new PostgresTargetState(clock.instant()), 256);
  }

  /** The state of a target. */
  public PostgresTargetState state(TargetInfo target) {
    return states.get(target.id(), clock.instant());
  }

  /** The probe of a target, read now when it is older than {@link #PROBE_TTL} or {@code fresh}. */
  public PostgresProbe probe(SqlSession sql, TargetInfo target, boolean fresh) throws SQLException {
    PostgresTargetState st = state(target);
    Instant now = clock.instant();
    PostgresProbe p = st.probe;
    if (fresh || p == null || p.at().plus(PROBE_TTL).isBefore(now)) {
      p = PostgresProbe.read(sql, now);
      PostgresProbe old = st.probe;
      if (old != null && old.versionNum() != p.versionNum()) {
        // Another server answers (upgrade, failover to a different version): new baselines.
        st.resetBaselines();
      }
      st.probe = p;
    }
    return p;
  }

  // CREATE/ALTER ROLE|USER ... [ENCRYPTED] PASSWORD '<literal>' (pg_stat_statements keeps utility
  // statements as written) and password=<value> of connection strings (dblink, subscriptions).
  private static final Pattern PASSWORD_LITERAL =
      Pattern.compile("(?i)(\\bpassword\\s+)E?'(?:[^'\\\\]|\\\\.|'')*'");

  private static final Pattern PASSWORD_ASSIGNMENT =
      Pattern.compile("(?i)(\\b(?:password|passwd|pwd)\\s*=\\s*)[^\\s'\"?$][^\\s'\"]*");

  /**
   * A statement text with password literals replaced by {@code ****} before it leaves the collector
   * (the core masks every literal again before it keeps a text; this keeps passwords out of memory
   * and of any later path). Placeholders ({@code $1}, {@code ?}) stay as they are.
   */
  public static @Nullable String redact(@Nullable String text) {
    if (text == null || text.isEmpty()) {
      return text;
    }
    String lower = text.toLowerCase(java.util.Locale.ROOT);
    if (!lower.contains("password") && !lower.contains("passwd") && !lower.contains("pwd")) {
      return text;
    }
    String out = PASSWORD_LITERAL.matcher(text).replaceAll("$1'****'");
    return PASSWORD_ASSIGNMENT.matcher(out).replaceAll("$1****");
  }

  /** The per-target state of the PostgreSQL items. */
  public static final class PostgresTargetState {
    volatile @Nullable PostgresProbe probe;
    final CostBudget budget = new CostBudget();
    volatile CounterDeltas counters = new CounterDeltas(4_000);
    final TokenBucket explains;
    final StatementTexts texts = new StatementTexts(64, 8_192);
    long lastDealloc = -1;
    int evictingPolls;
    @Nullable Instant statsResetAt;
    @Nullable Instant sizesAt;
    @Nullable Instant tablesAt;
    @Nullable Instant walDirAt;
    final Map<String, String> databaseResets = new HashMap<>();

    PostgresTargetState(Instant now) {
      this.explains = new TokenBucket(1.0, 5, now);
    }

    /** The cost budget of the target. */
    public CostBudget budget() {
      return budget;
    }

    synchronized void resetBaselines() {
      counters = new CounterDeltas(4_000);
      lastDealloc = -1;
      evictingPolls = 0;
      statsResetAt = null;
      databaseResets.clear();
      texts.clear();
    }
  }

  /**
   * The normalized texts of recent statements of the connection's database (PostgreSQL 16+: {@code
   * EXPLAIN (GENERIC_PLAN)} plans them as they are). Normalized texts carry {@code $n} for their
   * constants; held only in memory, at most {@code max} of at most {@code maxLength} characters,
   * least recently added first out.
   */
  static final class StatementTexts {
    private static final String TOO_LONG = "<too long>";
    private final int max;
    private final int maxLength;
    private final LinkedHashMap<String, String> texts = new LinkedHashMap<>();

    StatementTexts(int max, int maxLength) {
      this.max = max;
      this.maxLength = maxLength;
    }

    /** Keeps a text (one longer than the limit is remembered as seen, not kept). */
    synchronized void put(String sourceId, String text) {
      texts.remove(sourceId);
      texts.put(sourceId, text.length() > maxLength ? TOO_LONG : text);
      while (texts.size() > max) {
        String eldest = texts.keySet().iterator().next();
        texts.remove(eldest);
      }
    }

    /** The newest first. */
    synchronized List<Map.Entry<String, String>> newestFirst() {
      List<Map.Entry<String, String>> out = new ArrayList<>(texts.entrySet().size());
      for (Map.Entry<String, String> e : texts.entrySet()) {
        if (!TOO_LONG.equals(e.getValue())) {
          out.add(Map.entry(e.getKey(), e.getValue()));
        }
      }
      java.util.Collections.reverse(out);
      return out;
    }

    /** Makes a kept text the newest. */
    synchronized void touch(String sourceId) {
      String t = texts.remove(sourceId);
      if (t != null) {
        texts.put(sourceId, t);
      }
    }

    /** Whether the text of a row was seen (kept or too long). */
    synchronized boolean contains(String sourceId) {
      return texts.containsKey(sourceId);
    }

    synchronized void clear() {
      texts.clear();
    }

    synchronized int size() {
      return texts.size();
    }
  }
}
