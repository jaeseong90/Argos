/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.kafka.KafkaFakes.FakeAdmin;
import io.argos.server.integrations.kafka.KafkaTester.StepStatus;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** T-SV-624 (docs/27 section 3.2.1): the connection test of a Kafka cluster, step by step. */
@Tag("req:C-335")
class KafkaTesterTest {

  private final KafkaFakes.MutableClock clock =
      new KafkaFakes.MutableClock(Instant.parse("2026-12-13T09:00:00Z"));

  @Test
  @DisplayName(
      "T-SV-624a a reachable cluster: connect, topics, offsets, groups and configs are ok with"
          + " cluster id, broker, topic and group counts")
  void ok() {
    FakeAdmin admin = new FakeAdmin().topic("orders", 3);
    admin.group("billing");
    admin.minIsr.put("orders", 2);
    KafkaTester.Report r = KafkaTester.test(admin, clock);
    assertThat(r.status()).isEqualTo(StepStatus.OK);
    assertThat(r.steps())
        .extracting(KafkaTester.Step::id)
        .containsExactly("connect", "topics", "offsets", "groups", "configs");
    assertThat(r.steps()).allMatch(s -> s.status() == StepStatus.OK);
    assertThat(r.facts())
        .containsEntry("cluster_id", "fake-cluster-id-1")
        .containsEntry("brokers", "3")
        .containsEntry("topics", "1")
        .containsEntry("groups", "1");
  }

  @Test
  @DisplayName(
      "T-SV-624b an unreachable cluster fails at connect with its hint and skips the rest; missing"
          + " group or config permission is a warning")
  void failures() {
    FakeAdmin down = new FakeAdmin();
    down.describeFailure =
        new KafkaFailure(KafkaReasons.AUTH_FAILED, "SaslAuthenticationException");
    KafkaTester.Report r = KafkaTester.test(down, clock);
    assertThat(r.status()).isEqualTo(StepStatus.FAILED);
    assertThat(r.reason()).isEqualTo(KafkaReasons.AUTH_FAILED);
    assertThat(r.hint()).isNotBlank();
    assertThat(r.steps().subList(1, r.steps().size()))
        .allMatch(s -> s.status() == StepStatus.SKIPPED);

    FakeAdmin partial = new FakeAdmin().topic("orders", 1);
    partial.groupsFailure = new KafkaFailure(KafkaReasons.NOT_AUTHORIZED, "GroupAuthorization");
    KafkaTester.Report w = KafkaTester.test(partial, clock);
    assertThat(w.status()).isEqualTo(StepStatus.WARNING);
    assertThat(w.reason()).isEqualTo(KafkaReasons.GROUPS_NOT_AUTHORIZED);
  }
}
