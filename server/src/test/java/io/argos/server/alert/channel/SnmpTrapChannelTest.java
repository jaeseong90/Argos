/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertNotification.Kind;
import io.argos.server.alert.api.AlertNotification.Severity;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-367a (the variables), the PDU limits and the resume of the SNMP trap channel without a
 * socket: a recording {@link TrapTransport}. The SNMP4J round trip is {@code SnmpTrapChannelIT}.
 */
@Tag("req:F-S06")
@Tag("req:C-317")
class SnmpTrapChannelTest {

  private final List<TrapTransport.Request> sent = new ArrayList<>();
  private int errorStatus;
  private int failAt = -1;

  private final TrapTransport recording =
      new TrapTransport() {
        @Override
        public String localEngineIdHex() {
          return "80007ed90500112233445566778899aabbccddeeff";
        }

        @Override
        public Result send(Request request) throws DeliveryException {
          if (sent.size() == failAt) {
            failAt = -1;
            throw DeliveryException.transientFailure("inform_timeout", null);
          }
          sent.add(request);
          return new Result(errorStatus, 1);
        }
      };

  private SnmpTrapChannel channel() {
    DestinationValidator v = mock(DestinationValidator.class);
    when(v.validateUdp(anyString(), anyInt()))
        .thenAnswer(
            inv ->
                new UdpDestination(
                    inv.getArgument(0),
                    inv.getArgument(1),
                    List.of(InetAddress.getLoopbackAddress()),
                    InetAddress.getLoopbackAddress()));
    return new SnmpTrapChannel(v, () -> recording);
  }

  private static ChannelConfig.Snmp v2c(String base) {
    return new ChannelConfig.Snmp(
        "ems.example.test",
        162,
        "v2c",
        "trap",
        "public-xyz",
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        base);
  }

  private static Map<String, String> table(TrapTransport.Request r) {
    Map<String, String> out = new TreeMap<>();
    for (VarBind v : r.variables()) {
      SnmpValue value = v.value();
      String shown =
          value.type() == SnmpValue.Type.OCTET_STRING
              ? new String(value.bytes(), StandardCharsets.UTF_8)
              : Long.toString(value.longValue());
      out.put(v.oid().toString(), shown);
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-367a one PDU per item; snmpTrapOID and the 16 variables under the base OID follow the"
          + " varbind table")
  void varbindTable() throws Exception {
    String base = SnmpTrapOids.DEFAULT_BASE_OID;
    channel()
        .send(
            NewChannelFixtures.open(ChannelType.SNMP_TRAP, ChannelConfig.snmp(v2c(base))),
            NewChannelFixtures.message(2, 1, Kind.FIRING, Severity.CRITICAL));
    assertThat(sent).hasSize(2);
    TrapTransport.Request r = sent.get(0);
    assertThat(r.trapOid().toString()).isEqualTo(base + ".0.1");
    Map<String, String> t = table(r);
    assertThat(t).hasSize(16);
    assertThat(t.get(base + ".1.1")).matches("[0-9a-f-]{36}");
    assertThat(t.get(base + ".1.2")).isEqualTo("2");
    assertThat(t.get(base + ".1.3")).isEqualTo("1");
    assertThat(t.get(base + ".1.4")).isEqualTo("shop");
    assertThat(t.get(base + ".1.5")).isEqualTo("prod");
    assertThat(t.get(base + ".1.6")).isEqualTo("web-01:8080");
    assertThat(t.get(base + ".1.7")).isEqualTo("p95 latency");
    assertThat(t.get(base + ".1.8")).isEqualTo("response_time_p95");
    assertThat(t.get(base + ".1.9")).isEqualTo("12001 ms");
    assertThat(t.get(base + ".1.10")).isEqualTo("10000 ms");
    assertThat(t.get(base + ".1.11")).isEqualTo("2026-11-23T10:02:03+09:00");
    assertThat(t.get(base + ".1.12")).isEqualTo("shop/prod: p95 latency critical");
    assertThat(t.get(base + ".1.13")).startsWith("https://argos.example.test/alerts");
    assertThat(t.get(base + ".1.14")).isEqualTo("app=shop;team=payments");
    assertThat(t.get(base + ".1.15")).isEqualTo("3");
    assertThat(t.get(base + ".1.16")).isEqualTo("0");
  }

  @Test
  @DisplayName(
      "T-SV-367a resolved is .0.2 and state 2, a renotification state 3, a test send .0.3; a"
          + " channel's own base OID is used")
  void kinds() throws Exception {
    String base = "1.3.6.1.4.1.99999.7";
    NotificationChannel.OpenChannel open =
        NewChannelFixtures.open(ChannelType.SNMP_TRAP, ChannelConfig.snmp(v2c(base)));
    channel().send(open, NewChannelFixtures.message(1, 0, Kind.RESOLVED, Severity.WARN));
    channel().send(open, NewChannelFixtures.message(1, 0, Kind.RENOTIFY, Severity.WARN));
    channel().send(open, ChannelMessage.sample("ems", "https://argos.example.test"));
    assertThat(sent.get(0).trapOid().toString()).isEqualTo(base + ".0.2");
    assertThat(table(sent.get(0)).get(base + ".1.3")).isEqualTo("2");
    assertThat(table(sent.get(1)).get(base + ".1.3")).isEqualTo("3");
    assertThat(sent.get(2).trapOid().toString()).isEqualTo(base + ".0.3");
    assertThat(table(sent.get(2)).get(base + ".1.4")).isEqualTo("sample-app");
  }

  @Test
  @DisplayName(
      "strings are UTF-8 of at most 255 bytes cut at a character, control characters removed;"
          + " the PDU estimate stays within 1,400 bytes")
  void limits() {
    String korean = "가".repeat(200);
    assertThat(SnmpTrapChannel.cut(korean, 255).getBytes(StandardCharsets.UTF_8).length)
        .isEqualTo(255);
    assertThat(SnmpTrapChannel.cut("a" + korean, 255).getBytes(StandardCharsets.UTF_8).length)
        .isEqualTo(253);
    assertThat(SnmpTrapChannel.clean("a\u0000b\nc\u007f")).isEqualTo("abc");
    ChannelConfig.Snmp s = v2c(SnmpTrapOids.DEFAULT_BASE_OID);
    List<SnmpTrapChannel.Pdu> pdus =
        SnmpTrapChannel.pdus(s, NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN));
    for (VarBind v : pdus.get(0).variables()) {
      if (v.value().type() == SnmpValue.Type.OCTET_STRING) {
        assertThat(v.value().bytes().length).isLessThanOrEqualTo(255);
      }
    }
    String[] big = new String[12];
    java.util.Arrays.fill(big, "x".repeat(255));
    assertThat(SnmpTrapChannel.estimate(s, s.baseOid(), big)).isGreaterThan(1400);
  }

