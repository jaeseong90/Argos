/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.collector.api.TokenHash;
import io.argos.server.hostagent.otlp.HostTokenAuthInterceptorAccess;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Host tokens (ADR-0011 C-336, SEC-142): shape, display prefix and the bearer header. */
class HostTokensTest {

  @Test
  @DisplayName(
      "T-SV-679a: a host token is argos_h_ and 43 URL-safe characters, never an application"
          + " token's shape; the display prefix is 16 characters, anything else is masked")
  void shape() {
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < 1_000; i++) {
      String token = HostTokens.generate();
      assertThat(token).startsWith("argos_h_").hasSize(HostTokens.LENGTH);
      assertThat(HostTokens.isWellFormed(token)).isTrue();
      assertThat(TokenHash.isWellFormed(token)).as("not an application token").isFalse();
      assertThat(HostTokens.displayPrefix(token)).isEqualTo(token.substring(0, 16));
      seen.add(token);
    }
    assertThat(seen).hasSize(1_000);
    String app = "argos_" + "A".repeat(HostTokens.LENGTH - 6);
    assertThat(HostTokens.isWellFormed(app)).isFalse();
    assertThat(HostTokens.isWellFormed(null)).isFalse();
    assertThat(HostTokens.isWellFormed("argos_h_" + "A".repeat(42) + "=")).isFalse();
    assertThat(HostTokens.displayPrefix("argos_h_short")).isEqualTo(HostTokens.MASKED);
    assertThat(HostTokens.hash(HostTokens.generate()))
        .isNotEqualTo(HostTokens.hash(HostTokens.generate()));
  }

  @Test
  @DisplayName(
      "T-SV-679b: the authorization header is 'Bearer <token>' (scheme in any case, spaces"
          + " trimmed); anything else carries no token")
  void bearer() {
    String token = HostTokens.generate();
    assertThat(HostTokenAuthInterceptorAccess.bearer("Bearer " + token)).isEqualTo(token);
    assertThat(HostTokenAuthInterceptorAccess.bearer("  bearer   " + token + " ")).isEqualTo(token);
    assertThat(HostTokenAuthInterceptorAccess.bearer("BEARER " + token)).isEqualTo(token);
    assertThat(HostTokenAuthInterceptorAccess.bearer(token)).isNull();
    assertThat(HostTokenAuthInterceptorAccess.bearer("Basic " + token)).isNull();
    assertThat(HostTokenAuthInterceptorAccess.bearer("Bearer ")).isNull();
    assertThat(HostTokenAuthInterceptorAccess.bearer(null)).isNull();
  }
}
