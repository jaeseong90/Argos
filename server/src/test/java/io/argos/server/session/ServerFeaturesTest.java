/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** {@code ServerHello.features} caps (11 §4.2, DSN-11-12, ADR-0011 C-310). */
class ServerFeaturesTest {

  @Test
  @Tag("req:C-310")
  @DisplayName("the announced features keep the 11 §4.2 caps and the known name fits them")
  void announcedListKeepsTheCaps() {
    ServerFeatures.check(ServerFeatures.ANNOUNCED);
    ServerFeatures.check(List.of(ServerFeatures.JDBC_ISSUE_STEP));
    assertThat(ServerFeatures.JDBC_ISSUE_STEP).isEqualTo("jdbc_issue_step");
  }

  @Test
  @Tag("req:C-310")
  @DisplayName("more than 32 names, an empty or 33-byte name and a duplicate are refused")
  void capsAreEnforced() {
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 33; i++) {
      many.add("f" + i);
    }
    assertThatThrownBy(() -> ServerFeatures.check(many)).isInstanceOf(IllegalStateException.class);
    ServerFeatures.check(many.subList(0, 32));
    assertThatThrownBy(() -> ServerFeatures.check(List.of("")))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> ServerFeatures.check(List.of("x".repeat(33))))
        .isInstanceOf(IllegalStateException.class);
    ServerFeatures.check(List.of("x".repeat(32)));
    assertThatThrownBy(() -> ServerFeatures.check(List.of("a", "a")))
        .isInstanceOf(IllegalStateException.class);
  }
}
