/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Shared pieces of the SNMP4J adapter tests (loopback fake agents only). */
final class SnmpTestSupport {

  /** Short waits keep the unit tests fast. */
  static final RequestPolicy FAST = new RequestPolicy(Duration.ofMillis(150), 1, 10_000);

  private SnmpTestSupport() {}

  /** A transport with one socket, a high rate (rate tests set their own) and {@code clock}. */
  static Snmp4jTransport transport(Clock clock) {
    return new Snmp4jTransport(new Snmp4jTransport.Settings(1, 1 << 20, 1_000, clock));
  }

  static Snmp4jTransport transport() {
    return transport(Clock.systemUTC());
  }

  static SnmpCredential v2c(String community) {
    return new SnmpCredential(
        UUID.randomUUID(),
        "test",
        SnmpVersion.V2C,
        true,
        false,
        List.of(AddressRange.parse("127.0.0.0/8")),
        SecretBytes.ofUtf8(community),
        null,
        null,
        null,
        null,
        null,
        null,
        100);
  }

  static SnmpCredential v3(
      String user,
      AuthProtocol auth,
      String authPassphrase,
      @Nullable PrivProtocol priv,
      @Nullable String privPassphrase) {
    return new SnmpCredential(
        UUID.randomUUID(),
        "test",
        SnmpVersion.V3,
        true,
        false,
        List.of(AddressRange.parse("127.0.0.0/8")),
        null,
        user,
        auth,
        SecretBytes.ofUtf8(authPassphrase),
        priv,
        privPassphrase == null ? null : SecretBytes.ofUtf8(privPassphrase),
        null,
        100);
  }

  static DeviceSession open(
      Snmp4jTransport transport,
      UUID device,
      FakeSnmpAgent agent,
      SnmpCredential credential,
      @Nullable String engineIdHex,
      RequestPolicy policy) {
    return transport.open(
        new DeviceTarget(device, agent.address(), agent.port(), credential, engineIdHex),
        transport.settings().clock().instant().plusSeconds(5),
        policy);
  }

  /** The system clock moved by an adjustable offset (the 24-hour shape recovery). */
  static final class OffsetClock extends Clock {
    private volatile Duration offset = Duration.ZERO;

    void advance(Duration by) {
      offset = offset.plus(by);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.now().plus(offset);
    }
  }
}
