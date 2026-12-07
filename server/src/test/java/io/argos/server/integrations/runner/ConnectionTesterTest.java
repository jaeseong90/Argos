/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.items.ConnectionItem;
import io.argos.server.integrations.jdbc.DriverSupport;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.testing.auth.MutableClock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-145: the dry connection test (ADR-0011 C-295 (4)): steps, server version, driver and its
 * support of that version, placement warnings; and the version parsing of the {@code connection}
 * item over the supported range (PostgreSQL 9.6, MySQL 5.6, SQL Server 2012, Oracle 11g).
 */
@Tag("req:C-295")
class ConnectionTesterTest {

  private final MutableClock clock = new MutableClock();
  private final RunnerFakes.FakeConnector connector = new RunnerFakes.FakeConnector();

  private static TargetSpec spec(String host) {
    return new TargetSpec(
        Vendor.POSTGRESQL, host, 5432, null, null, "mon", TlsMode.VERIFY_FULL, null, null);
  }

  @Test
  @DisplayName(
      "T-SV-145a success: driver, connect and version steps ok, version and driver support")
  void success() {
    ConnectionTester.Report r =
        new ConnectionTester(connector, clock).test(spec("db1"), "pw", Placement.SELF_HOSTED, null);
    assertThat(r.status()).isEqualTo(ConnectionTester.StepStatus.OK);
    assertThat(r.steps())
        .extracting(ConnectionTester.Step::step)
        .containsExactly("driver", "connect", "version");
    assertThat(r.serverVersion()).isEqualTo("16.4");
    assertThat(r.driverId()).isEqualTo("shipped");
    assertThat(r.driverSupport()).isEqualTo(DriverSupport.Support.SUPPORTED);
    assertThat(connector.sessions.get(0).closed).as("closed after the test").isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-145b failures: a missing driver fails the driver step; a refused login fails the"
          + " connect step with reason, hint and the scrubbed detail")
  void failures() {
    connector.byHost.put(
        "nodriver",
        s ->
            new FailureClassifier.Failure(
                Reasons.DRIVER_MISSING, Reasons.hint(Reasons.DRIVER_MISSING), null, true));
    connector.byHost.put(
        "badpw",
        s ->
            new FailureClassifier.Failure(
                Reasons.AUTH_FAILED, Reasons.hint(Reasons.AUTH_FAILED), "denied", true));
    ConnectionTester tester = new ConnectionTester(connector, clock);
    ConnectionTester.Report missing =
        tester.test(spec("nodriver"), "pw", Placement.SELF_HOSTED, null);
    assertThat(missing.status()).isEqualTo(ConnectionTester.StepStatus.FAILED);
    assertThat(missing.steps().get(0).status()).isEqualTo(ConnectionTester.StepStatus.FAILED);
    assertThat(missing.steps().get(1).status()).isEqualTo(ConnectionTester.StepStatus.SKIPPED);
    ConnectionTester.Report auth = tester.test(spec("badpw"), "pw", Placement.SELF_HOSTED, null);
    assertThat(auth.reason()).isEqualTo(Reasons.AUTH_FAILED);
    assertThat(auth.hint()).isEqualTo(Reasons.hint(Reasons.AUTH_FAILED));
    assertThat(auth.detail()).isEqualTo("denied");
    assertThat(auth.steps().get(1).status()).isEqualTo(ConnectionTester.StepStatus.FAILED);
  }

  @Test
  @DisplayName(
      "T-SV-145c warnings: an AWS target on a cluster endpoint, refused session settings and an"
          + " unsupported server version")
  void warnings() {
    connector.byHost.put(
        "x.cluster-abc.us-east-1.rds.amazonaws.com",
        s ->
            new RunnerFakes.FakeSession(
                "90500", "shipped", "42.7.14", List.of("SET lock_timeout = '100ms'"), List.of()));
    ConnectionTester.Report r =
        new ConnectionTester(connector, clock)
            .test(
                spec("x.cluster-abc.us-east-1.rds.amazonaws.com"),
                "pw",
                new Placement(Variant.AWS_AURORA, "us-east-1", null, null, null),
                null);
    assertThat(r.warnings()).containsExactly("cluster_endpoint_host");
    assertThat(r.status()).isEqualTo(ConnectionTester.StepStatus.WARNING);
    assertThat(r.refusedSettings()).containsExactly("SET lock_timeout = '100ms'");
    assertThat(r.steps().get(2).reason()).isEqualTo(Reasons.VERSION_UNSUPPORTED);
  }

  @Test
  @DisplayName(
      "T-SV-145d the connection item reads major.minor for every vendor and warns below the"
          + " supported range")
  void versions() {
    Map<String, String> f = new HashMap<>();
    ConnectionItem.putVersion(f, Vendor.POSTGRESQL, "90624", null);
    assertThat(f).containsEntry("version", "9.6");
    ConnectionItem.putVersion(f, Vendor.POSTGRESQL, "170002", null);
    assertThat(f).containsEntry("version", "17.2");
    ConnectionItem.putVersion(f, Vendor.SQLSERVER, "11.0.7001.0", null);
    assertThat(f).containsEntry("version", "11.0");
    ConnectionItem.putVersion(f, Vendor.ORACLE, "11.2.0.4.0", null);
    assertThat(f).containsEntry("version", "11.2");
    ConnectionItem.putVersion(f, Vendor.MYSQL, "5.6.51-log", null);
    assertThat(f).containsEntry("version", "5.6");
    assertThat(ConnectionItem.supported(Vendor.POSTGRESQL, "9.6")).isTrue();
    assertThat(ConnectionItem.supported(Vendor.POSTGRESQL, "9.5")).isFalse();
    assertThat(ConnectionItem.supported(Vendor.MYSQL, "5.6")).isTrue();
    assertThat(ConnectionItem.supported(Vendor.MYSQL, "5.5")).isFalse();
    assertThat(ConnectionItem.supported(Vendor.SQLSERVER, "11.0")).isTrue();
    assertThat(ConnectionItem.supported(Vendor.SQLSERVER, "10.50")).isFalse();
    assertThat(ConnectionItem.supported(Vendor.ORACLE, "11.2")).isTrue();
    assertThat(ConnectionItem.supported(Vendor.ORACLE, "11.1")).isFalse();
    assertThat(ConnectionItem.statement(Vendor.ORACLE).text())
        .doesNotContainIgnoringCase("x$")
        .doesNotContainIgnoringCase("v$")
        .contains("product_component_version");
  }
}
