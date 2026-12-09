/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.aws.AwsFakes.ManualClock;
import io.argos.server.integrations.aws.AwsFakes.StubGateway;
import io.argos.server.integrations.aws.CloudWatchTester.Report;
import io.argos.server.integrations.aws.CloudWatchTester.Step;
import io.argos.server.integrations.aws.CloudWatchTester.StepStatus;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** T-SV-459 (docs/21 section 5.4): the CloudWatch access test of the registration form. */
class CloudWatchTesterTest {

  private final ManualClock clock = new ManualClock(Instant.parse("2026-12-09T10:00:30Z"));

  @Test
  @DisplayName(
      "T-SV-459a all four steps ok: the caller's account and ARN, the instance facts, CPU points"
          + " of 15 minutes, the events")
  void ok() {
    StubGateway g = new StubGateway();
    g.instances.put("orders-1", AwsFakes.rdsInstance("orders-1"));
    g.values.put("CPUUtilization", 5.0);
    Report r = CloudWatchTester.test(g, "orders-1", clock);
    assertThat(r.status()).isEqualTo(StepStatus.OK);
    assertThat(r.reason()).isNull();
    assertThat(r.steps())
        .extracting(Step::id)
        .containsExactly("credentials", "instance", "metrics", "events");
    assertThat(r.steps()).allSatisfy(s -> assertThat(s.status()).isEqualTo(StepStatus.OK));
    assertThat(r.facts())
        .containsEntry("account", "123456789012")
        .containsEntry("instance_class", "db.m6g.large")
        .containsEntry("cpu_points_15m", "15");
  }

  @Test
  @DisplayName(
      "T-SV-459b failed credentials skip the other steps; a denied DescribeEvents or no data is a"
          + " warning; a missing instance fails")
  void failures() {
    StubGateway g = new StubGateway();
    g.fail.add("GetCallerIdentity");
    g.failReason = AwsReasons.AUTH_FAILED;
    Report auth = CloudWatchTester.test(g, "orders-1", clock);
    assertThat(auth.status()).isEqualTo(StepStatus.FAILED);
    assertThat(auth.reason()).isEqualTo(AwsReasons.AUTH_FAILED);
    assertThat(auth.hint()).isNotBlank();
    assertThat(auth.steps())
        .extracting(Step::status)
        .containsExactly(
            StepStatus.FAILED, StepStatus.SKIPPED, StepStatus.SKIPPED, StepStatus.SKIPPED);

    g.fail.clear();
    g.failReason = AwsReasons.ACCESS_DENIED;
    g.fail.add("DescribeEvents");
    g.instances.put("orders-1", AwsFakes.rdsInstance("orders-1"));
    Report warn = CloudWatchTester.test(g, "orders-1", clock);
    assertThat(warn.status()).isEqualTo(StepStatus.WARNING);
    // No CPU data comes first.
    assertThat(warn.reason()).isEqualTo(AwsReasons.NO_DATA);
    assertThat(warn.steps().get(3).status()).isEqualTo(StepStatus.WARNING);
    assertThat(warn.steps().get(3).reason()).isEqualTo(AwsReasons.ACCESS_DENIED);

    g.instances.clear();
    Report missing = CloudWatchTester.test(g, "orders-1", clock);
    assertThat(missing.status()).isEqualTo(StepStatus.FAILED);
    assertThat(missing.reason()).isEqualTo(AwsReasons.INSTANCE_NOT_FOUND);
    assertThat(CloudWatchTester.failed(AwsReasons.CONFIGURATION, "x").steps()).hasSize(1);
  }
}
