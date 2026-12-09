/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway;
import io.argos.server.integrations.aws.AwsGateway.DbInstanceInfo;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import io.argos.server.integrations.aws.AwsGateway.RdsEvent;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.testing.aws.FakeAwsServer;
import io.argos.server.testing.aws.FakeAwsServer.DbInstance;
import io.argos.server.testing.aws.FakeAwsServer.Event;
import io.argos.server.testing.aws.FakeAwsServer.Fault;
import java.net.ServerSocket;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-461 to T-SV-463 (docs/21 section 5.4): the real AWS SDK clients (URL connection HTTP client,
 * Smithy RPC v2 CBOR for CloudWatch, AWS Query for RDS and STS) against the in-process fake
 * endpoint, which verifies every Signature Version 4: the protocol round trips and paging, the
 * region and service of every signature, retries of throttling, the error reasons, AssumeRole with
 * an external id and expired session credentials. No request leaves 127.0.0.1 and no request
 * carries the secret access key.
 */
@Tag("integration")
@Tag("req:SEC-100")
class SdkAwsGatewayIT {

  private static final String KEY_ID = "AKIAFAKEARGOSEXAMPLE";
  private static final String ROLE = "arn:aws:iam::210987654321:role/argos-cloudwatch";

  private FakeAwsServer fake;
  private String secret;
  private SdkAwsGatewayFactory factory;

  @BeforeEach
  void start() throws Exception {
    byte[] b = new byte[30];
    new SecureRandom().nextBytes(b);
    secret = Base64.getEncoder().encodeToString(b);
    fake = FakeAwsServer.start().user(KEY_ID, secret);
    fake.instance(DbInstance.rdsPostgres("orders-1"));
    fake.instance(DbInstance.auroraPostgres("billing-a", "billing"));
    fake.instance(DbInstance.auroraPostgres("billing-b", "billing"));
    fake.metric("CPUUtilization", 37.5).metric("FreeableMemory", 1.5e9);
    factory = factory(fake.endpoint());
  }

  @AfterEach
  void stop() {
    if (fake != null) {
      fake.close();
    }
  }

  private static SdkAwsGatewayFactory factory(URI endpoint) {
    return new SdkAwsGatewayFactory(
        new SdkAwsGatewayFactory.Options(
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(30), null, endpoint));
  }

  private Access keyAccess() {
    return new Access(FakeAwsServer.REGION, AwsAuth.ACCESS_KEY, KEY_ID, secret, null, null);
  }

  private static MetricQuery cpu(String id, String instance) {
    return new MetricQuery(
        id, "AWS/RDS", "CPUUtilization", Map.of("DBInstanceIdentifier", instance), "Average", 60);
  }

  private void noSecretOnTheWire() {
    assertThat(fake.requests()).isNotEmpty();
    assertThat(fake.requests())
        .allSatisfy(
            r -> {
              assertThat(r.raw()).doesNotContain(secret);
              assertThat(r.host()).startsWith("127.0.0.1:");
            });
  }

