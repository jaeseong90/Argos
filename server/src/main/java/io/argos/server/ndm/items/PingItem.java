/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.items;

import io.argos.server.integrations.spi.ItemResult;
import io.argos.server.integrations.spi.snmp.SnmpContext;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.runner.DeviceRun;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * {@code ping} (docs/24 section 6.7, ADR-0011 C-307 (13) PD-7): v1 has no ICMP (no new dependency);
 * the method {@code auto} reports UNKNOWN {@code icmp_unavailable} with the hint to choose TCP
 * ports, {@code tcp} connects to the operator's ports only (three attempts per run, a refused
 * connection (RST) counts as reachable), {@code off} turns the item off.
 */
public final class PingItem implements SnmpItem {

  /** The item id. */
  public static final String ID = "ping";

  /** Attempts per run ("3 packets"). */
  static final int ATTEMPTS = 3;

  /** Connect timeout of one attempt. */
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);

  /** A TCP connection attempt (tests replace it). */
  @FunctionalInterface
  public interface Connector {
    /**
     * Tries one connection.
     *
     * @return the round-trip time in milliseconds, or a negative value when nothing answered
     */
    double connect(InetAddress address, int port, Duration timeout);
  }

  /** The real connector: connect, close; a refusal (RST) is an answer. */
  public static final Connector TCP =
      (address, port, timeout) -> {
        long t0 = System.nanoTime();
        try (Socket s = new Socket()) {
          s.connect(new InetSocketAddress(address, port), (int) timeout.toMillis());
          return (System.nanoTime() - t0) / 1e6;
        } catch (ConnectException e) {
          // Connection refused: the host answered with RST.
          return (System.nanoTime() - t0) / 1e6;
        } catch (IOException e) {
          return -1;
        }
      };

  private final Connector connector;

  /** The item with a connector. */
  public PingItem(Connector connector) {
    this.connector = connector;
  }

  @Override
  public String id() {
    return ID;
  }

  @Override
  public Duration defaultInterval() {
    return Duration.ofSeconds(30);
  }

  @Override
  public Duration minimumInterval() {
    return Duration.ofSeconds(10);
  }

  @Override
  public ItemResult collect(SnmpContext context) {
    DeviceRun run = (DeviceRun) context;
    NdmDevice.PingSettings ping = run.record().ping();
    if ("off".equals(ping.method())) {
      run.state().pingOk = null;
      return ItemResult.unknown("ping_off", "Ping is turned off for this device.");
    }
    List<Integer> ports = ping.tcpPorts();
    if (!"tcp".equals(ping.method()) || ports.isEmpty()) {
      run.state().pingOk = null;
      return ItemResult.unknown(
          "icmp_unavailable",
          "ICMP ping is not available in this version; choose TCP ports (for example 22 or 443)"
              + " the device answers on.");
    }
    long entity = run.device().entityId();
    InetAddress address = run.device().address();
    int answered = 0;
    double rttSum = 0;
    for (int i = 0; i < ATTEMPTS; i++) {
      if (run.remaining().compareTo(CONNECT_TIMEOUT) < 0) {
        break;
      }
      int port = ports.get(i % ports.size());
      double rtt = connector.connect(address, port, CONNECT_TIMEOUT);
      if (rtt >= 0) {
        answered++;
        rttSum += rtt;
      }
    }
    Map<String, String> labels = Map.of("method", "tcp");
    Points p = new Points(run.slot());
    p.gauge(entity, "snmp_device_ping_reachable", labels, null, answered > 0 ? 1 : 0);
    p.gauge(
        entity,
        "snmp_device_ping_loss_percent",
        labels,
        "percent",
        (ATTEMPTS - answered) * 100.0 / ATTEMPTS);
    if (answered > 0) {
      p.gauge(entity, "snmp_device_ping_rtt_ms", labels, "ms", rttSum / answered);
    }
    p.write(run.metrics());
    run.state().pingOk = answered > 0;
    run.state().pingNanos = System.nanoTime();
    if (answered == 0) {
      return ItemResult.critical(
          "timeout", "No TCP answer on the chosen ports; check the ports and the firewall.", null);
    }
    return ItemResult.ok(Map.of("answered", Integer.toString(answered)));
  }
}
