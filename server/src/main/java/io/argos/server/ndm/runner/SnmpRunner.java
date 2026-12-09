/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.runner;

import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.runner.Backoff;
import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.snmp.DeviceInfo;
import io.argos.server.integrations.spi.snmp.NdmEvent;
import io.argos.server.integrations.spi.snmp.NdmSink;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.integrations.spi.snmp.SnmpPollTrigger;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.credentials.CredentialService;
import io.argos.server.ndm.credentials.StoredCredential;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.device.NdmDirectory;
import io.argos.server.ndm.items.InventoryItem;
import io.argos.server.ndm.items.PingItem;
import io.argos.server.ndm.items.ReachabilityItem;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.ndm.poll.SnmpTransport;
import io.argos.server.ndm.profile.ProfileCatalog;
import io.argos.server.ndm.profile.ResolvedProfile;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The SNMP runner (docs/24 sections 2.3, 5): polls every enabled device with its items on platform
 * worker threads, one device at a time per worker (so at most one outstanding PDU per device),
 * spreads devices over their interval (phase from the device id), stores points on the interval
 * grid, keeps a budget per run (half the interval, at most 30 seconds), stops every item but
 * reachability while a device is unresponsive and runs the inventory first after a recovery, backs
 * off failing items (5 s to 5 min with jitter), reloads the devices every 60 seconds and writes
 * {@code argos_integration_status{item}} on the device entity.
 */
public final class SnmpRunner implements SnmpPollTrigger, AutoCloseable {

  /** The status gauge. */
  public static final String STATUS_METRIC = "argos_integration_status";

  /** Reload interval. */
  public static final int RELOAD_SECONDS = 60;

  /** The longest budget of a run. */
  static final Duration MAX_BUDGET = Duration.ofSeconds(30);

  /** The hint of a run that ran out of time (docs/24 section 5.4). */
  static final String BUDGET_HINT =
      "The device did not answer every request within the run's budget; increase the interval.";

  /** The reason of a table cut at the varbind cap (a cut by the budget is reported as budget). */
  static final String VARBIND_CAP = "poll_varbind_cap";

  /** The earliest repeat of a trap-triggered state poll per device. */
  static final Duration STATE_TRIGGER_MIN = Duration.ofSeconds(10);

  private static final Logger LOG = LoggerFactory.getLogger(SnmpRunner.class);

  private final NdmDeviceRepository devices;
  private final CredentialService credentials;
  private final SnmpTransport transport;
  private final List<SnmpItem> items;
  private final Supplier<ProfileCatalog> catalog;
  private final @Nullable MetricSink metrics;
  private final NdmSink ndm;
  private final NdmEntities entities;
  private final NdmDirectory directory;
  private final Clock clock;
  private final int workerCount;
  private final boolean allowLoopback;
  private final RandomGenerator random;

  private final Map<UUID, Slot> slots = new ConcurrentHashMap<>();
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicInteger busy = new AtomicInteger();
  private volatile List<StoredCredential> credentialList = List.of();
  private volatile long credentialGeneration = -1;
  private volatile Instant nextReload = Instant.MIN;
  private @Nullable ThreadPoolExecutor pool;
  private @Nullable ScheduledExecutorService timer;
  private java.util.concurrent.Executor workers = Runnable::run;
  private volatile Listener listener = Listener.NONE;

  /** Receives what the self-metrics count (docs/24 section 6.8). */
  public interface Listener {
    /** No listener. */
    Listener NONE = (item, millis, reason) -> {};

    /**
     * One item run ended.
     *
     * @param item the item id
     * @param millis its duration
     * @param reason its reason code, or null
     */
    void itemRun(String item, long millis, @Nullable String reason);
  }

  /** The self-metrics listener. */
  public Listener listener() {
    return listener;
  }

  /** Sets the self-metrics listener. */
  public void listener(Listener l) {
    this.listener = Objects.requireNonNull(l, "listener");
  }

