/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.trap;

import io.argos.server.integrations.spi.snmp.DeviceDirectory;
import io.argos.server.integrations.spi.snmp.DeviceDirectory.DeviceRef;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Matches a notification to a polled device in the five steps of docs/24 section 8.4: (1) the v3
 * authoritative engine ID equals the device's snmpEngineID, (2) the v1 agent-addr, (3) the varbind
 * snmpTrapAddress.0, (4) the UDP source equals the device's management address or one of its IP-MIB
 * interface addresses, unless the source is the container's default gateway (rewritten by Docker:
 * {@code source_rewritten}, step skipped), (5) unmatched. Addresses that belong to several devices
 * match none of them (ambiguous). No reverse DNS.
 */
public final class TrapMatcher {

  /** {@code snmpTrapAddress.0} (SNMP-COMMUNITY-MIB, RFC 3584). */
  public static final Oid SNMP_TRAP_ADDRESS = Oid.parse("1.3.6.1.6.3.18.1.3.0");

  /**
   * The outcome.
   *
   * @param device the device, or null when unmatched
   * @param method the step that matched
   * @param sourceRewritten whether the source was the container gateway
   */
  public record Match(@Nullable DeviceRef device, MatchMethod method, boolean sourceRewritten) {}

  private final Supplier<DeviceDirectory> directory;
  private final @Nullable InetAddress gateway;

  /**
   * @param directory the device directory (read for every notification)
   * @param gateway the container's default gateway, or null when unknown (no rewrite detection)
   */
  public TrapMatcher(Supplier<DeviceDirectory> directory, @Nullable InetAddress gateway) {
    this.directory = directory;
    this.gateway = gateway;
  }

  /** Whether {@code source} is the container gateway (the source was rewritten). */
  public boolean rewritten(InetAddress source) {
    return gateway != null && gateway.equals(source);
  }

  /** Matches one notification. */
  public Match match(ReceivedTrap trap) {
    DeviceDirectory dir = directory.get();
    boolean rewritten = rewritten(trap.source());
    if (trap.engineIdHex() != null && !trap.inform()) {
      Optional<DeviceRef> d = dir.byEngineId(trap.engineIdHex());
      if (d.isPresent()) {
        return new Match(d.get(), MatchMethod.ENGINE_ID, rewritten);
      }
    }
    ReceivedTrap.V1Fields v1 = trap.v1();
    if (v1 != null && v1.agentAddr() != null) {
      DeviceRef d = byAddress(dir, v1.agentAddr());
      if (d != null) {
        return new Match(d, MatchMethod.AGENT_ADDR, rewritten);
      }
    }
    InetAddress trapAddress = trapAddress(trap.varbinds());
    if (trapAddress != null) {
      DeviceRef d = byAddress(dir, trapAddress);
      if (d != null) {
        return new Match(d, MatchMethod.TRAP_ADDRESS, rewritten);
      }
    }
    if (!rewritten) {
      DeviceRef d = byAddress(dir, trap.source());
      if (d != null) {
        return new Match(d, MatchMethod.SOURCE, false);
      }
    }
    return new Match(null, MatchMethod.UNMATCHED, rewritten);
  }

  private static @Nullable DeviceRef byAddress(DeviceDirectory dir, InetAddress address) {
    if (address.isAnyLocalAddress()) {
      return null;
    }
    List<DeviceRef> m = dir.byManagementAddress(address);
    if (m.size() == 1) {
      return m.get(0);
    }
    if (!m.isEmpty()) {
      return null;
    }
    List<DeviceRef> i = dir.byInterfaceAddress(address);
    return i.size() == 1 ? i.get(0) : null;
  }

  /** The IpAddress value of {@code snmpTrapAddress.0}, or null. */
  static @Nullable InetAddress trapAddress(List<VarBind> varbinds) {
    for (VarBind vb : varbinds) {
      if (vb.oid().equals(SNMP_TRAP_ADDRESS) && vb.value().type() == SnmpValue.Type.IP_ADDRESS) {
        try {
          return InetAddress.getByAddress(vb.value().bytes());
        } catch (UnknownHostException e) {
          return null;
        }
      }
    }
    return null;
  }
}
