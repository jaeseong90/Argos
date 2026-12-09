/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.device;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.spi.snmp.AddressRange;
import java.net.InetAddress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Address and identity rules (docs/24 sections 3.5, 5.6; SEC-122; T-SV-307a~c). */
@Tag("req:C-307")
@Tag("req:SEC-122")
class AddressRulesTest {

  @Test
  @DisplayName("T-SV-307a IP literals only: host names are refused without a DNS lookup")
  void literals() {
    assertThat(AddressRules.parse("192.0.2.10").getHostAddress()).isEqualTo("192.0.2.10");
    assertThat(AddressRules.parse("[2001:db8::1]")).isNotNull();
    assertThat(AddressRules.parse("::ffff:192.0.2.7").getHostAddress()).isEqualTo("192.0.2.7");
    assertThatThrownBy(() -> AddressRules.parse("switch01.example.invalid"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> AddressRules.parse("192.0.2.300"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> AddressRules.parse("010.0.0.1"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> AddressRules.parse("fe80::1%eth0"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName(
      "T-SV-307b loopback, link-local, unspecified, multicast, broadcast and reserved are refused;"
          + " loopback only with the development key")
  void blocked() {
    assertThat(AddressRules.blockedReason(AddressRules.parse("127.0.0.1"), false))
        .isEqualTo("loopback");
    assertThat(AddressRules.blockedReason(AddressRules.parse("127.0.0.1"), true)).isNull();
    assertThat(AddressRules.blockedReason(AddressRules.parse("::1"), false)).isEqualTo("loopback");
    assertThat(AddressRules.blockedReason(AddressRules.parse("169.254.1.1"), true))
        .isEqualTo("reserved");
    assertThat(AddressRules.blockedReason(AddressRules.parse("0.0.0.0"), true))
        .isEqualTo("reserved");
    assertThat(AddressRules.blockedReason(AddressRules.parse("224.0.0.5"), true))
        .isEqualTo("multicast");
    assertThat(AddressRules.blockedReason(AddressRules.parse("255.255.255.255"), true))
        .isEqualTo("broadcast");
    assertThat(AddressRules.blockedReason(AddressRules.parse("fe80::1"), true))
        .isEqualTo("reserved");
    assertThat(AddressRules.blockedReason(AddressRules.parse("ff02::1"), true))
        .isEqualTo("multicast");
    assertThat(AddressRules.blockedReason(AddressRules.parse("::"), true)).isEqualTo("reserved");
    assertThat(AddressRules.blockedReason(AddressRules.parse("10.20.30.40"), false)).isNull();
  }

  @Test
  @DisplayName("T-SV-307c RFC 5952 text and the identity <namespace>/<address>[:port]")
  void identity() throws Exception {
    InetAddress v6 = InetAddress.getByName("2001:0db8:0000:0000:0001:0000:0000:0001");
    assertThat(AddressRules.text(v6)).isEqualTo("2001:db8::1:0:0:1");
    assertThat(AddressRules.text(InetAddress.getByName("2001:db8:0:0:0:0:0:1")))
        .isEqualTo("2001:db8::1");
    assertThat(AddressRules.text(InetAddress.getByName("2001:db8:1:1:1:1:1:1")))
        .isEqualTo("2001:db8:1:1:1:1:1:1");
    assertThat(AddressRules.identity("default", AddressRules.parse("192.0.2.1"), 161))
        .isEqualTo("default/192.0.2.1");
    assertThat(AddressRules.identity("dc1", AddressRules.parse("192.0.2.1"), 1161))
        .isEqualTo("dc1/192.0.2.1:1161");
    assertThat(AddressRules.identity("dc1", v6, 1161)).isEqualTo("dc1/[2001:db8::1:0:0:1]:1161");
    assertThat(AddressRules.interfaceIdentity("default/192.0.2.1", "name:Gi1/0/1"))
        .isEqualTo("default/192.0.2.1#name:Gi1/0/1");
    assertThat(AddressRules.namespace(" DC1 ")).isEqualTo("dc1");
    assertThat(AddressRules.namespace(null)).isEqualTo("default");
    assertThatThrownBy(() -> AddressRules.namespace("a/b"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("T-SV-307e credential scopes: CIDR parsing, containment and covering")
  void ranges() {
    AddressRange r = AddressRange.parse("10.1.0.0/16");
    assertThat(r.contains(AddressRules.parse("10.1.200.3"))).isTrue();
    assertThat(r.contains(AddressRules.parse("10.2.0.1"))).isFalse();
    assertThat(r.covers(AddressRange.parse("10.1.4.0/24"))).isTrue();
    assertThat(r.covers(AddressRange.parse("10.0.0.0/8"))).isFalse();
    assertThat(AddressRange.parse("10.1.2.3/16").toString()).isEqualTo("10.1.0.0/16");
    assertThat(AddressRange.parse("2001:db8::/32").contains(AddressRules.parse("2001:db8:5::1")))
        .isTrue();
    assertThat(AddressRange.parse("10.0.0.0/20").size()).isEqualTo(4096);
    assertThatThrownBy(() -> AddressRange.parse("core.example/24"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
