/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.DeviceDirectory.DeviceRef;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.NdmSink;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.NdmPrivacy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns accepted notifications into rows (docs/24 sections 8.4 to 8.6): definition and override,
 * device match, masking of varbind values (before storage), the 60 second repeat summary, the
 * {@code snmp_trap_count{trap,severity}} counter of the device entity, and the links to the poller
 * (coldStart/warmStart: a reboot event and an inventory read; entConfigChange: an inventory read;
 * linkDown/linkUp: an interface state read). One thread ({@value #THREAD}) owns the queue of {@link
 * TrapLimits#QUEUE} notifications ({@link TrapLimits#QUEUE_BYTES} bytes); the listener never waits.
 */
public final class TrapProcessor implements TrapReceiver.Handler, AutoCloseable {

  /** The processor thread. */
  public static final String THREAD = "argos-ndm-trap";

  /** {@code sysUpTime.0}. */
  public static final Oid SYS_UPTIME = Oid.parse("1.3.6.1.2.1.1.3.0");

  /** {@code coldStart}. */
  public static final Oid COLD_START = Oid.parse("1.3.6.1.6.3.1.1.5.1");

  /** {@code warmStart}. */
  public static final Oid WARM_START = Oid.parse("1.3.6.1.6.3.1.1.5.2");

  /** {@code linkDown}. */
  public static final Oid LINK_DOWN = Oid.parse("1.3.6.1.6.3.1.1.5.3");

  /** {@code linkUp}. */
  public static final Oid LINK_UP = Oid.parse("1.3.6.1.6.3.1.1.5.4");

  /** {@code entConfigChange} (ENTITY-MIB). */
  public static final Oid ENT_CONFIG_CHANGE = Oid.parse("1.3.6.1.2.1.47.2.0.1");

  /** The metric of docs/24 section 8.6. */
  public static final String METRIC = "snmp_trap_count";

  /** The {@code trap} label value past the per-device cap. */
  public static final String OTHER = "other";

  /** How often the counter points are written. */
  static final Duration METRIC_FLUSH = Duration.ofSeconds(10);

  private static final Logger LOG = LoggerFactory.getLogger(TrapProcessor.class);

  private final TrapDefinitions definitions;
  private final TrapMatcher matcher;
  private final UnmatchedSources unmatched;
  private final TrapSink store;
  private final TrapCounters counters;
  private final Supplier<NdmPrivacy.Mode> privacy;
  private final @Nullable MetricSink metrics;
  private final NdmSink events;
  private final SnmpPollTrigger poller;
  private final Clock clock;
  private final TrapDeduplicator dedup = new TrapDeduplicator();
  private final ArrayBlockingQueue<ReceivedTrap> queue = new ArrayBlockingQueue<>(TrapLimits.QUEUE);
  private final AtomicLong queuedBytes = new AtomicLong();
  private final Map<Long, Set<String>> trapLabels = new HashMap<>();
  private final Map<MetricKey, Long> pending = new LinkedHashMap<>();
  private final AtomicLongArray minuteTotal = new AtomicLongArray(60);
  private final AtomicLongArray minuteRewritten = new AtomicLongArray(60);
  private final AtomicLongArray minuteStamp = new AtomicLongArray(60);
  private Instant lastMetricFlush;
  private volatile boolean running;
  private @Nullable Thread thread;

  private record MetricKey(long entityId, String trap, String severity) {}

  /** The processor; call {@link #start()}. */
  public TrapProcessor(
      TrapDefinitions definitions,
      TrapMatcher matcher,
      UnmatchedSources unmatched,
      TrapSink store,
      TrapCounters counters,
      Supplier<NdmPrivacy.Mode> privacy,
      @Nullable MetricSink metrics,
      NdmSink events,
      SnmpPollTrigger poller,
      Clock clock) {
    this.definitions = definitions;
    this.matcher = matcher;
    this.unmatched = unmatched;
    this.store = store;
    this.counters = counters;
    this.privacy = privacy;
    this.metrics = metrics;
    this.events = events;
    this.poller = poller;
    this.clock = clock;
    this.lastMetricFlush = clock.instant();
  }

  @Override
  public boolean accept(ReceivedTrap trap) {
    long size = size(trap);
    if (queuedBytes.get() + size > TrapLimits.QUEUE_BYTES || !queue.offer(trap)) {
      return false;
    }
    queuedBytes.addAndGet(size);
    return true;
  }

  /** Notifications waiting. */
  public int queueDepth() {
    return queue.size();
  }

  /** Starts the processor thread. */
  public synchronized void start() {
    if (running) {
      return;
    }
    running = true;
    Thread t = new Thread(this::loop, THREAD);
    t.setDaemon(true);
    thread = t;
    t.start();
  }

  private void loop() {
    while (running) {
      try {
        ReceivedTrap t = queue.poll(200, TimeUnit.MILLISECONDS);
        if (t != null) {
          queuedBytes.addAndGet(-size(t));
          process(t);
        }
        tick(clock.instant());
      } catch (InterruptedException e) {
        if (!running) {
          return;
        }
      } catch (RuntimeException e) {
        LOG.warn("Processing an SNMP notification failed: {}", e.getClass().getName());
      }
    }
  }

  /** Closes ended repeat windows and writes the counter points (tests call it directly). */
  public void tick(Instant now) {
    for (TrapRecord r : dedup.expire(now)) {
      store.add(r);
    }
    if (!now.isBefore(lastMetricFlush.plus(METRIC_FLUSH))) {
      flushMetrics(now);
      lastMetricFlush = now;
    }
  }

  /** Processes one notification on the calling thread (the processor thread, or tests). */
  public void process(ReceivedTrap trap) {
    TrapDefinitions.Resolved resolved = definitions.resolve(trap.trapOid());
    TrapMatcher.Match match = matcher.match(trap);
    countSource(trap.received(), match.sourceRewritten());
    if (resolved.ignored()) {
      return;
    }
    TrapDefinition def = resolved.definition();
    DeviceRef device = match.device();
    if (device == null) {
      unmatched.add(
          trap.source(), trap.received(), trap.trapOid().toString(), match.sourceRewritten());
    }
    List<String> flags = new ArrayList<>();
    if (match.sourceRewritten()) {
      flags.add(TrapRecord.SOURCE_REWRITTEN);
    }
    if (trap.truncated()) {
      flags.add(TrapRecord.TRUNCATED);
    }
    if (trap.authNoPriv()) {
      flags.add(TrapRecord.AUTH_NO_PRIV);
    }
    if (trap.inform()) {
      flags.add(TrapRecord.INFORM);
    }
    NdmPrivacy.Mode mode = privacy.get();
    List<TrapRecord.StoredVarbind> stored = new ArrayList<>(trap.varbinds().size());
    for (VarBind vb : trap.varbinds()) {
      stored.add(stored(def, vb, mode));
    }
    long entity = device == null ? 0 : device.entityId();
    TrapRecord record =
        new TrapRecord(
            TrapIds.next(trap.received()),
            trap.received(),
            entity,
            device == null ? "" : device.namespace(),
            trap.source(),
            trap.version(),
            trap.credentialId(),
            trap.trapOid().toString(),
            def == null ? "" : def.name(),
            def == null ? "" : def.mib(),
            resolved.severity(),
            trap.v1(),
            trap.engineIdHex() == null ? "" : trap.engineIdHex(),
            match.method(),
            flags,
            1,
            trap.uptimeTicks(),
            stored);
    TrapDeduplicator.Key key =
        new TrapDeduplicator.Key(
            entity,
            device == null ? trap.source().getHostAddress() : "",
            record.trapOid(),
            varbindHash(trap.varbinds()));
    List<TrapRecord> closed = new ArrayList<>();
    boolean first = dedup.offer(key, record, trap.received(), closed);
    for (TrapRecord r : closed) {
      store.add(r);
    }
    if (device != null) {
      count(device.entityId(), def == null ? record.trapOid() : def.name(), resolved.severity());
    }
    if (!first) {
      counters.count(TrapResult.DEDUPLICATED);
      return;
    }
    store.add(record);
    if (device != null) {
      link(device, trap);
    }
  }

  private void link(DeviceRef device, ReceivedTrap trap) {
    Oid oid = trap.trapOid();
    try {
      if (oid.equals(COLD_START) || oid.equals(WARM_START)) {
        events.event(
            new NdmEvent(
                trap.received(),
                device.entityId(),
                0,
                NdmEvent.Type.REBOOT,
                null,
                null,
                oid.equals(COLD_START) ? "coldStart trap" : "warmStart trap"));
        poller.requestInventory(device.deviceId(), SnmpPollTrigger.Cause.REBOOT_TRAP);
      } else if (oid.equals(ENT_CONFIG_CHANGE)) {
        poller.requestInventory(device.deviceId(), SnmpPollTrigger.Cause.CONFIG_CHANGE_TRAP);
      } else if (oid.equals(LINK_DOWN) || oid.equals(LINK_UP)) {
        poller.requestInterfaceState(device.deviceId());
      }
    } catch (RuntimeException e) {
      LOG.debug("A trap link to the poller failed: {}", e.getClass().getName());
    }
  }

  private static TrapRecord.StoredVarbind stored(
      @Nullable TrapDefinition def, VarBind vb, NdmPrivacy.Mode mode) {
    String name = TrapCatalog.varbindName(def, vb.oid());
    TrapDefinition.VarbindDefinition vd = def == null ? null : def.varbind(vb.oid());
    SnmpValue v = vb.value();
    String value;
    if (vd != null && vd.sensitive()) {
      value = "****";
    } else {
      value = text(v);
      if (v.type() == SnmpValue.Type.OCTET_STRING && v.text() != null) {
        String masked = NdmPrivacy.apply(mode, value);
        value = masked == null ? "" : masked;
      }
    }
    return new TrapRecord.StoredVarbind(
        vb.oid().toString(), name == null ? "" : name, v.type().key(), value);
  }

  /** The stored text of a value: text, number, dotted OID or IPv4, else lower-case hex. */
  static String text(SnmpValue v) {
    if (v.isException() || v.type() == SnmpValue.Type.NULL) {
      return "";
    }
    if (v.type() == SnmpValue.Type.OPAQUE) {
      return v.hex();
    }
    String t = v.text();
    return t != null ? t : v.hex();
  }

  /**
   * The hash of the varbinds that identify a repeat (docs/24 section 8.6): OID, type and value of
   * every varbind except sysUpTime.0 and values that change by themselves (TimeTicks, Counter32,
   * Counter64).
   */
  public static long varbindHash(List<VarBind> varbinds) {
    MessageDigest md;
    try {
      md = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
    for (VarBind vb : varbinds) {
      SnmpValue.Type t = vb.value().type();
      if (vb.oid().equals(SYS_UPTIME)
          || t == SnmpValue.Type.TIMETICKS
          || t == SnmpValue.Type.COUNTER32
          || t == SnmpValue.Type.COUNTER64) {
        continue;
      }
      md.update(vb.oid().toString().getBytes(StandardCharsets.US_ASCII));
      md.update((byte) 0);
      md.update(t.key().getBytes(StandardCharsets.US_ASCII));
      md.update((byte) 0);
      md.update(text(vb.value()).getBytes(StandardCharsets.UTF_8));
      md.update((byte) 0);
    }
    byte[] d = md.digest();
    long h = 0;
    for (int i = 0; i < 8; i++) {
      h = (h << 8) | (d[i] & 0xFFL);
    }
    return h;
  }

  private void count(long entityId, String trap, TrapSeverity severity) {
    Set<String> labels = trapLabels.computeIfAbsent(entityId, k -> new HashSet<>());
    String label = trap;
    if (!labels.contains(trap)) {
      if (labels.size() >= TrapLimits.TRAP_LABELS_PER_DEVICE) {
        label = OTHER;
      } else {
        labels.add(trap);
      }
    }
    pending.merge(new MetricKey(entityId, label, severity.key()), 1L, Long::sum);
  }

  private void flushMetrics(Instant now) {
    if (pending.isEmpty()) {
      return;
    }
    List<MetricPoint> points = new ArrayList<>(pending.size());
    for (Map.Entry<MetricKey, Long> e : pending.entrySet()) {
      points.add(
          new MetricPoint(
              e.getKey().entityId(),
              METRIC,
              Map.of("trap", e.getKey().trap(), "severity", e.getKey().severity()),
              MetricKind.COUNTER,
              "1",
              now,
              e.getValue()));
    }
    pending.clear();
    if (metrics != null) {
      try {
        metrics.write(points);
      } catch (RuntimeException ex) {
        LOG.debug("Writing snmp_trap_count failed: {}", ex.getClass().getName());
      }
    }
  }

  /** Forgets a device's trap labels (the device was removed). */
  public void forgetDevice(long entityId) {
    trapLabels.remove(entityId);
  }

  private void countSource(Instant at, boolean rewritten) {
    long minute = at.getEpochSecond() / 60;
    int i = (int) (minute % 60);
    if (minuteStamp.get(i) != minute) {
      minuteStamp.set(i, minute);
      minuteTotal.set(i, 0);
      minuteRewritten.set(i, 0);
    }
    minuteTotal.incrementAndGet(i);
    if (rewritten) {
      minuteRewritten.incrementAndGet(i);
    }
  }

  /**
   * Notifications of the last hour and how many came from the container gateway (docs/24 section
   * 8.4: the settings tab warns when the share is high).
   *
   * @return {total, rewritten}
   */
  public long[] lastHour(Instant now) {
    long minute = now.getEpochSecond() / 60;
    long total = 0;
    long rewritten = 0;
    for (int i = 0; i < 60; i++) {
      long stamp = minuteStamp.get(i);
      if (stamp > minute - 60 && stamp <= minute) {
        total += minuteTotal.get(i);
        rewritten += minuteRewritten.get(i);
      }
    }
    return new long[] {total, rewritten};
  }

  /** The unmatched sources. */
  public UnmatchedSources unmatched() {
    return unmatched;
  }

  /** Rough bytes of a queued notification. */
  static long size(ReceivedTrap t) {
    long n = 256;
    for (VarBind vb : t.varbinds()) {
      n += 64 + vb.value().length();
    }
    return n;
  }

  /** Stops: queued notifications are processed, open repeat windows are stored. */
  @Override
  public void close() {
    Thread t;
    synchronized (this) {
      running = false;
      t = thread;
      thread = null;
    }
    if (t != null) {
      t.interrupt();
      try {
        t.join(5_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    ReceivedTrap left;
    while ((left = queue.poll()) != null) {
      queuedBytes.addAndGet(-size(left));
      try {
        process(left);
      } catch (RuntimeException e) {
        LOG.debug("Processing an SNMP notification failed: {}", e.getClass().getName());
      }
    }
    for (TrapRecord r : dedup.closeAll()) {
      store.add(r);
    }
    flushMetrics(clock.instant());
  }
}
