/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpSession;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.EngineInfo;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.ndm.poll.SnmpTransport;
import io.argos.server.ndm.poll.TransportStats;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.smi.UdpAddress;

/**
 * The SNMP4J engine of network device monitoring (docs/24 sections 2.3, 2.4, 3.4, 5.3): shared
 * polling sockets, per-device request shape and rate, one outstanding PDU per device address, v3
 * keys localized per engine. Thread-safe. No Spring: the NDM configuration creates it.
 *
 * <p>The engine does not check addresses (SEC-122 is the caller's: device registration, discovery
 * ranges and the development-only loopback switch). It never sends SET (SEC-121).
 */
public final class Snmp4jTransport implements SnmpTransport {

  /**
   * Engine settings.
   *
   * @param sockets polling sockets, 1 to 4 (devices are spread over them by id)
   * @param receiveBufferBytes the receive buffer requested per socket (the OS may give less)
   * @param requestsPerSecond requests per second per device (docs/24: 20)
   * @param clock the clock of deadlines and the 24-hour shape recovery
   */
  public record Settings(
      int sockets, int receiveBufferBytes, double requestsPerSecond, Clock clock) {

    /** Checks the ranges. */
    public Settings {
      Objects.requireNonNull(clock, "clock");
      if (sockets < 1 || sockets > 4) {
        throw new IllegalArgumentException("sockets must be 1 to 4");
      }
      if (receiveBufferBytes < 65_536 || receiveBufferBytes > 64 * 1024 * 1024) {
        throw new IllegalArgumentException("receive buffer must be 64 KiB to 64 MiB");
      }
      if (!(requestsPerSecond > 0) || requestsPerSecond > 1_000) {
        throw new IllegalArgumentException("requests per second must be in (0, 1000]");
      }
    }

    /** Two sockets, 4 MiB buffers, 20 requests per second per device, the UTC system clock. */
    public static Settings defaults() {
      return new Settings(
          2, 4 * 1024 * 1024, SnmpSession.MAX_REQUESTS_PER_SECOND, Clock.systemUTC());
    }
  }

  /** Device memories kept at most (devices and discovery probes; least recently used go). */
  static final int MAX_DEVICES = 50_000;

  /** Lock stripes of the one-outstanding-PDU rule (by device address and port). */
  static final int LOCK_STRIPES = 8_192;

  private final Settings settings;
  private final List<PollingSocket> sockets;
  private final UsmKeys keys;
  private final Semaphore[] stripes = new Semaphore[LOCK_STRIPES];
  private final Map<UUID, DeviceShape> shapes;
  final Counters counters = new Counters();
  private volatile boolean closed;

  /** Opens the sockets. */
  public Snmp4jTransport(Settings settings) {
    Snmp4jLogging.install();
    this.settings = Objects.requireNonNull(settings, "settings");
    SecurityProtocols protocols = UsmKeys.allProtocols();
    this.keys = new UsmKeys(protocols);
    for (int i = 0; i < stripes.length; i++) {
      stripes[i] = new Semaphore(1, true);
    }
    this.shapes =
        new LinkedHashMap<>(1024, 0.75f, true) {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(Map.Entry<UUID, DeviceShape> eldest) {
            return size() > MAX_DEVICES;
          }
        };
    List<PollingSocket> list = new ArrayList<>();
    try {
      for (int i = 0; i < settings.sockets(); i++) {
        list.add(new PollingSocket(i, settings.receiveBufferBytes(), protocols));
      }
    } catch (RuntimeException e) {
      list.forEach(PollingSocket::close);
      throw e;
    }
    this.sockets = List.copyOf(list);
  }

  @Override
  public DeviceSession open(DeviceTarget target, Instant deadline, RequestPolicy policy) {
    if (closed) {
      throw new IllegalStateException("transport closed");
    }
    return new Snmp4jSession(this, target, deadline, policy);
  }