  /**
   * A runner.
   *
   * @param items the items (reachability and inventory among them)
   * @param workerCount worker threads (1 to 128)
   * @param allowLoopback the development-build key {@code argos.testing.ndm-allow-loopback}
   */
  public SnmpRunner(
      NdmDeviceRepository devices,
      CredentialService credentials,
      SnmpTransport transport,
      List<SnmpItem> items,
      Supplier<ProfileCatalog> catalog,
      @Nullable MetricSink metrics,
      NdmSink ndm,
      NdmEntities entities,
      NdmDirectory directory,
      Clock clock,
      int workerCount,
      boolean allowLoopback,
      RandomGenerator random) {
    this.devices = devices;
    this.credentials = credentials;
    this.transport = transport;
    List<SnmpItem> sorted = new ArrayList<>(items);
    // Reachability first, inventory second: their results decide whether the others run.
    sorted.sort(Comparator.comparingInt(SnmpRunner::rank));
    this.items = List.copyOf(sorted);
    this.catalog = catalog;
    this.metrics = metrics;
    this.ndm = ndm;
    this.entities = entities;
    this.directory = directory;
    this.clock = clock;
    this.workerCount = Math.max(1, Math.min(128, workerCount));
    this.allowLoopback = allowLoopback;
    this.random = random;
  }

  private static int rank(SnmpItem i) {
    return switch (i.id()) {
      case ReachabilityItem.ID -> 0;
      case InventoryItem.ID -> 1;
      case PingItem.ID -> 2;
      default -> 3;
    };
  }

  /** The items. */
  public List<SnmpItem> items() {
    return items;
  }