  @Test
  @DisplayName(
      "T-SV-461 protocols: caller identity, DescribeDBInstances and DescribeDBClusters (Query XML),"
          + " GetMetricData (RPC v2 CBOR) with paging, DescribeEvents; every request SigV4-signed"
          + " for the target's region with the right service, the secret never sent")
  void protocols() {
    fake.pageSize(4);
    Instant now = Instant.now();
    fake.event(
        new Event(
            "orders-1",
            "db-instance",
            now.minus(Duration.ofMinutes(10)).truncatedTo(ChronoUnit.SECONDS),
            List.of("failover"),
            "Multi-AZ instance failover started."));
    try (AwsGateway g = factory.open(keyAccess())) {
      AwsGateway.CallerIdentity who = g.callerIdentity();
      assertThat(who.account()).isEqualTo(FakeAwsServer.ACCOUNT);
      assertThat(who.arn()).endsWith(":user/argos-monitoring");

      DbInstanceInfo i = g.describeInstance("orders-1");
      assertThat(i).isNotNull();
      assertThat(i.instanceClass()).isEqualTo("db.m6g.large");
      assertThat(i.engine()).isEqualTo("postgres");
      assertThat(i.allocatedStorageGib()).isEqualTo(100);
      assertThat(i.maxAllocatedStorageGib()).isEqualTo(200);
      assertThat(i.multiAz()).isTrue();
      assertThat(i.aurora()).isFalse();
      assertThat(g.describeInstance("missing-db")).isNull();

      AwsGateway.DbClusterInfo c = g.describeCluster("billing");
      assertThat(c).isNotNull();
      assertThat(c.members())
          .extracting(AwsGateway.ClusterMember::identifier)
          .containsExactly("billing-a", "billing-b");
      assertThat(c.writer()).isEqualTo("billing-a");
      assertThat(g.describeCluster("nope")).isNull();

      Instant end = now.truncatedTo(ChronoUnit.MINUTES);
      Instant start = end.minus(Duration.ofMinutes(15));
      List<MetricSeries> s =
          g.metricData(
              List.of(
                  cpu("m0", "orders-1"),
                  new MetricQuery(
                      "m1",
                      "AWS/RDS",
                      "FreeableMemory",
                      Map.of("DBInstanceIdentifier", "orders-1"),
                      "Average",
                      60),
                  new MetricQuery(
                      "m2",
                      "AWS/RDS",
                      "DiskQueueDepth",
                      Map.of("DBInstanceIdentifier", "orders-1"),
                      "Average",
                      60)),
              start,
              end);
      assertThat(s).extracting(MetricSeries::id).containsExactlyInAnyOrder("m0", "m1", "m2");
      MetricSeries cpu = s.stream().filter(x -> x.id().equals("m0")).findFirst().orElseThrow();
      // Every minute of the window [start, end): the fake's newest minute is one behind the clock,
      // so the window's last minute (end - 1 min) is there. 15 points over four pages (4 each,
      // newest first on the wire), ascending after the gateway.
      assertThat(cpu.timestamps()).hasSize(15).isSorted();
      assertThat(cpu.values()).containsOnly(37.5);
      assertThat(cpu.timestamps().get(0)).isEqualTo(start);
      assertThat(s.stream().filter(x -> x.id().equals("m2")).findFirst().orElseThrow().values())
          .isEmpty();
      assertThat(fake.requests("GetMetricData")).hasSize(4);
      assertThat(fake.metricsRequested()).isEqualTo(12);

      List<RdsEvent> events =
          g.events("orders-1", "db-instance", now.minus(Duration.ofHours(1)), now, 100);
      assertThat(events)
          .singleElement()
          .satisfies(
              e -> {
                assertThat(e.categories()).containsExactly("failover");
                assertThat(e.message()).startsWith("Multi-AZ");
                assertThat(e.sourceType()).isEqualTo("db-instance");
              });
    }
    assertThat(fake.requests())
        .allSatisfy(
            r -> {
              assertThat(r.signatureValid()).as(r.operation()).isTrue();
              assertThat(r.region()).isEqualTo(FakeAwsServer.REGION);
              assertThat(r.accessKeyId()).isEqualTo(KEY_ID);
            });
    assertThat(fake.requests("GetMetricData"))
        .allSatisfy(r -> assertThat(r.service()).isEqualTo("monitoring"));
    assertThat(fake.requests("DescribeDBInstances"))
        .allSatisfy(r -> assertThat(r.service()).isEqualTo("rds"));
    assertThat(fake.requests("GetCallerIdentity"))
        .allSatisfy(r -> assertThat(r.service()).isEqualTo("sts"));
    noSecretOnTheWire();
  }

