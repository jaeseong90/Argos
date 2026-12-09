/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.auth.AuthTestProperties;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.ConfigKeyWarnings;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * T-SV-372 and the UDP part of T-SEC-123 (16 §8.7, ADR-0011 C-316): one validator for every channel
 * type, the common key {@code argos.alert.allow-cidrs} and the former key as its alias.
 */
@Tag("req:C-316")
@Tag("req:SEC-126")
class DestinationRulesTest {

  private final Map<String, List<InetAddress>> dns = new HashMap<>();

  private DestinationValidator validator(Map<String, Object> config) {
    return new DestinationValidator(properties(config), this::resolve, Clock.systemUTC());
  }

  private static ArgosProperties properties(Map<String, Object> config) {
    Map<String, Object> values = new HashMap<>(config);
    values.putIfAbsent("argos.web.public-url", "https://argos.example.test");
    return AuthTestProperties.of(values);
  }

  private List<InetAddress> resolve(String host) throws UnknownHostException {
    List<InetAddress> a = dns.get(host);
    if (a == null) {
      throw new UnknownHostException("no address");
    }
    return a;
  }

  private static InetAddress ip(String literal) {
    try {
      return InetAddress.getByName(literal);
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  @DisplayName(
      "T-SV-372a argos.alert.allow-cidrs opens a private range for URL and UDP destinations alike")
  void commonKey() {
    DestinationValidator strict = validator(Map.of());
    assertThatThrownBy(() -> strict.validate("https://10.1.2.3/relay", false))
        .hasFieldOrPropertyWithValue("reason", "private");
    assertThatThrownBy(() -> strict.validateUdp("10.1.2.3", 162))
        .hasFieldOrPropertyWithValue("reason", "private");
    DestinationValidator open = validator(Map.of("argos.alert.allow-cidrs[0]", "10.1.0.0/16"));
    assertThat(open.validate("https://10.1.2.3/relay", false).pinned()).isEqualTo(ip("10.1.2.3"));
    assertThat(open.validateUdp("10.1.2.3", 162).pinned()).isEqualTo(ip("10.1.2.3"));
    assertThatThrownBy(() -> open.validateUdp("10.2.0.1", 162))
        .hasFieldOrPropertyWithValue("reason", "private");
  }

  @Test
  @DisplayName(
      "T-SV-372b the former argos.alert.webhook.allow-cidrs still applies (union with the new key)"
          + " and is warned about in one line without an address")
  void formerKey() {
    Map<String, Object> both =
        Map.of(
            "argos.alert.allow-cidrs[0]", "10.1.0.0/16",
            "argos.alert.webhook.allow-cidrs[0]", "192.168.7.0/24");
    DestinationValidator v = validator(both);
    assertThat(v.validateUdp("192.168.7.9", 1162).pinned()).isEqualTo(ip("192.168.7.9"));
    assertThat(v.validate("https://10.1.9.9/x", false).pinned()).isEqualTo(ip("10.1.9.9"));
    ArgosProperties p = properties(both);
    assertThat(p.alert().destinationAllowCidrs()).containsExactly("10.1.0.0/16", "192.168.7.0/24");
    String warning = new ConfigKeyWarnings(null, p, null, null).alertAllowCidrsWarning();
    assertThat(warning)
        .contains("argos.alert.webhook.allow-cidrs")
        .contains("argos.alert.allow-cidrs")
        .doesNotContain("192.168")
        .doesNotContain("\n");
    assertThat(
            new ConfigKeyWarnings(null, properties(Map.of()), null, null).alertAllowCidrsWarning())
        .isNull();
  }

  @ParameterizedTest(name = "T-SEC-123a SNMP receiver {0} is refused: {1}")
  @CsvSource({
    "127.0.0.1, loopback",
    "10.0.0.5, private",
    "172.16.0.1, private",
    "192.168.1.1, private",
    "169.254.169.254, link_local",
    "100.64.0.1, shared_address",
    "224.0.0.1, multicast",
    "0.0.0.0, this_network",
    "'[::1]', loopback",
    "'fe80::1', link_local",
    "'fc00::1', unique_local",
    "'::ffff:127.0.0.1', loopback",
    "'bad host', invalid_host",
    "0x7f.0.0.1, invalid_host",
    "ems.internal.test, dns"
  })
  void udpBlocked(String host, String reason) {
    DestinationValidator v = validator(Map.of());
    assertThatThrownBy(() -> v.validateUdp(host, 162))
        .isInstanceOfSatisfying(
            DestinationBlockedException.class,
            e -> {
              assertThat(e.reason()).isEqualTo(reason);
              assertThat(e.getMessage()).doesNotContain(host);
            });
  }

  @Test
  @DisplayName(
      "T-SEC-123a a name is resolved at every validation: a receiver that moves to a private"
          + " address is refused at the next send (DNS rebinding)")
  void udpRebinding() {
    DestinationValidator v = validator(Map.of());
    dns.put("ems.example.test", List.of(ip("203.0.114.10")));
    assertThat(v.validateUdp("ems.example.test", 162).pinned()).isEqualTo(ip("203.0.114.10"));
    dns.put("ems.example.test", List.of(ip("203.0.114.10"), ip("10.9.9.9")));
    assertThatThrownBy(() -> v.validateUdp("ems.example.test", 162))
        .hasFieldOrPropertyWithValue("reason", "private");
    assertThatThrownBy(() -> v.validateUdp("ems.example.test", 0))
        .hasFieldOrPropertyWithValue("reason", "invalid_host");
  }
}
