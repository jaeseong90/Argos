/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import io.argos.proto.v1.AgentEvent;
import io.argos.proto.v1.AgentEventType;
import io.argos.server.session.InstanceStateStore.EventRow;
import io.argos.server.session.api.AgentEventSink;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;

/**
 * Stores the agent event {@code JDBC_LEAK_SUSPECTED} (11 §4.2, 12 §5.14.1, ADR-0011 C-310) as an
 * {@code events} row of type {@value #TYPE}: a connection borrowed outside a transaction and held
 * past {@code jdbc.leak.held-threshold-ms}. The detail {@code "<pool> held=<seconds>s count=<n>"}
 * becomes the JSON {@code {"pool", "held_s", "count"}}; the pool name (a {@code POOL} dictionary
 * text, untrusted) is cut to {@value #MAX_POOL_CHARS} characters, and a detail of another shape is
 * dropped (no SQL, bind value or stack ever reaches the row, SEC-128).
 *
 * <p>The agent sends at most one event a minute; the server keeps that bound as well (one row per
 * instance and wall-clock minute, the table of the last minutes holds at most {@value #MAX_TRACKED}
 * instances, so a flood of instances cannot grow it).
 */
public final class JdbcLeakEventSink implements AgentEventSink {

  /** The {@code events.type} of the rows (14 §4.10 maps it to {@code custom}). */
  public static final String TYPE = "jdbc_leak_suspected";

  /** Characters of the pool name at most (11 §4.2: the POOL text is at most 128 bytes). */
  public static final int MAX_POOL_CHARS = 128;

  /** Instances in the per-minute table at most. */
  static final int MAX_TRACKED = 10_000;

  private static final Pattern DETAIL =
      Pattern.compile("^(.{1,512}) held=(\\d{1,10})s count=(\\d{1,10})$", Pattern.DOTALL);

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final SessionRegistry registry;
  private final InstanceStateWriter writer;
  private final Clock clock;
  private final Map<Integer, Long> lastMinute = new ConcurrentHashMap<>();

  /**
   * Creates the sink.
   *
   * @param registry the live sessions (application and environment of the instance)
   * @param writer the PostgreSQL writer of {@code events}
   * @param clock the server clock (event time and the per-minute bound)
   */
  public JdbcLeakEventSink(SessionRegistry registry, InstanceStateWriter writer, Clock clock) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.writer = Objects.requireNonNull(writer, "writer");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public void onEvent(int instanceId, AgentEvent event) {
    if (event.getType() != AgentEventType.JDBC_LEAK_SUSPECTED) {
      return;
    }
    Detail detail = parse(event.getDetail());
    if (detail == null) {
      return;
    }
    Optional<AgentSession> session = registry.find(instanceId);
    if (session.isEmpty()) {
      return;
    }
    Instant now = clock.instant();
    if (!allow(instanceId, now.toEpochMilli() / 60_000L)) {
      return;
    }
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("pool", detail.pool());
    row.put("held_s", detail.heldSeconds());
    row.put("count", detail.count());
    AgentSession s = session.get();
    writer.enqueue(
        new EventRow(
            UUID.randomUUID(),
            s.appId(),
            s.app().env(),
            instanceId,
            TYPE,
            "JDBC connection held outside a transaction",
            JSON.writeValueAsString(row),
            now));
  }

  /** Whether the instance may write a row in {@code minute} (one a minute). */
  private boolean allow(int instanceId, long minute) {
    if (lastMinute.size() >= MAX_TRACKED && !lastMinute.containsKey(instanceId)) {
      lastMinute.values().removeIf(m -> m < minute);
      if (lastMinute.size() >= MAX_TRACKED) {
        return false;
      }
    }
    boolean[] allowed = new boolean[1];
    lastMinute.compute(
        instanceId,
        (k, last) -> {
          allowed[0] = last == null || last < minute;
          return allowed[0] ? minute : last;
        });
    return allowed[0];
  }

  /**
   * The parts of a detail {@code "<pool> held=<seconds>s count=<n>"}, null for another shape.
   *
   * @param text the event detail
   * @return the parts, or null
   */
  static Detail parse(String text) {
    if (text == null) {
      return null;
    }
    Matcher m = DETAIL.matcher(text);
    if (!m.matches()) {
      return null;
    }
    String pool = m.group(1).strip();
    if (pool.isEmpty()) {
      return null;
    }
    if (pool.length() > MAX_POOL_CHARS) {
      pool = pool.substring(0, MAX_POOL_CHARS);
    }
    return new Detail(pool, Long.parseLong(m.group(2)), Long.parseLong(m.group(3)));
  }

  /**
   * One parsed detail.
   *
   * @param pool the pool name (at most {@value #MAX_POOL_CHARS} characters)
   * @param heldSeconds the longest hold in seconds
   * @param count the connections held past the threshold
   */
  record Detail(String pool, long heldSeconds, long count) {}
}
