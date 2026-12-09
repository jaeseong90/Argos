/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The admin x oper table of docs/24 section 6.4 (T-SV-310a~u), one case per cell. */
@Tag("req:C-307")
class InterfaceStateTest {

  // oper: 1 up, 2 down, 7 lowerLayerDown, 5 dormant, 3 testing, 4 unknown, 6 notPresent
  static Stream<Arguments> cells() {
    return Stream.of(
        Arguments.of("T-SV-310a", 1, 1, InterfaceStatus.UP),
        Arguments.of("T-SV-310b", 1, 2, InterfaceStatus.DOWN),
        Arguments.of("T-SV-310c", 1, 7, InterfaceStatus.DOWN),
        Arguments.of("T-SV-310d", 1, 5, InterfaceStatus.DEGRADED),
        Arguments.of("T-SV-310e", 1, 3, InterfaceStatus.DEGRADED),
        Arguments.of("T-SV-310f", 1, 4, InterfaceStatus.UNKNOWN),
        Arguments.of("T-SV-310g", 1, 6, InterfaceStatus.ABSENT),
        Arguments.of("T-SV-310h", 2, 1, InterfaceStatus.DEGRADED),
        Arguments.of("T-SV-310i", 2, 2, InterfaceStatus.OFF),
        Arguments.of("T-SV-310j", 2, 7, InterfaceStatus.OFF),
        Arguments.of("T-SV-310k", 2, 5, InterfaceStatus.OFF),
        Arguments.of("T-SV-310l", 2, 3, InterfaceStatus.OFF),
        Arguments.of("T-SV-310m", 2, 4, InterfaceStatus.OFF),
        Arguments.of("T-SV-310n", 2, 6, InterfaceStatus.OFF),
        Arguments.of("T-SV-310o", 3, 1, InterfaceStatus.DEGRADED),
        Arguments.of("T-SV-310p", 3, 2, InterfaceStatus.DOWN),
        Arguments.of("T-SV-310q", 3, 7, InterfaceStatus.DEGRADED),
        Arguments.of("T-SV-310r", 3, 5, InterfaceStatus.DEGRADED),
        Arguments.of("T-SV-310s", 3, 3, InterfaceStatus.DEGRADED),
        Arguments.of("T-SV-310t", 3, 4, InterfaceStatus.DEGRADED),
        Arguments.of("T-SV-310u", 3, 6, InterfaceStatus.DEGRADED));
  }

  @ParameterizedTest(name = "{0} admin {1} oper {2} -> {3}")
  @MethodSource("cells")
  @DisplayName("T-SV-310a~u every cell of the admin x oper status table")
  void cell(String id, int admin, int oper, InterfaceStatus expected) {
    InterfaceStatus s = InterfaceStatus.of(admin, oper);
    assertThat(s).as(id).isEqualTo(expected);
  }

  @Test
  @DisplayName("T-SV-310v snmp_if_status values 0 up to 5 unknown")
  void values() {
    assertThat(InterfaceStatus.UP.value()).isZero();
    assertThat(InterfaceStatus.DEGRADED.value()).isEqualTo(1);
    assertThat(InterfaceStatus.DOWN.value()).isEqualTo(2);
    assertThat(InterfaceStatus.OFF.value()).isEqualTo(3);
    assertThat(InterfaceStatus.ABSENT.value()).isEqualTo(4);
    assertThat(InterfaceStatus.UNKNOWN.value()).isEqualTo(5);
    assertThat(InterfaceStatus.of(9, 1)).isEqualTo(InterfaceStatus.UNKNOWN);
  }
}
