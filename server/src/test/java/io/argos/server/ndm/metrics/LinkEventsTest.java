/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Link down, flaps, speed degradation and critical interfaces (docs/24 section 6.5). */
@Tag("req:C-307")
class LinkEventsTest {

  @Test
  @DisplayName("T-SV-311a snmp_if_link_down needs admin up, oper down and ever up")
  void linkDown() {
    assertThat(LinkRules.linkDown(1, 2, true)).isTrue();
    assertThat(LinkRules.linkDown(1, 7, true)).isTrue();
    assertThat(LinkRules.linkDown(1, 2, false)).as("a port that never had a link").isFalse();
    assertThat(LinkRules.linkDown(2, 2, true)).as("administratively down").isFalse();
    assertThat(LinkRules.linkDown(1, 1, true)).isFalse();
  }

  @Test
  @DisplayName("T-SV-311b a status change is 1 flap; same status with a moved ifLastChange is 2")
  void flaps() {
    assertThat(LinkRules.flaps(true, false, 100, 200)).isEqualTo(1);
    assertThat(LinkRules.flaps(true, true, 100, 300)).isEqualTo(2);
    assertThat(LinkRules.flaps(true, true, 100, 100)).isZero();
    assertThat(LinkRules.flaps(true, true, -1, 300)).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-311c speed degradation: Ethernet, oper up, below the expected speed or the 30-day"
          + " maximum")
  void speedDegraded() {
    long gig = 1_000_000_000L;
    assertThat(LinkRules.speedDegraded(6, true, 100_000_000L, -1, gig)).isTrue();
    assertThat(LinkRules.speedDegraded(6, true, gig, -1, gig)).isFalse();
    assertThat(LinkRules.speedDegraded(6, true, gig, 10 * gig, gig)).as("expected wins").isTrue();
    assertThat(LinkRules.speedDegraded(131, true, 100_000_000L, -1, gig)).as("tunnel").isFalse();
    assertThat(LinkRules.speedDegraded(6, false, 100_000_000L, -1, gig)).as("down").isFalse();
    assertThat(LinkRules.speedDegraded(6, true, 100_000_000L, -1, -1)).as("no reference").isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-313a critical by default: LAG, WAN-like types, an IP address or a polled neighbour")
  void critical() {
    assertThat(LinkRules.criticalAuto(161, false, false)).isTrue();
    assertThat(LinkRules.criticalAuto(131, false, false)).isTrue();
    assertThat(LinkRules.criticalAuto(23, false, false)).isTrue();
    assertThat(LinkRules.criticalAuto(6, true, false)).isTrue();
    assertThat(LinkRules.criticalAuto(6, false, true)).isTrue();
    assertThat(LinkRules.criticalAuto(6, false, false)).as("an access port").isFalse();
  }
}
