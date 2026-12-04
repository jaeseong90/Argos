/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.profiling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The server-side checks of a profiling session's methods (F-A18, ADR-0010 C-279 (6), SEC-25 server
 * part): the item format without a suffix, the forbidden class prefixes of 16 §5.6, the 50-item
 * limit after removing duplicates, and the YAML flow list the agent reads.
 */
@Tag("req:F-A18")
@Tag("req:SEC-25")
class ProfilingServiceTest {

  private static ErrorCode code(Throwable t) {
    return ((ApiException) t).errorCode();
  }

  private static String reason(Throwable t) {
    return ((ApiException) t).details().get(0).reason();
  }

  @Test
  @DisplayName(
      "T-SV-065h methods: trimmed and deduplicated; no item, a suffix, a missing # or a forbidden"
          + " prefix (java., javax., jakarta., jdk., sun., com.sun., io.argos., net.bytebuddy.) is"
          + " 400 with the item index; more than 50 is 400 too_many; the flow list quotes items")
  void methodChecks() {
    assertThat(
            ProfilingService.checkMethods(
                List.of(" com.example.A#a ", "com.example.A#a", "com.example.**#find*")))
        .containsExactly("com.example.A#a", "com.example.**#find*");
    assertThatThrownBy(() -> ProfilingService.checkMethods(List.of()))
        .satisfies(t -> assertThat(reason(t)).isEqualTo("required"));
    for (String bad : List.of("com.example.A", "com.example.A#a|true", "com example.A#a")) {
      assertThatThrownBy(() -> ProfilingService.checkMethods(List.of("com.example.B#b", bad)))
          .as(bad)
          .satisfies(
              t -> {
                assertThat(code(t)).isEqualTo(ErrorCode.INVALID_REQUEST);
                assertThat(((ApiException) t).details().get(0).field()).isEqualTo("methods[1]");
                assertThat(reason(t)).isEqualTo("invalid_format");
              });
    }
    for (String prefix : ProfilingService.FORBIDDEN_PREFIXES) {
      assertThatThrownBy(() -> ProfilingService.checkMethods(List.of(prefix + "Thing#run")))
          .as(prefix)
          .satisfies(t -> assertThat(reason(t)).isEqualTo("forbidden_pattern"));
    }
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 51; i++) {
      many.add("com.example.C" + i + "#m");
    }
    assertThatThrownBy(() -> ProfilingService.checkMethods(many))
        .satisfies(
            t -> {
              assertThat(code(t)).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
              assertThat(reason(t)).isEqualTo("too_many");
            });
    assertThat(ProfilingService.checkMethods(many.subList(0, 50))).hasSize(50);
    assertThat(ProfilingService.flowList(List.of("com.example.A#a", "com.example.B#*")))
        .isEqualTo("[\"com.example.A#a\", \"com.example.B#*\"]");
  }
}
