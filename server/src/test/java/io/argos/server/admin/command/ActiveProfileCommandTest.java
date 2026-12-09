/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.command;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.proto.v1.CommandType;
import io.argos.server.api.error.ApiException;
import io.argos.server.auth.Role;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The server side of {@code active_profile} (T-SV-377a/b/d unit half, ADR-0011 C-319, 12 §6.1): an
 * operator command of the closed list with exactly {@code tx_id}, a 1-second server cooldown, and
 * the agent's two failure reasons kept as error codes.
 */
@Tag("req:C-319")
@Tag("req:SEC-128")
class ActiveProfileCommandTest {

  private static Map<String, String> args(String... pairs) {
    Map<String, String> out = new HashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      out.put(pairs[i], pairs[i + 1]);
    }
    return out;
  }

  @Test
  @DisplayName(
      "T-SV-377a active_profile is in the closed list for operators (wire name, protocol value)"
          + " with a 1 s server cooldown; viewing it is not a sensitive view by itself")
  void kind() {
    CommandKind kind = CommandKind.of("active_profile").orElseThrow();
    assertThat(kind).isEqualTo(CommandKind.ACTIVE_PROFILE);
    assertThat(kind.proto()).isEqualTo(CommandType.ACTIVE_PROFILE);
    assertThat(kind.role()).isEqualTo(Role.OPERATOR);
    assertThat(kind.cooldown()).isEqualTo(Duration.ofSeconds(1));
    assertThat(kind.sensitiveView()).isNull();
    assertThat(kind.threads()).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-377a exactly tx_id, an unsigned 64-bit decimal; anything else is 400 before any send")
  void arguments() {
    assertThat(CommandRouter.checkArgs(CommandKind.ACTIVE_PROFILE, args("tx_id", "123")))
        .containsExactly(Map.entry("tx_id", "123"));
    assertThat(
            CommandRouter.checkArgs(
                CommandKind.ACTIVE_PROFILE, args("tx_id", "18446744073709551615")))
        .containsEntry("tx_id", "18446744073709551615");
    for (Map<String, String> bad :
        java.util.List.of(
            args(),
            args("thread_id", "1"),
            args("tx_id", "1", "thread_id", "2"),
            args("tx_id", "-1"),
            args("tx_id", "abc"),
            args("tx_id", "18446744073709551616"),
            args("tx_id", "1", "prefix", "x"))) {
      assertThatThrownBy(() -> CommandRouter.checkArgs(CommandKind.ACTIVE_PROFILE, bad))
          .as(bad.toString())
          .isInstanceOf(ApiException.class);
    }
  }

  @Test
  @DisplayName(
      "T-SV-377d the agent's FAILED reasons not_active and not_found are kept; any other failure"
          + " (and any other command) stays agent_failed")
  void failureCodes() {
    assertThat(
            CommandRouter.failCode(
                CommandKind.ACTIVE_PROFILE, "failed: IllegalStateException: not_active"))
        .isEqualTo("not_active");
    assertThat(
            CommandRouter.failCode(
                CommandKind.ACTIVE_PROFILE, "failed: IllegalStateException: not_found"))
        .isEqualTo("not_found");
    assertThat(
            CommandRouter.failCode(
                CommandKind.ACTIVE_PROFILE, "failed: IllegalArgumentException: invalid arguments"))
        .isEqualTo("agent_failed");
    assertThat(CommandRouter.failCode(CommandKind.THREAD_STACK, "failed: x: not_active"))
        .isEqualTo("agent_failed");
  }
}
