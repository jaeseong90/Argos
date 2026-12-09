/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.transport;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** {@code ServerHello.features} on the agent (11 §4.2, DSN-11-12, ADR-0011 C-310). */
class ServerFeaturesTest {

  @Test
  @Tag("req:C-310")
  @DisplayName("an older server (no features) announces nothing; jdbc_issue_step sets its bit")
  void knownNameSetsItsBit() {
    assertThat(AgentSession.featureBits(Collections.<String>emptyList())).isZero();
    assertThat(AgentSession.featureBits(Collections.singletonList("jdbc_issue_step")))
        .isEqualTo(AgentSession.JDBC_ISSUE_STEP);
  }

  @Test
  @Tag("req:C-310")
  @DisplayName("unknown, over-long and names after the 32nd are ignored")
  void unknownAndExcessNamesAreIgnored() {
    assertThat(AgentSession.featureBits(Arrays.asList("future_feature", "JDBC_ISSUE_STEP", "")))
        .isZero();
    List<String> many = new ArrayList<String>();
    for (int i = 0; i < AgentSession.MAX_FEATURES; i++) {
      many.add("f" + i);
    }
    many.add(AgentSession.FEATURE_JDBC_ISSUE_STEP);
    assertThat(AgentSession.featureBits(many)).as("33rd name").isZero();
    many.set(0, AgentSession.FEATURE_JDBC_ISSUE_STEP);
    assertThat(AgentSession.featureBits(many)).isEqualTo(AgentSession.JDBC_ISSUE_STEP);
  }
}
