/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsGateway;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.integrations.aws.CloudWatchTester;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-461r (docs/21 section 5.4, a human check): the access test against a real AWS account and
 * RDS instance, only when the operator gives one in the environment; otherwise skipped with the
 * reason. Automated runs never call AWS (DSN-02-22): the other CloudWatch tests use the fake.
 *
 * <ul>
 *   <li>{@code ARGOS_TEST_AWS_REGION}, {@code ARGOS_TEST_AWS_DB_INSTANCE}
 *   <li>{@code ARGOS_TEST_AWS_ACCESS_KEY_ID} and {@code ARGOS_TEST_AWS_SECRET_ACCESS_KEY}, or
 *       {@code ARGOS_TEST_AWS_AUTH=instance_role} on an EC2 or ECS host
 *   <li>optional {@code ARGOS_TEST_AWS_ROLE_ARN} and {@code ARGOS_TEST_AWS_EXTERNAL_ID}
 *   <li>optional {@code ARGOS_TEST_AWS_PROXY} ({@code http://host:port})
 * </ul>
 */
@Tag("integration")
class RealAwsAccountIT {

  private static final List<String> REQUIRED =
      List.of("ARGOS_TEST_AWS_REGION", "ARGOS_TEST_AWS_DB_INSTANCE");

  private static String env(String name) {
    String v = System.getenv(name);
    return (v == null || v.isBlank()) ? null : v.trim();
  }

  @Test
  @DisplayName(
      "T-SV-461r real account (human check): the four access test steps are ok or warning against"
          + " the operator's RDS instance; skipped without ARGOS_TEST_AWS_*")
  void realAccount() {
    Map<String, String> missing = new TreeMap<>();
    for (String n : REQUIRED) {
      if (env(n) == null) {
        missing.put(n, "unset");
      }
    }
    boolean role = "instance_role".equals(env("ARGOS_TEST_AWS_AUTH"));
    if (!role
        && (env("ARGOS_TEST_AWS_ACCESS_KEY_ID") == null
            || env("ARGOS_TEST_AWS_SECRET_ACCESS_KEY") == null)) {
      missing.put("ARGOS_TEST_AWS_ACCESS_KEY_ID/SECRET_ACCESS_KEY or AUTH=instance_role", "unset");
    }
    Assumptions.assumeTrue(
        missing.isEmpty(),
        "No real AWS account given (a human check, never automated): " + missing.keySet());
    String proxy = env("ARGOS_TEST_AWS_PROXY");
    SdkAwsGatewayFactory factory =
        new SdkAwsGatewayFactory(
            new SdkAwsGatewayFactory.Options(
                Duration.ofSeconds(5),
                Duration.ofSeconds(30),
                Duration.ofSeconds(60),
                proxy == null ? null : URI.create(proxy),
                null));
    Access access =
        new Access(
            env("ARGOS_TEST_AWS_REGION"),
            role ? AwsAuth.INSTANCE_ROLE : AwsAuth.ACCESS_KEY,
            role ? null : env("ARGOS_TEST_AWS_ACCESS_KEY_ID"),
            role ? null : env("ARGOS_TEST_AWS_SECRET_ACCESS_KEY"),
            env("ARGOS_TEST_AWS_ROLE_ARN"),
            env("ARGOS_TEST_AWS_EXTERNAL_ID"));
    CloudWatchTester.Report report;
    try (AwsGateway g = factory.open(access)) {
      report = CloudWatchTester.test(g, env("ARGOS_TEST_AWS_DB_INSTANCE"), Clock.systemUTC());
    }
    System.out.println(
        "[dbm-cloudwatch-real] status="
            + report.status().key()
            + " reason="
            + report.reason()
            + " facts="
            + report.facts().keySet()
            + " ms="
            + report.durationMs());
    assertThat(report.status())
        .as(String.valueOf(report.reason()))
        .isIn(CloudWatchTester.StepStatus.OK, CloudWatchTester.StepStatus.WARNING);
    assertThat(report.facts()).containsKeys("account", "instance_class");
  }
}