  @Test
  @DisplayName(
      "a retry resumes after the PDUs already sent; an inform's error-status fails the"
          + " delivery")
  void summaryResumeAndErrorStatus() throws Exception {
    ChannelConfig.Snmp s = v2c(SnmpTrapOids.DEFAULT_BASE_OID);
    NotificationChannel.OpenChannel open =
        NewChannelFixtures.open(ChannelType.SNMP_TRAP, ChannelConfig.snmp(s));
    SnmpTrapChannel c = channel();
    NotificationChannel.Progress progress = new NotificationChannel.Progress();
    failAt = 2;
    ChannelMessage three = NewChannelFixtures.message(3, 0, Kind.FIRING, Severity.WARN);
    assertThatThrownBy(() -> c.send(open, three, progress)).isInstanceOf(DeliveryException.class);
    assertThat(progress.accepted()).isEqualTo(2);
    c.send(open, three, progress);
    assertThat(sent).hasSize(3);
    assertThat(sent.stream().map(r -> table(r).get(s.baseOid() + ".1.1")).distinct()).hasSize(3);
    errorStatus = 5;
    assertThatThrownBy(() -> c.send(open, three))
        .isInstanceOfSatisfying(
            DeliveryException.class,
            e -> {
              assertThat(e.code()).isEqualTo("inform_error");
              assertThat(e.statusCode()).isEqualTo(5);
            });
  }

  @Test
  @DisplayName("without an SNMP engine the delivery fails as snmp_unavailable")
  void unavailable() {
    SnmpTrapChannel c = new SnmpTrapChannel(mock(DestinationValidator.class), () -> null);
    assertThatThrownBy(
            () ->
                c.send(
                    NewChannelFixtures.open(
                        ChannelType.SNMP_TRAP,
                        ChannelConfig.snmp(v2c(SnmpTrapOids.DEFAULT_BASE_OID))),
                    NewChannelFixtures.message(1, 0, Kind.FIRING, Severity.WARN)))
        .isInstanceOfSatisfying(
            DeliveryException.class, e -> assertThat(e.code()).isEqualTo("snmp_unavailable"));
  }
}