  @Test
  @DisplayName(
      "T-SV-462 errors: throttling is retried by the SDK (three attempts) and then"
          + " aws_throttled; denied, invalid key, wrong secret, server errors and an unreachable"
          + " endpoint map to their reasons with the operation and AWS code only")
  void errors() throws Exception {
    Instant end = Instant.now().truncatedTo(ChronoUnit.MINUTES);
    Instant start = end.minus(Duration.ofMinutes(5));
    try (AwsGateway g = factory.open(keyAccess())) {
      fake.fail("GetMetricData", Fault.THROTTLING, 1);
      assertThat(g.metricData(List.of(cpu("m0", "orders-1")), start, end)).hasSize(1);
      assertThat(fake.requests("GetMetricData")).hasSize(2);

      fake.clearRequests();
      fake.fail("GetMetricData", Fault.THROTTLING, 3);
      assertThatThrownBy(() -> g.metricData(List.of(cpu("m0", "orders-1")), start, end))
          .isInstanceOfSatisfying(
              AwsFailure.class,
              f -> {
                assertThat(f.reason()).isEqualTo(AwsReasons.THROTTLED);
                assertThat(f.detail()).startsWith("GetMetricData:").contains("Throttling");
              });
      assertThat(fake.requests("GetMetricData")).hasSize(3);

      fake.deny("DescribeEvents");
      assertThatThrownBy(() -> g.events("orders-1", "db-instance", start, end, 20))
          .isInstanceOfSatisfying(
              AwsFailure.class,
              f -> {
                assertThat(f.reason()).isEqualTo(AwsReasons.ACCESS_DENIED);
                assertThat(f.detail()).startsWith("DescribeEvents:").contains("AccessDenied");
              });
      fake.allow("DescribeEvents");

      fake.fail("DescribeDBInstances", Fault.INTERNAL, 3);
      assertThatThrownBy(() -> g.describeInstance("orders-1"))
          .isInstanceOfSatisfying(
              AwsFailure.class, f -> assertThat(f.reason()).isEqualTo(AwsReasons.SERVICE_ERROR));
    }

    Access wrongSecret =
        new Access(FakeAwsServer.REGION, AwsAuth.ACCESS_KEY, KEY_ID, "x".repeat(40), null, null);
    try (AwsGateway g = factory.open(wrongSecret)) {
      assertThatThrownBy(g::callerIdentity)
          .isInstanceOfSatisfying(
              AwsFailure.class, f -> assertThat(f.reason()).isEqualTo(AwsReasons.AUTH_FAILED));
    }
    fake.disable(KEY_ID);
    try (AwsGateway g = factory.open(keyAccess())) {
      assertThatThrownBy(() -> g.describeInstance("orders-1"))
          .isInstanceOfSatisfying(
              AwsFailure.class,
              f -> {
                assertThat(f.reason()).isEqualTo(AwsReasons.AUTH_FAILED);
                assertThat(f.detail()).contains("InvalidClientTokenId").doesNotContain(KEY_ID);
              });
    }

    int closed;
    try (ServerSocket s = new ServerSocket(0)) {
      closed = s.getLocalPort();
    }
    try (AwsGateway g = factory(URI.create("http://127.0.0.1:" + closed)).open(keyAccess())) {
      assertThatThrownBy(g::callerIdentity)
          .isInstanceOfSatisfying(
              AwsFailure.class,
              f -> assertThat(f.reason()).isEqualTo(AwsReasons.REGION_UNREACHABLE));
    }
    noSecretOnTheWire();
  }

  @Test
  @DisplayName(
      "T-SV-463 AssumeRole with an external id: session credentials sign CloudWatch and RDS calls"
          + " (session token sent); a wrong external id is aws_assume_role_failed; expired session"
          + " credentials are aws_credentials_expired and a new gateway assumes the role again")
  void assumeRole() {
    fake.role(ROLE, "argos-ext-7f3a");
    Access good =
        new Access(
            FakeAwsServer.REGION, AwsAuth.ACCESS_KEY, KEY_ID, secret, ROLE, "argos-ext-7f3a");
    Instant end = Instant.now().truncatedTo(ChronoUnit.MINUTES);
    Instant start = end.minus(Duration.ofMinutes(5));
    try (AwsGateway g = factory.open(good)) {
      assertThat(g.callerIdentity().arn())
          .isEqualTo("arn:aws:sts::210987654321:assumed-role/argos-cloudwatch/argos-cloudwatch");
      assertThat(g.metricData(List.of(cpu("m0", "orders-1")), start, end)).hasSize(1);
      assertThat(fake.requests("AssumeRole"))
          .singleElement()
          .satisfies(r -> assertThat(r.accessKeyId()).isEqualTo(KEY_ID));
      assertThat(fake.requests("GetMetricData"))
          .singleElement()
          .satisfies(
              r -> {
                assertThat(r.accessKeyId()).startsWith("ASIA");
                assertThat(r.raw()).contains("x-amz-security-token");
              });
      fake.expireSessions();
      assertThatThrownBy(() -> g.metricData(List.of(cpu("m0", "orders-1")), start, end))
          .isInstanceOfSatisfying(
              AwsFailure.class,
              f -> assertThat(f.reason()).isEqualTo(AwsReasons.CREDENTIALS_EXPIRED));
    }
    try (AwsGateway again = factory.open(good)) {
      assertThat(again.metricData(List.of(cpu("m0", "orders-1")), start, end)).hasSize(1);
    }
    assertThat(fake.requests("AssumeRole")).hasSize(2);

    Access wrong =
        new Access(FakeAwsServer.REGION, AwsAuth.ACCESS_KEY, KEY_ID, secret, ROLE, "other-id");
    try (AwsGateway g = factory.open(wrong)) {
      assertThatThrownBy(g::callerIdentity)
          .isInstanceOfSatisfying(
              AwsFailure.class,
              f -> assertThat(f.reason()).isEqualTo(AwsReasons.ASSUME_ROLE_FAILED));
    }
    noSecretOnTheWire();
  }
}
