/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.snmp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.RequestPolicy;
import io.argos.server.ndm.snmp4j.Snmp4jTransport;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.snmp4j.CommunityTarget;
import org.snmp4j.PDU;
import org.snmp4j.Snmp;
import org.snmp4j.event.ResponseEvent;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.VariableBinding;
import org.snmp4j.transport.DefaultUdpTransportMapping;

/** The fake agent and the recording format themselves, and the read-only run (T-SEC-116c). */
@Tag("req:C-307")
class FakeSnmpAgentTest {

  private static final Oid DESCR = Oid.parse("1.3.6.1.2.1.1.1.0");
  private static final Oid IF_DESCR = Oid.parse("1.3.6.1.2.1.2.2.1.2");

  @Test
  @DisplayName("snmprec: every type reads and writes back the same values")
  void snmprecRoundTrip() {
    String text =
        """
        1.3.6.1.2.1.1.1.0|4|Linux router 5.10
        1.3.6.1.2.1.1.2.0|6|1.3.6.1.4.1.8072.3.2.10
        1.3.6.1.2.1.1.3.0|67|123456
        1.3.6.1.2.1.2.2.1.6.1|4x|0011223344aa
        1.3.6.1.2.1.2.2.1.7.1|2|1
        1.3.6.1.2.1.2.2.1.10.1|65|4294967295
        1.3.6.1.2.1.31.1.1.1.6.1|70|18446744073709551615
        1.3.6.1.2.1.31.1.1.1.15.1|66|1000
        1.3.6.1.2.1.4.20.1.1.10.0.0.1|64|10.0.0.1
        1.3.6.1.4.1.32473.1.0|68x|0a0b
        1.3.6.1.4.1.32473.2.0|5|
        """;
    SortedMap<Oid, SnmpValue> values = Snmprec.parse(text);
    assertThat(values).hasSize(11);
    assertThat(values.get(DESCR).text()).isEqualTo("Linux router 5.10");
    assertThat(values.get(Oid.parse("1.3.6.1.2.1.2.2.1.6.1")).hex()).isEqualTo("0011223344aa");
    assertThat(values.get(Oid.parse("1.3.6.1.2.1.31.1.1.1.6.1")))
        .isEqualTo(SnmpValue.counter64(-1L));
    assertThat(Snmprec.parse(Snmprec.write(values))).isEqualTo(values);
    assertThatThrownBy(() -> Snmprec.parse("1.3.6.1|99|x")).hasMessageContaining("line 1");
  }

  @Test
  @DisplayName(
      "the agent answers its community only; SET is counted and never answered (the counter works)")
  void communityAndSet() throws Exception {
    try (FakeSnmpAgent agent =
            FakeSnmpAgent.builder().community("public").value(DESCR, SnmpValue.text("x")).start();
        Snmp snmp = new Snmp(new DefaultUdpTransportMapping())) {
      snmp.listen();
      assertThat(raw(snmp, agent, "public", PDU.GET)).isNotNull();
      assertThat(raw(snmp, agent, "wrong", PDU.GET)).isNull();
      assertThat(agent.rejected()).isEqualTo(1);
      assertThat(raw(snmp, agent, "public", PDU.SET)).isNull();
      assertThat(agent.pduCounts()).containsEntry("set", 1).containsEntry("get", 1);
      assertThat(agent.get(DESCR)).isEqualTo(SnmpValue.text("x"));
    }
  }

  private static @Nullable PDU raw(Snmp snmp, FakeSnmpAgent agent, String community, int type)
      throws Exception {
    CommunityTarget<UdpAddress> t =
        new CommunityTarget<>(
            new UdpAddress(agent.address(), agent.port()), new OctetString(community));
    t.setVersion(SnmpConstants.version2c);
    t.setTimeout(150);
    t.setRetries(0);
    PDU pdu = new PDU();
    pdu.setType(type);
    pdu.add(new VariableBinding(new OID(DESCR.toIntArray()), new OctetString("y")));
    ResponseEvent<UdpAddress> e = snmp.send(pdu, t);
    return e.getResponse();
  }

  @Test
  @DisplayName(
      "T-SEC-116c a full adapter run (GET, GETNEXT, walk, bulkTable, getRows over v2c and v3) sends"
          + " no SET PDU")
  void adapterRunSendsNoSet() throws SnmpException {
    SortedMap<Oid, SnmpValue> mib = new TreeMap<>();
    mib.put(DESCR, SnmpValue.text("router"));
    for (int i = 1; i <= 12; i++) {
      mib.put(IF_DESCR.append(i), SnmpValue.text("eth" + i));
    }
    String auth = "auth-" + UUID.randomUUID();
    String priv = "priv-" + UUID.randomUUID();
    RequestPolicy policy = new RequestPolicy(Duration.ofMillis(200), 1, 1000);
    try (FakeSnmpAgent agent =
            FakeSnmpAgent.builder()
                .community("public")
                .v3User("ops", AuthProtocol.SHA256, auth, PrivProtocol.AES128, priv)
                .records(mib)
                .start();
        Snmp4jTransport transport =
            new Snmp4jTransport(
                new Snmp4jTransport.Settings(1, 1 << 20, 1_000, Clock.systemUTC()))) {
      for (SnmpCredential c :
          List.of(
              credential(SnmpVersion.V2C, SecretBytes.ofUtf8("public"), null, null),
              credential(SnmpVersion.V3, null, auth, priv))) {
        DeviceSession s =
            transport.open(
                new DeviceTarget(UUID.randomUUID(), agent.address(), agent.port(), c, null),
                Instant.now().plusSeconds(5),
                policy);
        s.get(List.of(DESCR));
        s.getNext(List.of(DESCR));
        assertThat(s.walk(IF_DESCR, 100)).hasSize(12);
        assertThat(s.bulkTable(List.of(IF_DESCR), 100).size()).isEqualTo(12);
        assertThat(s.getRows(List.of(IF_DESCR), List.of(Oid.of(3))).size()).isEqualTo(1);
      }
      assertThat(agent.pduCounts().get("get")).isPositive();
      assertThat(agent.pduCounts().get("getbulk")).isPositive();
      assertThat(agent.pduCounts()).containsEntry("set", 0).containsEntry("other", 0);
    }
  }

  private static SnmpCredential credential(
      SnmpVersion version,
      @Nullable SecretBytes community,
      @Nullable String auth,
      @Nullable String priv) {
    boolean v3 = version == SnmpVersion.V3;
    return new SnmpCredential(
        UUID.randomUUID(),
        "test",
        version,
        true,
        false,
        List.of(AddressRange.parse("127.0.0.1")),
        community,
        v3 ? "ops" : null,
        v3 ? AuthProtocol.SHA256 : null,
        v3 && auth != null ? SecretBytes.ofUtf8(auth) : null,
        v3 ? PrivProtocol.AES128 : null,
        v3 && priv != null ? SecretBytes.ofUtf8(priv) : null,
        null,
        100);
  }
}
