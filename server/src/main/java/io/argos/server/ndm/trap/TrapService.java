/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.config.ArgosProperties;
import io.argos.server.integrations.embedded.IntegrationsConfiguration;
import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.integrations.spi.snmp.NdmSink;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.integrations.spi.snmp.TrapSecurity;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.NdmPrivacy;
import io.argos.server.ndm.snmp4j.notify.EngineBoots;
import io.argos.server.storage.clickhouse.RollupPartitions;
import io.argos.server.storage.postgres.ndm.NdmSettingsRepository;
import io.argos.server.storage.postgres.ndm.NdmTrapOverrideRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * The SNMP trap reception of the server (docs/24 section 8, ADR-0011 C-307): the processor and the
 * ClickHouse writer run from start; the UDP listener runs only while the settings key {@value
 * TrapSettings#KEY} says so (default off) and is opened and closed when an administrator changes it
 * (no restart). Trap credentials are re-read when they change (every 5 seconds the generation is
 * compared), trap definitions every minute.
 */
@Component
public class TrapService implements SmartLifecycle {

  /** Rows of the unmatched source list at most. */
  public static final int MAX_UNMATCHED_ROWS = 100;

  private static final Logger LOG = LoggerFactory.getLogger(TrapService.class);

  /**
   * The listener state for the API.
   *
   * @param settings the stored settings
   * @param listening whether the UDP port is bound
   * @param bind the bind address
   * @param port the configured port (the container port; the Compose overlay publishes it)
   * @param boundPort the bound port, or 0
   * @param error the reason the listener is not running although enabled ({@code bind_failed},
   *     {@code engine_unavailable}), or null
   * @param engineIdHex Argos's SNMP engine ID (configure it as the inform target's engine ID)
   * @param lastHourTotal notifications of the last hour
   * @param lastHourRewritten of those, from the container gateway (source rewritten)
   * @param queueDepth notifications waiting
   * @param storeWaiting rows waiting for ClickHouse
   * @param storeFailing whether the last ClickHouse insert failed
   * @param results the result totals since start
   * @param definitions definitions in effect
   * @param definitionErrors skipped files and definitions
   */
  public record Status(
      TrapSettings settings,
      boolean listening,
      String bind,
      int port,
      int boundPort,
      @Nullable String error,
      String engineIdHex,
      long lastHourTotal,
      long lastHourRewritten,
      int queueDepth,
      int storeWaiting,
      boolean storeFailing,
      Map<TrapResult, Long> results,
      int definitions,
      List<String> definitionErrors) {}

  private final ArgosProperties properties;
  private final NdmSettingsRepository settingsRepository;
  private final TrapSecurity security;
  private final ObjectProvider<TrapReceiver.Factory> factory;
  private final ObjectProvider<EngineBoots> engineBoots;
  private final TrapCounters counters;
  private final TrapDefinitions definitions;
  private final TrapStore store;
  private final TrapProcessor processor;
  private final SourceGate gate = new SourceGate();
  private final Object lock = new Object();
  private volatile TrapSettings settings = TrapSettings.DEFAULT;
  private volatile boolean running;
  private volatile @Nullable String error;
  private @Nullable TrapReceiver receiver; // guarded by lock
  private long credentialGeneration = Long.MIN_VALUE; // guarded by lock
  private @Nullable ScheduledExecutorService timer;

  public TrapService(
      ArgosProperties properties,
      NdmSettingsRepository settingsRepository,
      NdmTrapOverrideRepository overrides,
      TrapSecurity security,
      ObjectProvider<DeviceDirectory> directory,
      SnmpPollTrigger poller,
      ObjectProvider<NdmSink> events,
      NdmPrivacy privacy,
      ObjectProvider<MetricSink> metrics,
      ObjectProvider<TrapReceiver.Factory> factory,
      ObjectProvider<EngineBoots> engineBoots,
      ObjectProvider<MeterRegistry> meters,
      Clock clock) {
    this.properties = properties;
    this.settingsRepository = settingsRepository;
    this.security = security;
    this.factory = factory;
    this.engineBoots = engineBoots;
    MeterRegistry registry = meters.getIfAvailable();
    this.counters = new TrapCounters(registry);
    this.definitions = new TrapDefinitions(Path.of(properties.ndm().trapDir()), overrides);
    this.store = new TrapStore(properties.clickhouse(), counters);
    InetAddress gateway = ContainerGateway.read(ContainerGateway.PROC_NET_ROUTE);
    if (gateway == null) {
      LOG.info("No container default gateway found: traps are not marked as source_rewritten");
    }
    NdmSink sink = events.getIfAvailable(() -> NdmSink.NOOP);
    this.processor =
        new TrapProcessor(
            definitions,
            new TrapMatcher(() -> directory.getIfAvailable(() -> DeviceDirectory.EMPTY), gateway),
            new UnmatchedSources(),
            store,
            counters,
            () -> privacy.modes().trapVarbinds(),
            metrics.getIfAvailable(),
            sink,
            poller,
            clock);
    TrapCounters.queueDepth(registry, processor::queueDepth);
  }

  @Override
  public void start() {
    synchronized (lock) {
      if (running) {
        return;
      }
      running = true;
    }
    definitions.refresh();
    store.start();
    processor.start();
    settings = readSettings();
    if (settings.retentionDays() != TrapSettings.DEFAULT.retentionDays()) {
      applyRetention(settings.retentionDays());
    }
    apply(settings);
    ScheduledExecutorService t =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread th = new Thread(r, "argos-ndm-trap-timer");
              th.setDaemon(true);
              return th;
            });
    var unused = t.scheduleWithFixedDelay(this::checkCredentials, 5, 5, TimeUnit.SECONDS);
    var unusedToo = t.scheduleWithFixedDelay(this::refreshDefinitions, 60, 60, TimeUnit.SECONDS);
    timer = t;
  }

  private void refreshDefinitions() {
    try {
      definitions.refresh();
    } catch (RuntimeException e) {
      LOG.warn("Reading the SNMP trap definitions failed: {}", e.getClass().getSimpleName());
    }
  }

  private TrapSettings readSettings() {
    try {
      return TrapSettings.parse(settingsRepository.get(TrapSettings.KEY).orElse(null));
    } catch (RuntimeException e) {
      LOG.warn("Reading the SNMP trap settings failed: {}", e.getClass().getSimpleName());
      return TrapSettings.DEFAULT;
    }
  }

  /** Opens or closes the listener to match {@code s}. */
  private void apply(TrapSettings s) {
    synchronized (lock) {
      if (!running) {
        return;
      }
      if (!s.enabled()) {
        closeReceiverLocked();
        error = null;
        return;
      }
      if (receiver != null) {
        return;
      }
      TrapReceiver.Factory f = factory.getIfAvailable();
      EngineBoots boots = engineBoots.getIfAvailable();
      if (f == null || boots == null) {
        error = "engine_unavailable";
        return;
      }
      List<SnmpCredential> credentials = List.of();
      try {
        credentialGeneration = security.generation();
        credentials = security.trapCredentials();
        ArgosProperties.Ndm ndm = properties.ndm();
        InetAddress bind = literal(ndm.trapBind());
        if (bind == null) {
          throw new IOException("argos.ndm.trap-bind is not an IP address");
        }
        TrapReceiver.Config config =
            new TrapReceiver.Config(
                bind,
                ndm.trapPort(),
                ndm.receiveBufferBytes(),
                security.localEngineIdHex(),
                boots::boots,
                boots::engineTimeSeconds,
                gate,
                counters,
                processor);
        receiver = f.open(config, credentials);
        error = null;
        LOG.info("Listening for SNMP traps on {} UDP port {}", ndm.trapBind(), receiver.port());
      } catch (IOException | RuntimeException e) {
        error = "bind_failed";
        LOG.warn(
            "The SNMP trap listener could not start on UDP port {}: {}",
            properties.ndm().trapPort(),
            e.getClass().getSimpleName());
      } finally {
        credentials.forEach(SnmpCredential::destroy);
      }
    }
  }

  private void closeReceiverLocked() {
    TrapReceiver r = receiver;
    receiver = null;
    if (r != null) {
      r.close();
      LOG.info("The SNMP trap listener stopped");
    }
  }

  private void checkCredentials() {
    synchronized (lock) {
      TrapReceiver r = receiver;
      if (r == null) {
        return;
      }
      long g = security.generation();
      if (g == credentialGeneration) {
        return;
      }
      List<SnmpCredential> credentials = List.of();
      try {
        credentials = security.trapCredentials();
        r.credentials(credentials);
        credentialGeneration = g;
      } catch (RuntimeException e) {
        LOG.warn("Reloading the SNMP trap credentials failed: {}", e.getClass().getSimpleName());
      } finally {
        credentials.forEach(SnmpCredential::destroy);
      }
    }
  }

  /**
   * Stores new settings and applies them: the listener is opened or closed, a new retention is set
   * on {@code ndm_trap} ({@code MODIFY TTL} without rewriting parts).
   *
   * @return whether the retention could be applied to ClickHouse (true when unchanged)
   */
  public boolean update(TrapSettings next, @Nullable UUID updatedBy) {
    TrapSettings before = settings;
    settingsRepository.put(TrapSettings.KEY, next.json(), updatedBy);
    settings = next;
    boolean retention = true;
    if (before.retentionDays() != next.retentionDays()) {
      retention = applyRetention(next.retentionDays());
    }
    apply(next);
    return retention;
  }

  /** {@code ALTER TABLE ndm_trap MODIFY TTL} with the migration account. */
  boolean applyRetention(int days) {
    ArgosProperties.ClickHouse ch = properties.clickhouse();
    String table = ch.database() + "." + ch.tablePrefix() + "ndm_trap";
    try (RollupPartitions.Session sql = RollupPartitions.open(ch, Duration.ofSeconds(60))) {
      sql.execute(
          "ALTER TABLE "
              + table
              + " MODIFY TTL toDateTime(ts) + INTERVAL "
              + days
              + " DAY SETTINGS materialize_ttl_after_modify = 0");
      return true;
    } catch (RollupPartitions.StatementException | RuntimeException e) {
      LOG.warn(
          "The SNMP trap retention could not be applied to ClickHouse: {}",
          e.getClass().getSimpleName());
      return false;
    }
  }

  /** The stored settings. */
  public TrapSettings settings() {
    return settings;
  }

  /** The listener state. */
  public Status status(Instant now) {
    boolean listening;
    int bound;
    synchronized (lock) {
      listening = receiver != null;
      bound = receiver == null ? 0 : receiver.port();
    }
    long[] hour = processor.lastHour(now);
    String engine;
    try {
      engine = security.localEngineIdHex();
    } catch (RuntimeException e) {
      engine = "";
    }
    return new Status(
        settings,
        listening,
        properties.ndm().trapBind(),
        properties.ndm().trapPort(),
        bound,
        error,
        engine,
        hour[0],
        hour[1],
        processor.queueDepth(),
        store.waiting(),
        store.failing(),
        counters.totals(),
        definitions.catalog().size(),
        definitions.errors());
  }

  /** The bound UDP port, or 0 (tests). */
  public int boundPort() {
    synchronized (lock) {
      return receiver == null ? 0 : receiver.port();
    }
  }

  /** The trap definitions and overrides. */
  public TrapDefinitions definitions() {
    return definitions;
  }

  /** The top unmatched sources. */
  public List<UnmatchedSources.Source> unmatchedSources(int limit) {
    return processor.unmatched().top(Math.min(limit, MAX_UNMATCHED_ROWS));
  }

  /** The result counters. */
  public TrapCounters counters() {
    return counters;
  }

  /** The ClickHouse writer (emergency retention pause, tests). */
  public TrapStore store() {
    return store;
  }

  /** The processor (tests). */
  public TrapProcessor processor() {
    return processor;
  }

  @Override
  public void stop() {
    ScheduledExecutorService t;
    synchronized (lock) {
      if (!running) {
        return;
      }
      closeReceiverLocked();
      running = false;
      t = timer;
      timer = null;
    }
    if (t != null) {
      t.shutdownNow();
    }
    processor.close();
    store.close();
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  @Override
  public int getPhase() {
    return IntegrationsConfiguration.PHASE;
  }

  /** Parses an IP literal (no name resolution); null when it is not one. */
  static @Nullable InetAddress literal(String text) {
    if (!text.matches("[0-9a-fA-F:.]+")) {
      return null;
    }
    try {
      return InetAddress.getByName(text);
    } catch (UnknownHostException e) {
      return null;
    }
  }
}
