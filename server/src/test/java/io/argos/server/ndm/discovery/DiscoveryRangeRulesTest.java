/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.snmp.AddressRange;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Discovery range rules (docs/24 section 7, SEC-122; T-SV-332a~e). */
@Tag("req:C-307")
@Tag("req:SEC-122")
class DiscoveryRangeRulesTest {

  private static List<AddressRange> r(String... cidrs) {
    List<AddressRange> out = new ArrayList<>();
    for (String c : cidrs) {
      out.add(AddressRange.parse(c));
    }
    return out;
  }

  @Test
  @DisplayName("T-SV-332a each range a /20 or narrower, IPv4 only")
  void prefix() {
    assertThat(DiscoveryRules.problem(r("10.0.0.0/20"), List.of(), false)).isNull();
    assertThat(DiscoveryRules.problem(r("10.0.0.0/19"), List.of(), false))
        .isEqualTo("cidrs:prefix_at_least_20");
    assertThat(DiscoveryRules.problem(r("2001:db8::/64"), List.of(), false))
        .isEqualTo("cidrs:ipv4_only");
    assertThat(DiscoveryRules.problem(List.of(), List.of(), false)).isEqualTo("cidrs:required");
  }

  @Test
  @DisplayName("T-SV-332b at most 65,536 addresses and 50 ranges")
  void totals() {
    List<AddressRange> seventeen = new ArrayList<>();
    for (int i = 0; i < 17; i++) {
      seventeen.add(AddressRange.parse("10." + i + ".0.0/20"));
    }
    assertThat(DiscoveryRules.problem(seventeen, List.of(), false))
        .isEqualTo("cidrs:max_addresses_65536");
    List<AddressRange> many = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      many.add(AddressRange.parse("10.1." + i + ".0/30"));
    }
    assertThat(DiscoveryRules.problem(many, List.of(), false)).isEqualTo("cidrs:max_50");
  }

  @Test
  @DisplayName("T-SV-332c public ranges need the explicit confirmation; reserved ranges never")
  void publicRanges() {
    assertThat(DiscoveryRules.problem(r("198.51.100.0/24"), List.of(), false))
        .isEqualTo("cidrs:public_needs_confirmation");
    assertThat(DiscoveryRules.problem(r("198.51.100.0/24"), List.of(), true)).isNull();
    assertThat(DiscoveryRules.problem(r("127.0.0.0/24"), List.of(), true))
        .isEqualTo("cidrs:address_blocked");
    assertThat(DiscoveryRules.problem(r("224.0.0.0/24"), List.of(), true))
        .isEqualTo("cidrs:address_blocked");
  }

  @Test
  @DisplayName("T-SV-332d at most 1,000 exclusions, excluded addresses are not probed")
  void excludes() {
    List<AddressRange> ex = new ArrayList<>();
    for (int i = 0; i < 1001; i++) {
      ex.add(AddressRange.parse("10.9." + (i / 250) + "." + (i % 250)));
    }
    assertThat(DiscoveryRules.problem(r("10.0.0.0/24"), ex, false)).isEqualTo("excludes:max_1000");
    List<InetAddress> list = DiscoveryRules.list(r("10.0.0.0/29"), r("10.0.0.2", "10.0.0.4/31"));
    assertThat(list)
        .extracting(InetAddress::getHostAddress)
        .containsExactly("10.0.0.1", "10.0.0.3", "10.0.0.6");
  }

  @Test
  @DisplayName(
      "T-SV-332e network and broadcast addresses are excluded; /31 and /32 keep their hosts")
  void networkBroadcast() {
    assertThat(DiscoveryRules.count(r("10.0.0.0/24"), List.of())).isEqualTo(254);
    assertThat(DiscoveryRules.list(r("10.0.0.8/31"), List.of()))
        .extracting(InetAddress::getHostAddress)
        .containsExactly("10.0.0.8", "10.0.0.9");
    assertThat(DiscoveryRules.count(r("10.0.0.5/32"), List.of())).isEqualTo(1);
  }
}