  /** Starts the timer and the workers. */
  public synchronized void start() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    ThreadPoolExecutor p =
        new ThreadPoolExecutor(
            workerCount,
            workerCount,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            r -> {
              Thread t = new Thread(r, "argos-ndm-poll");
              t.setDaemon(true);
              return t;
            });
    pool = p;
    workers = p;
    ScheduledExecutorService t =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread th = new Thread(r, "argos-ndm-timer");
              th.setDaemon(true);
              return th;
            });
    timer = t;
    var unused = t.scheduleWithFixedDelay(this::safeTick, 1, 1, TimeUnit.SECONDS);
    LOG.info("Network device runner started ({} workers)", workerCount);
  }

  /** Runs with a caller's executor and without the timer (tests call {@link #tick}). */
  synchronized void startManual(java.util.concurrent.Executor executor) {
    workers = executor;
    running.set(true);
  }

  @Override
  public synchronized void close() {
    running.set(false);
    ScheduledExecutorService t = timer;
    if (t != null) {
      t.shutdownNow();
    }
    ExecutorService w = pool;
    if (w != null) {
      w.shutdown();
      try {
        if (!w.awaitTermination(5, TimeUnit.SECONDS)) {
          w.shutdownNow();
        }
      } catch (InterruptedException e) {
        w.shutdownNow();
        Thread.currentThread().interrupt();
      }
    }
  }

  /** Worker threads of the pool, {@code argos.ndm.workers} clamped to 1 to 128. */
  int workerCount() {
    return workerCount;
  }

  /** Busy workers now ({@code argos_ndm_workers_busy}). */
  public int busyWorkers() {
    return busy.get();
  }

  /** Devices per state ({@code argos_ndm_devices{state}}). */
  public Map<String, Integer> devicesByState() {
    Map<String, Integer> out = new LinkedHashMap<>();
    for (String s : List.of("unknown", "up", "unresponsive", "down", "disabled")) {
      out.put(s, 0);
    }
    for (Slot s : slots.values()) {
      String key = s.device.enabled() ? s.stateKey() : "disabled";
      out.merge(key, 1, Integer::sum);
    }
    return out;
  }

  /** The item health of a device. */
  public List<ItemHealth> health(UUID deviceId) {
    Slot s = slots.get(deviceId);
    return s == null ? List.of() : s.health();
  }

  /**
   * The state key of a device ({@code unknown}, {@code up}, {@code unresponsive}, {@code down}).
   */
  public Optional<String> state(UUID deviceId) {
    Slot s = slots.get(deviceId);
    return s == null ? Optional.empty() : Optional.of(s.stateKey());
  }

  /** The runner's memory of a device (read only for the API), or null. */
  public @Nullable DeviceState memory(UUID deviceId) {
    Slot s = slots.get(deviceId);
    return s == null ? null : s.state;
  }

  /** The worst item status of a device. */
  public Optional<ItemStatus> worst(UUID deviceId) {
    Slot s = slots.get(deviceId);
    if (s == null) {
      return Optional.empty();
    }
    ItemStatus w = ItemStatus.OK;
    for (ItemHealth h : s.health()) {
      if (h.enabled()) {
        w = w.worse(h.status());
      }
    }
    return Optional.of(w);
  }

  /**
   * The polling lag: how late the most overdue run is (seconds, {@code
   * argos_ndm_poll_lag_seconds}).
   */
  public double lagSeconds() {
    Instant now = clock.instant();
    double worst = 0;
    for (Slot s : slots.values()) {
      if (!s.device.enabled() || s.busy.get()) {
        continue;
      }
      for (Instant due : s.next.values()) {
        double late = Duration.between(due, now).toMillis() / 1000.0;
        worst = Math.max(worst, late);
      }
    }
    return worst;
  }

  /** Reads the devices now (the administration changed one). */
  public void refresh(@Nullable UUID changed) {
    reload();
    if (changed != null) {
      Slot s = slots.get(changed);
      if (s != null) {
        s.next.replaceAll((k, v) -> clock.instant());
        s.failures.clear();
      }
    }
  }

  @Override
  public void requestInventory(UUID deviceId, Cause cause) {
    Slot s = slots.get(deviceId);
    if (s != null) {
      s.inventoryRequested = true;
    }
  }

  @Override
  public void requestInterfaceState(UUID deviceId) {
    Slot s = slots.get(deviceId);
    if (s == null) {
      return;
    }
    Instant now = clock.instant();
    synchronized (s) {
      if (s.stateTriggerAt != null && now.isBefore(s.stateTriggerAt.plus(STATE_TRIGGER_MIN))) {
        return;
      }
      s.stateTriggerAt = now;
      s.next.put("snmp_if_state", now);
    }
  }

  private void safeTick() {
    try {
      tick();
    } catch (RuntimeException e) {
      LOG.warn("Network device runner tick failed: {}", e.getClass().getSimpleName());
    }
  }

  /** One scheduling pass. */
  void tick() {
    if (!running.get()) {
      return;
    }
    Instant now = clock.instant();
    // A credential created, changed (a narrower scope) or deleted on this server applies at the
    // next tick, not at the next periodic reload: nothing is sent outside the new scope or with a
    // deleted secret (SEC-120 (2)).
    if (!now.isBefore(nextReload) || credentials.generation() != credentialGeneration) {
      reload();
    }
    for (Slot s : slots.values()) {
      if (!s.device.enabled() || !s.due(now)) {
        continue;
      }
      if (!s.busy.compareAndSet(false, true)) {
        continue;
      }
      try {
        workers.execute(() -> runDevice(s));
      } catch (RejectedExecutionException e) {
        s.busy.set(false);
      }
    }
  }

  /** Reads the devices and credentials. */
  public synchronized void reload() {
    List<NdmDevice> all;
    // Read before the list: a change during the read triggers another reload. A failed read
    // retries in 10 seconds (not at every tick).
    credentialGeneration = credentials.generation();
    try {
      all = devices.list();
      credentialList = credentials.all();
    } catch (RuntimeException e) {
      LOG.warn("Reading the network devices failed: {}", e.getClass().getSimpleName());
      nextReload = clock.instant().plusSeconds(10);
      return;
    }
    nextReload = clock.instant().plusSeconds(RELOAD_SECONDS);
    Set<UUID> seen = new HashSet<>();
    ProfileCatalog cat = catalog.get();
    for (NdmDevice d : all) {
      seen.add(d.id());
      Slot s = slots.get(d.id());
      if (s == null) {
        s = new Slot(d, cat);
        slots.put(d.id(), s);
        try {
          entities.device(d, null);
        } catch (RuntimeException e) {
          LOG.warn("Registering a network device entity failed: {}", e.getClass().getSimpleName());
        }
      } else if (!s.device.updatedAt().equals(d.updatedAt()) || s.device.enabled() != d.enabled()) {
        boolean target =
            !s.device.address().equals(d.address())
                || s.device.port() != d.port()
                || !Objects.equals(s.device.credentialId(), d.credentialId());
        boolean pin = !Objects.equals(s.device.profilePin(), d.profilePin());
        s.device = d;
        s.schedule(clock.instant());
        if (target) {
          transport.forget(d.id());
          s.credential = null;
        }
        if (pin || target) {
          s.inventoryRequested = true;
        }
      } else {
        s.device = d;
      }
    }
    for (UUID id : new ArrayList<>(slots.keySet())) {
      if (!seen.contains(id)) {
        slots.remove(id);
        transport.forget(id);
      }
    }
    directory.refresh();
  }

  private void runDevice(Slot s) {
    busy.incrementAndGet();
    try {
      cycle(s);
    } catch (RuntimeException e) {
      LOG.warn("A network device run failed: {}", e.getClass().getSimpleName());
    } finally {
      busy.decrementAndGet();
      s.busy.set(false);
    }
  }

  private void cycle(Slot s) {
    Instant now = clock.instant();
    NdmDevice d = s.device;
    String blocked = AddressRules.blockedReason(d.address(), allowLoopback);
    if (blocked != null) {
      for (SnmpItem item : items) {
        record(
            s,
            item,
            ItemResult.critical(
                "address_blocked", "The address may not be polled (" + blocked + ").", null),
            now,
            0,
            null);
        s.next.put(item.id(), now.plus(Backoff.MAX));
      }
      return;
    }
    List<SnmpItem> due = new ArrayList<>();
    for (SnmpItem item : items) {
      if (!enabled(d, item)) {
        continue;
      }
      Instant at = s.next.get(item.id());
      boolean inventoryFirst =
          InventoryItem.ID.equals(item.id()) && s.inventoryRequested && !s.state.unresponsive;
      if (inventoryFirst || at == null || !now.isBefore(at)) {
        due.add(item);
      }
    }
    for (SnmpItem item : due) {
      if (!running.get()) {
        return;
      }
      boolean reachability = ReachabilityItem.ID.equals(item.id());
      boolean ping = PingItem.ID.equals(item.id());
      if (s.state.unresponsive && !reachability && !ping) {
        // docs/24 section 5.5: only reachability (and ping) while SNMP does not answer.
        s.next.put(item.id(), now.plus(interval(d, item)));
        record(
            s,
            item,
            ItemResult.unknown(
                "device_unresponsive", "Paused while the device does not answer SNMP."),
            now,
            0,
            null);
        continue;
      }
      if (!reachability
          && !ping
          && !InventoryItem.ID.equals(item.id())
          && !s.state.hasInterfaces()
          && !s.inventoryDoneOnce) {
        // The inventory has not run yet: run it first.
        s.inventoryRequested = true;
      }
      if (InventoryItem.ID.equals(item.id())) {
        s.inventoryRequested = false;
      }
      runItem(s, item);
    }
  }

  private void runItem(Slot s, SnmpItem item) {
    NdmDevice d = s.device;
    Instant start = clock.instant();
    Duration interval = interval(d, item);
    Duration budget = min(interval.dividedBy(2), MAX_BUDGET);
    Instant deadline = start.plus(budget);
    Instant slot = grid(start, interval);
    s.next.put(item.id(), nextDue(d, item, interval, start));
    boolean reachability = ReachabilityItem.ID.equals(item.id());
    RequestPolicy policy =
        reachability
            ? (s.state.unresponsive ? RequestPolicy.UNRESPONSIVE : RequestPolicy.REACHABILITY)
            : RequestPolicy.data(item.varBindCap());
    long t0 = System.nanoTime();
    if (PingItem.ID.equals(item.id())) {
      ItemResult r;
      try {
        r = item.collect(run(s, null, slot, interval, budget, deadline));
      } catch (SnmpException | RuntimeException e) {
        r = ItemResult.critical("internal_error", "The ping failed; see the server log.", null);
      }
      record(s, item, r, start, (System.nanoTime() - t0) / 1_000_000, null);
      return;
    }
    List<StoredCredential> candidates = candidates(s);
    if (candidates.isEmpty()) {
      boolean out =
          credentials.candidates(d.address(), d.credentialId(), null, credentialList).outOfScope();
      record(
          s,
          item,
          out
              ? ItemResult.critical(
                  "credential_out_of_scope",
                  "The device address is outside the credential's scope; it is never sent.",
                  null)
              : ItemResult.critical(
                  "no_credential",
                  "No SNMP credential with a scope that contains this address.",
                  null),
          start,
          0,
          null);
      failed(s, item, start);
      return;
    }
    ItemResult result = null;
    DeviceSession session = null;
    for (StoredCredential c : candidates) {
      SnmpCredential open;
      try {
        open = credentials.open(c);
      } catch (SecretUnavailableException e) {
        result = ItemResult.critical("secret_unavailable", "Check the master key.", null);
        continue;
      }
      try {
        session =
            transport.open(
                new DeviceTarget(d.id(), d.address(), d.port(), open, d.engineId()),
                deadline,
                policy);
        ItemResult collected = item.collect(run(s, session, slot, interval, budget, deadline));
        // Reachability answers or not; its own result decides the device state (section 5.5).
        result = reachability ? collected : budgeted(collected, session);
        if (s.credential == null || !s.credential.equals(c.id())) {
          s.credential = c.id();
          if (d.credentialId() == null) {
            try {
              devices.updateCredentialLearnt(d.id(), c.id());
            } catch (RuntimeException e) {
              LOG.warn("Storing the learnt credential failed: {}", e.getClass().getSimpleName());
            }
          }
        }
        break;
      } catch (SnmpException e) {
        result = failure(e);
        boolean tryNext =
            candidates.size() > 1
                && (e.reason().startsWith("usm_") || (e.isTimeout() && s.credential == null));
        if (!tryNext) {
          break;
        }
      } catch (RuntimeException e) {
        result =
            ItemResult.critical("internal_error", "The item failed; see the server log.", null);
        LOG.warn("NDM item {} failed: {}", item.id(), e.getClass().getSimpleName());
        break;
      } finally {
        open.destroy();
      }
    }
    if (session != null) {
      engine(s, session);
    }
    long ms = (System.nanoTime() - t0) / 1_000_000;
    ItemResult r = Objects.requireNonNull(result);
    record(s, item, r, start, ms, session);
    if (r.status() == ItemStatus.CRITICAL && !reachability) {
      failed(s, item, start);
    } else {
      s.failures.remove(item.id());
    }
    if (reachability) {
      deviceState(s, start);
    }
    if (InventoryItem.ID.equals(item.id()) && r.status() != ItemStatus.CRITICAL) {
      s.inventoryDoneOnce = true;
    }
  }

  private List<StoredCredential> candidates(Slot s) {
    NdmDevice d = s.device;
    CredentialService.Candidates c =
        credentials.candidates(
            d.address(),
            d.credentialId(),
            s.credential != null ? s.credential : d.credentialLearnt(),
            credentialList);
    return c.list();
  }

  private void engine(Slot s, DeviceSession session) {
    String engine = session.engineIdHex();
    NdmDevice d = s.device;
    if (engine == null) {
      return;
    }
    if (d.engineId() != null && !d.engineId().equals(engine)) {
      ndm.event(
          new NdmEvent(
              clock.instant(),
              d.entityId(),
              0,
              NdmEvent.Type.ENGINE_ID_CHANGED,
              d.engineId(),
              engine,
              null));
      s.inventoryRequested = true;
    }
    if (!engine.equals(d.engineId()) || session.engineBoots() != d.engineBoots()) {
      try {
        devices.updateEngine(d.id(), engine, session.engineBoots());
      } catch (RuntimeException e) {
        LOG.warn("Storing a device engine failed: {}", e.getClass().getSimpleName());
      }
    }
  }

  private void deviceState(Slot s, Instant at) {
    String key = s.stateKey();
    if (!key.equals(s.storedState)) {
      try {
        devices.updateState(s.device.id(), key, at);
        s.storedState = key;
      } catch (RuntimeException e) {
        LOG.warn("Storing a device state failed: {}", e.getClass().getSimpleName());
      }
    }
    if (s.lastTouch == null || Duration.between(s.lastTouch, at).toMinutes() >= 5) {
      try {
        devices.touchPoll(s.device.id(), at);
        s.lastTouch = at;
      } catch (RuntimeException e) {
        // the next run tries again
      }
    }
  }

  /**
   * A failed item waits {@link Backoff} (5 seconds doubling to 5 minutes, jitter) instead of its
   * interval, like the integration runner: a long item (the inventory) retries sooner, a short one
   * slows down on a device that keeps failing (docs/24 section 2.3).
   */
  private void failed(Slot s, SnmpItem item, Instant now) {
    int n = s.failures.merge(item.id(), 1, Integer::sum);
    s.next.put(item.id(), now.plus(Backoff.after(n, random)));
  }

  /**
   * docs/24 section 5.4: a run whose budget ended is a WARNING {@code poll_budget_exceeded} (not a
   * failure, so no backoff), also when the item returned what it had read.
   */
  static ItemResult budgeted(ItemResult r, DeviceSession session) {
    if (!session.budgetExceeded()
        || (r.status() != ItemStatus.OK && !VARBIND_CAP.equals(r.reason()))) {
      return r;
    }
    return ItemResult.warning(SnmpException.BUDGET, BUDGET_HINT, null, r.facts());
  }

  private static ItemResult failure(SnmpException e) {
    if (SnmpException.BUDGET.equals(e.reason())) {
      return ItemResult.warning(SnmpException.BUDGET, BUDGET_HINT, null, Map.of());
    }
    String hint =
        e.hint() != null
            ? e.hint()
            : switch (e.reason()) {
              case SnmpException.TIMEOUT ->
                  "No answer; check that the device's ACL allows this server (or the Docker host).";
              case SnmpException.USM_DECRYPTION_ERROR ->
                  "Privacy passphrase, protocol or key extension mismatch.";
              case SnmpException.USM_NOT_IN_TIME_WINDOW ->
                  "Check the device clock and engineBoots.";
              default -> null;
            };
    return ItemResult.critical(e.reason(), hint == null ? "" : hint, null);
  }

  private void record(
      Slot s, SnmpItem item, ItemResult r, Instant at, long ms, @Nullable DeviceSession session) {
    s.results.put(
        item.id(),
        new Last(
            r,
            at,
            r.status() == ItemStatus.OK || r.status() == ItemStatus.WARNING
                ? at
                : s.lastSuccess(item.id()),
            ms,
            session == null ? 0 : session.requests(),
            session == null ? 0 : session.varBinds(),
            session == null ? s.batch(item.id()) : session.getBatch(),
            session == null ? s.repetitions(item.id()) : session.maxRepetitions(),
            "poll_budget_exceeded".equals(r.reason()) ? s.budgetRow(item.id()) + 1 : 0));
    try {
      listener.itemRun(item.id(), ms, r.reason());
    } catch (RuntimeException e) {
      // self-metrics never break a run
    }
    MetricSink sink = metrics;
    if (sink != null) {
      try {
        sink.write(
            List.of(
                new MetricPoint(
                    s.device.entityId(),
                    STATUS_METRIC,
                    Map.of("item", item.id()),
                    MetricKind.GAUGE,
                    null,
                    at,
                    r.status().metricValue())));
      } catch (RuntimeException e) {
        // the store counts its own failures
      }
    }
  }

  private DeviceRun run(
      Slot s,
      @Nullable DeviceSession session,
      Instant slot,
      Duration interval,
      Duration budget,
      Instant deadline) {
    NdmDevice d = s.device;
    Oid sysObjectId = d.sysObjectIdOid();
    DeviceInfo info =
        new DeviceInfo(
            d.id(),
            d.entityId(),
            d.identityKey(),
            d.namespace(),
            d.address(),
            d.port(),
            d.displayName(),
            credentialVersion(s),
            sysObjectId,
            s.profile.name(),
            d.engineId());
    MetricSink sink = metrics == null ? points -> new MetricSink.WriteResult(0, 0, 0) : metrics;
    long startNanos = System.nanoTime();
    return new DeviceRun() {
      @Override
      public NdmDevice record() {
        return d;
      }

      @Override
      public DeviceState state() {
        return s.state;
      }

      @Override
      public ResolvedProfile profile() {
        return s.profile;
      }

      @Override
      public DeviceSession session() {
        if (session == null) {
          throw new IllegalStateException("no SNMP session for this item");
        }
        return session;
      }

      @Override
      public void requestInventory(String cause) {
        s.inventoryRequested = true;
      }

      @Override
      public void selectProfile(ResolvedProfile profile) {
        s.profile = profile;
      }

      @Override
      public long startNanos() {
        return startNanos;
      }

      @Override
      public DeviceInfo device() {
        return info;
      }

      @Override
      public MetricSink metrics() {
        return sink;
      }

      @Override
      public NdmSink ndm() {
        return ndm;
      }

      @Override
      public Clock clock() {
        return clock;
      }

      @Override
      public Instant slot() {
        return slot;
      }

      @Override
      public Duration interval() {
        return interval;
      }

      @Override
      public Duration budget() {
        return budget;
      }

      @Override
      public Instant deadline() {
        return deadline;
      }
    };
  }

  private io.argos.server.integrations.spi.snmp.SnmpVersion credentialVersion(Slot s) {
    UUID id = s.credential != null ? s.credential : s.device.credentialId();
    for (StoredCredential c : credentialList) {
      if (c.id().equals(id)) {
        return c.version();
      }
    }
    return io.argos.server.integrations.spi.snmp.SnmpVersion.V2C;
  }

  // --- schedule ---

  static boolean enabled(NdmDevice d, SnmpItem item) {
    if (PingItem.ID.equals(item.id()) && "off".equals(d.ping().method())) {
      return false;
    }
    ItemSetting set = d.items().get(item.id());
    if (set == null) {
      return item.enabledByDefault();
    }
    return set.enabled() || !item.optional();
  }

  /**
   * The item's interval for the device: the operator's (allowed and at least the minimum) or the
   * default.
   */
  static Duration interval(NdmDevice d, SnmpItem item) {
    ItemSetting set = d.items().get(item.id());
    if (set == null || set.intervalSeconds() == null) {
      return item.defaultInterval();
    }
    int sec = set.intervalSeconds();
    if (!SnmpItem.ALLOWED_INTERVAL_SECONDS.contains(sec)
        || sec < item.minimumInterval().toSeconds()) {
      return item.defaultInterval();
    }
    return Duration.ofSeconds(sec);
  }

  /** The grid slot of a run: the start floored to the interval (docs/24 section 5.2). */
  static Instant grid(Instant at, Duration interval) {
    long step = interval.toMillis();
    long ms = at.toEpochMilli();
    return Instant.ofEpochMilli(ms - Math.floorMod(ms, step));
  }

  /**
   * The next due time: the next grid slot plus the device's phase (a hash of the device id modulo
   * the interval, so devices spread over the interval; docs/24 section 2.3).
   */
  static Instant nextDue(NdmDevice d, SnmpItem item, Duration interval, Instant start) {
    long step = interval.toMillis();
    long phase =
        Math.floorMod(d.id().hashCode() * 31L + item.id().hashCode(), Math.max(1, step / 2));
    Instant slot = grid(start, interval);
    Instant next = slot.plusMillis(step + phase);
    while (!next.isAfter(start)) {
      next = next.plusMillis(step);
    }
    return next;
  }

  private static Duration min(Duration a, Duration b) {
    return a.compareTo(b) <= 0 ? a : b;
  }

  // --- per device ---

  record Last(
      ItemResult result,
      Instant at,
      @Nullable Instant success,
      long ms,
      int requests,
      int varBinds,
      int batch,
      int repetitions,
      int budgetRow) {}

  final class Slot {
    volatile NdmDevice device;
    final DeviceState state = new DeviceState();
    final AtomicBoolean busy = new AtomicBoolean();
    final Map<String, Instant> next = new ConcurrentHashMap<>();
    final Map<String, Integer> failures = new ConcurrentHashMap<>();
    final Map<String, Last> results = new ConcurrentHashMap<>();
    volatile boolean inventoryRequested = true;
    volatile boolean inventoryDoneOnce;
    volatile @Nullable UUID credential;
    volatile ResolvedProfile profile;
    volatile @Nullable Instant stateTriggerAt;
    volatile @Nullable String storedState;
    volatile @Nullable Instant lastTouch;

    Slot(NdmDevice device, ProfileCatalog catalog) {
      this.device = device;
      this.profile =
          catalog
              .select(device.profilePin(), device.sysObjectIdOid(), device.inventory().sysDescr())
              .profile();
      this.credential =
          device.credentialId() != null ? device.credentialId() : device.credentialLearnt();
      this.storedState = device.state();
      schedule(clock.instant());
    }

    void schedule(Instant now) {
      for (SnmpItem item : items) {
        Duration interval = interval(device, item);
        long step = interval.toMillis();
        long phase =
            Math.floorMod(
                device.id().hashCode() * 31L + item.id().hashCode(), Math.max(1, step / 2));
        // First runs soon, spread over a few seconds (reachability and inventory right away).
        long first =
            rank(item) <= 1
                ? Math.floorMod(phase, 3000)
                : Math.floorMod(phase, Math.min(step, 30_000));
        next.put(item.id(), now.plusMillis(first));
      }
    }

    boolean due(Instant now) {
      if (inventoryRequested && !state.unresponsive) {
        return true;
      }
      for (SnmpItem item : items) {
        if (!enabled(device, item)) {
          continue;
        }
        Instant at = next.get(item.id());
        if (at == null || !now.isBefore(at)) {
          return true;
        }
      }
      return false;
    }

    String stateKey() {
      if (state.down) {
        return "down";
      }
      if (state.unresponsive) {
        return "unresponsive";
      }
      Last r = results.get(ReachabilityItem.ID);
      return r == null ? "unknown" : r.result().status() == ItemStatus.OK ? "up" : "unknown";
    }

    @Nullable Instant lastSuccess(String item) {
      Last l = results.get(item);
      return l == null ? null : l.success();
    }

    int batch(String item) {
      Last l = results.get(item);
      return l == null ? 0 : l.batch();
    }

    int repetitions(String item) {
      Last l = results.get(item);
      return l == null ? 0 : l.repetitions();
    }

    int budgetRow(String item) {
      Last l = results.get(item);
      return l == null ? 0 : l.budgetRow();
    }

    List<ItemHealth> health() {
      List<ItemHealth> out = new ArrayList<>();
      for (SnmpItem item : items) {
        Last l = results.get(item.id());
        boolean on = enabled(device, item);
        int interval = (int) interval(device, item).toSeconds();
        if (l == null) {
          out.add(
              new ItemHealth(
                  item.id(),
                  on,
                  interval,
                  ItemStatus.UNKNOWN,
                  null,
                  null,
                  null,
                  null,
                  0,
                  0,
                  0,
                  0,
                  0,
                  0,
                  Map.of()));
          continue;
        }
        String hint = l.result().hint();
        if (l.budgetRow() >= 3) {
          hint = "The item ran out of time three times in a row; increase its interval.";
        }
        out.add(
            new ItemHealth(
                item.id(),
                on,
                interval,
                l.result().status(),
                l.result().reason(),
                hint,
                l.at(),
                l.success(),
                l.ms(),
                l.requests(),
                l.varBinds(),
                l.batch(),
                l.repetitions(),
                l.budgetRow(),
                l.result().facts()));
      }
      return out;
    }
  }

  /** The current profiles by device (the API). */
  public Map<UUID, String> profiles() {
    Map<UUID, String> out = new HashMap<>();
    slots.forEach((id, s) -> out.put(id, s.profile.name()));
    return out;
  }
}