  @Override
  public EngineInfo discoverEngine(UUID deviceId, InetAddress address, int port, Duration timeout)
      throws SnmpException {
    Instant deadline = settings.clock().instant().plus(timeout);
    DeviceShape shape = shape(deviceId);
    PollingSocket socket = socket(deviceId);
    UdpAddress to = new UdpAddress(address, port);
    Semaphore lock = lock(to);
    acquire(lock, shape, deadline);
    try {
      byte[] id = socket.discover(to, Math.max(1, timeout.toMillis()));
      if (id == null || id.length == 0) {
        counters.getTimeout.incrementAndGet();
        throw new SnmpException(SnmpException.TIMEOUT, "No answer to SNMPv3 engine discovery");
      }
      counters.getOk.incrementAndGet();
      shape.answered(settings.clock().instant());
      String hex = HexFormat.of().formatHex(id);
      shape.engineIdHex(hex);
      return new EngineInfo(
          hex, Math.max(0, socket.engineBoots(id)), Math.max(0, socket.engineTime(id)));
    } finally {
      lock.release();
    }
  }

  @Override
  public void forget(UUID deviceId) {
    synchronized (shapes) {
      shapes.remove(deviceId);
    }
  }

  @Override
  public TransportStats stats() {
    return new TransportStats(
        counters.getOk.get(),
        counters.getTimeout.get(),
        counters.getError.get(),
        counters.getNextOk.get(),
        counters.getNextTimeout.get(),
        counters.getNextError.get(),
        counters.getBulkOk.get(),
        counters.getBulkTimeout.get(),
        counters.getBulkError.get(),
        counters.varBinds.get(),
        sockets.size());
  }

  @Override
  public void close() {
    closed = true;
    sockets.forEach(PollingSocket::close);
    keys.clear();
  }

  // --- for sessions ---

  Settings settings() {
    return settings;
  }

  UsmKeys keys() {
    return keys;
  }

  DeviceShape shape(UUID deviceId) {
    synchronized (shapes) {
      DeviceShape s = shapes.get(deviceId);
      if (s == null) {
        s = new DeviceShape(settings.requestsPerSecond(), settings.clock().instant());
        shapes.put(deviceId, s);
      }
      return s;
    }
  }

  PollingSocket socket(UUID deviceId) {
    return sockets.get(Math.floorMod(deviceId.hashCode(), sockets.size()));
  }

  Semaphore lock(UdpAddress address) {
    return stripes[Math.floorMod(PollingSocket.key(address).hashCode(), stripes.length)];
  }

  /**
   * Takes the device's single-outstanding lock and a token of its rate, both before {@code
   * deadline}.
   *
   * @throws SnmpException {@code poll_budget_exceeded} when the deadline comes first
   */
  void acquire(Semaphore lock, DeviceShape shape, Instant deadline) throws SnmpException {
    Clock clock = settings.clock();
    try {
      long wait = Duration.between(clock.instant(), deadline).toMillis();
      if (wait <= 0 || !lock.tryAcquire(wait, TimeUnit.MILLISECONDS)) {
        throw budget();
      }
      boolean ok = false;
      try {
        while (!shape.bucket().tryTake(clock.instant())) {
          long left = Duration.between(clock.instant(), deadline).toMillis();
          if (left <= 0) {
            throw budget();
          }
          long step = (long) Math.ceil(1000.0 / settings.requestsPerSecond());
          Thread.sleep(Math.max(1, Math.min(step, left)));
        }
        ok = true;
      } finally {
        if (!ok) {
          lock.release();
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw budget();
    }
  }

  static SnmpException budget() {
    return new SnmpException(
        SnmpException.BUDGET, "The run's time budget ended before the request could be sent");
  }

  /** Engine-wide counters. */
  static final class Counters {
    final AtomicLong getOk = new AtomicLong();
    final AtomicLong getTimeout = new AtomicLong();
    final AtomicLong getError = new AtomicLong();
    final AtomicLong getNextOk = new AtomicLong();
    final AtomicLong getNextTimeout = new AtomicLong();
    final AtomicLong getNextError = new AtomicLong();
    final AtomicLong getBulkOk = new AtomicLong();
    final AtomicLong getBulkTimeout = new AtomicLong();
    final AtomicLong getBulkError = new AtomicLong();
    final AtomicLong varBinds = new AtomicLong();
  }
}
