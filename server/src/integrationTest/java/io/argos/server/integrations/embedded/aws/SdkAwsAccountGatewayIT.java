/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway.MetricQuery;
import io.argos.server.integrations.aws.AwsGateway.MetricSeries;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.account.AwsAccountGateway;
import io.argos.server.integrations.aws.account.AwsAccountGateway.Ec2Instance;
import io.argos.server.integrations.aws.account.AwsAccountGateway.Ec2Status;
import io.argos.server.integrations.aws.account.AwsAccountGateway.ListedMetric;
import io.argos.server.integrations.aws.account.AwsAccountGateway.MskBroker;
import io.argos.server.integrations.aws.account.AwsAccountGateway.MskCluster;
import io.argos.server.testing.aws.FakeAwsServer;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-651 (docs/27 section 3.1, SEC-141): the real AWS SDK clients of the account connection (EC2
 * Query XML, MSK REST JSON, CloudWatch RPC v2 CBOR, STS Query XML) against the in-process fake
 * endpoint, which verifies every Signature Version 4 with the right service and region: EC2
 * discovery with a tag filter and status checks with events, MSK clusters and nodes (a cluster ARN
 * in the path), ListMetrics with dimension filters, GetMetricData by dimensions, the denied
 * operation reasons, and no secret on the wire.
 */
@Tag("integration")
@Tag("req:SEC-141")
class SdkAwsAccountGatewayIT {

  private static final String KEY_ID =
      "AKIAFAKEARGOSACCOUNT"; // gitleaks:allow (fake key id of FakeAwsServer)

  private static final String UNKNOWN_KEY_ID =
      "AKIAUNKNOWNARGOSKEY1"; // gitleaks:allow (fake key id)

  private FakeAwsServer fake;
  private String secret;
  private SdkAwsAccountGatewayFactory factory;

  @BeforeEach
  void start() throws Exception {
    byte[] b = new byte[30];
    new SecureRandom().nextBytes(b);
    secret = Base64.getEncoder().encodeToString(b);
    fake = FakeAwsServer.start().user(KEY_ID, secret);
    factory = factory(fake.endpoint());
  }

  @AfterEach
  void stop() {
    if (fake != null) {
      fake.close();
    }
  }

  private static SdkAwsAccountGatewayFactory factory(URI endpoint) {
    return new SdkAwsAccountGatewayFactory(
        new SdkAwsGatewayFactory.Options(
            Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofSeconds(30), null, endpoint));
  }

  private Access keyAccess() {
    return new Access(FakeAwsServer.REGION, AwsAuth.ACCESS_KEY, KEY_ID, secret, null, null);
  }

  @Test
  @DisplayName(
      "T-SV-651a EC2 DescribeInstances with a tag filter and DescribeInstanceStatus with"
          + " IncludeAllInstances: state, type, zone, DNS name, tags, the three checks and the"
          + " events; signed for ec2 in the account's region, the secret never sent")
  void ec2() {
    fake.ec2(
        FakeAwsServer.Ec2Instance.running(
                "i-0a1b2c3d4e5f60001", "m6i.large", Map.of("env", "prod", "Name", "web-1"))
            .checks("impaired", "ok", null)
            .events(
                List.of(
                    new FakeAwsServer.Ec2Event(
                        "system-reboot",
                        Instant.parse("2026-12-20T01:00:00Z"),
                        "scheduled reboot"))));
    fake.ec2(
        FakeAwsServer.Ec2Instance.running("i-0a1b2c3d4e5f60002", "t3.micro", Map.of("env", "dev")));
    fake.ec2(
        FakeAwsServer.Ec2Instance.running("i-0a1b2c3d4e5f60003", "m6i.large", Map.of("env", "prod"))
            .state("stopped"));
    try (AwsAccountGateway g = factory.open(keyAccess())) {
      assertThat(g.callerIdentity().account()).isEqualTo(FakeAwsServer.ACCOUNT);
      List<Ec2Instance> prod = g.describeInstances(Map.of("env", "prod"));
      assertThat(prod)
          .extracting(Ec2Instance::instanceId)
          .containsExactly("i-0a1b2c3d4e5f60001", "i-0a1b2c3d4e5f60003");
      Ec2Instance web = prod.get(0);
      assertThat(web.state()).isEqualTo("running");
      assertThat(web.instanceType()).isEqualTo("m6i.large");
      assertThat(web.availabilityZone()).isEqualTo(FakeAwsServer.REGION + "a");
      assertThat(web.privateDnsName()).endsWith(".compute.internal");
      assertThat(web.launchTime()).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
      assertThat(web.tags()).containsEntry("Name", "web-1").containsEntry("env", "prod");
      assertThat(prod.get(1).state()).isEqualTo("stopped");
      assertThat(g.describeInstances(Map.of())).hasSize(3);

      Map<String, Ec2Status> status =
          g.describeInstanceStatus().stream()
              .collect(Collectors.toMap(Ec2Status::instanceId, s -> s));
      // IncludeAllInstances: the stopped instance is listed too.
      assertThat(status).hasSize(3);
      Ec2Status s = status.get("i-0a1b2c3d4e5f60001");
      assertThat(s.system()).isEqualTo("impaired");
      assertThat(s.instance()).isEqualTo("ok");
      assertThat(s.ebs()).isNull();
      assertThat(s.events()).hasSize(1);
      assertThat(s.events().get(0).code()).isEqualTo("system-reboot");
      assertThat(s.events().get(0).notBefore()).isEqualTo(Instant.parse("2026-12-20T01:00:00Z"));
      assertThat(status.get("i-0a1b2c3d4e5f60003").state()).isEqualTo("stopped");
    }
    assertThat(fake.requests("DescribeInstances"))
        .allSatisfy(
            r -> {
              assertThat(r.signatureValid()).isTrue();
              assertThat(r.service()).isEqualTo("ec2");
              assertThat(r.region()).isEqualTo(FakeAwsServer.REGION);
              assertThat(r.status()).isEqualTo(200);
            });
    assertThat(fake.requests("DescribeInstances").get(0).raw())
        .contains("Filter.1.Name=tag%3Aenv")
        .contains("Filter.1.Value.1=prod");
    assertThat(fake.requests("DescribeInstanceStatus").get(0).raw())
        .contains("IncludeAllInstances=true");
    noSecretOnTheWire();
  }

  @Test
  @DisplayName(
      "T-SV-651b MSK ListClustersV2 (provisioned facts, Serverless type) and ListNodes (broker ids"
          + " by cluster ARN), CloudWatch ListMetrics with a dimension filter and GetMetricData"
          + " by dimensions; signed for kafka and monitoring")
  void msk() {
    FakeAwsServer.MskCluster orders = FakeAwsServer.MskCluster.provisioned("orders", 3);
    fake.msk(orders);
    fake.msk(
        new FakeAwsServer.MskCluster(
            "arn:aws:kafka:"
                + FakeAwsServer.REGION
                + ":"
                + FakeAwsServer.ACCOUNT
                + ":cluster/events/00000000-0000-0000-0000-000000000002-1",
            "events",
            "SERVERLESS",
            "ACTIVE",
            "3.6.0",
            "kafka.m5.large",
            List.of(),
            0));
    fake.listed(
        "AWS/Kafka",
        "EstimatedMaxTimeLag",
        Map.of("Cluster Name", "orders", "Consumer Group", "billing", "Topic", "orders.v1"));
    fake.listed(
        "AWS/Kafka",
        "EstimatedMaxTimeLag",
        Map.of("Cluster Name", "events", "Consumer Group", "audit", "Topic", "events.v1"));
    fake.metric("MessagesInPerSec", Map.of("Cluster Name", "orders", "Broker ID", "2"), 12.5);
    fake.metric("MessagesInPerSec", 1.0);
    try (AwsAccountGateway g = factory.open(keyAccess())) {
      Map<String, MskCluster> clusters =
          g.listClusters().stream().collect(Collectors.toMap(MskCluster::name, c -> c));
      assertThat(clusters).containsOnlyKeys("orders", "events");
      MskCluster c = clusters.get("orders");
      assertThat(c.arn()).isEqualTo(orders.arn());
      assertThat(c.provisioned()).isTrue();
      assertThat(c.state()).isEqualTo("ACTIVE");
      assertThat(c.kafkaVersion()).isEqualTo("3.6.0");
      assertThat(c.brokerInstanceType()).isEqualTo("kafka.m5.large");
      assertThat(c.brokerCount()).isEqualTo(3);
      assertThat(c.storageGib()).isEqualTo(1000);
      assertThat(clusters.get("events").provisioned()).isFalse();

      List<MskBroker> brokers = g.listNodes(orders.arn());
      assertThat(brokers).extracting(MskBroker::brokerId).containsExactly(1, 2, 3);
      assertThat(brokers.get(0).endpoints()).singleElement().asString().startsWith("b-1.orders.");

      List<ListedMetric> lag =
          g.listMetrics("AWS/Kafka", "EstimatedMaxTimeLag", Map.of("Cluster Name", "orders"));
      assertThat(lag)
          .singleElement()
          .satisfies(
              m -> {
                assertThat(m.dimensions())
                    .containsEntry("Consumer Group", "billing")
                    .containsEntry("Topic", "orders.v1");
              });

      Instant end = Instant.now().truncatedTo(ChronoUnit.MINUTES);
      List<MetricSeries> series =
          g.metricData(
              List.of(
                  new MetricQuery(
                      "b2",
                      "AWS/Kafka",
                      "MessagesInPerSec",
                      Map.of("Cluster Name", "orders", "Broker ID", "2"),
                      "Average",
                      60),
                  new MetricQuery(
                      "b1",
                      "AWS/Kafka",
                      "MessagesInPerSec",
                      Map.of("Cluster Name", "orders", "Broker ID", "1"),
                      "Average",
                      60)),
              end.minus(Duration.ofMinutes(10)),
              end);
      Map<String, MetricSeries> byId =
          series.stream().collect(Collectors.toMap(MetricSeries::id, s -> s));
      assertThat(byId.get("b2").values()).isNotEmpty().allMatch(v -> v == 12.5);
      assertThat(byId.get("b1").values()).isNotEmpty().allMatch(v -> v == 1.0);
    }
    Set<String> services =
        fake.requests().stream()
            .filter(r -> !r.operation().equals("GetCallerIdentity"))
            .map(r -> r.operation() + "=" + r.service())
            .collect(Collectors.toSet());
    assertThat(services)
        .contains(
            "ListClustersV2=kafka",
            "ListNodes=kafka",
            "ListMetrics=monitoring",
            "GetMetricData=monitoring");
    assertThat(fake.requests()).allSatisfy(r -> assertThat(r.signatureValid()).isTrue());
    noSecretOnTheWire();
  }

  @Test
  @DisplayName(
      "T-SV-651c a denied EC2 call (UnauthorizedOperation), a denied MSK call (ForbiddenException)"
          + " and a denied ListMetrics (AccessDenied) are aws_access_denied; an unknown key is"
          + " aws_auth_failed")
  void denied() {
    fake.ec2(FakeAwsServer.Ec2Instance.running("i-0a1b2c3d4e5f60001", "m6i.large", Map.of()));
    fake.msk(FakeAwsServer.MskCluster.provisioned("orders", 1));
    fake.deny("DescribeInstanceStatus").deny("ListClustersV2").deny("ListMetrics");
    try (AwsAccountGateway g = factory.open(keyAccess())) {
      assertThat(g.describeInstances(Map.of())).hasSize(1);
      assertThatThrownBy(g::describeInstanceStatus)
          .isInstanceOf(AwsFailure.class)
          .extracting(e -> ((AwsFailure) e).reason())
          .isEqualTo(AwsReasons.ACCESS_DENIED);
      assertThatThrownBy(g::listClusters)
          .isInstanceOf(AwsFailure.class)
          .extracting(e -> ((AwsFailure) e).reason())
          .isEqualTo(AwsReasons.ACCESS_DENIED);
      assertThatThrownBy(() -> g.listMetrics("AWS/Kafka", "EstimatedMaxTimeLag", Map.of()))
          .isInstanceOf(AwsFailure.class)
          .extracting(e -> ((AwsFailure) e).reason())
          .isEqualTo(AwsReasons.ACCESS_DENIED);
    }
    assertThat(fake.requests("DescribeInstanceStatus").get(0).status()).isEqualTo(403);
    Access unknown =
        new Access(FakeAwsServer.REGION, AwsAuth.ACCESS_KEY, UNKNOWN_KEY_ID, secret, null, null);
    try (AwsAccountGateway g = factory.open(unknown)) {
      assertThatThrownBy(g::callerIdentity)
          .isInstanceOf(AwsFailure.class)
          .extracting(e -> ((AwsFailure) e).reason())
          .isEqualTo(AwsReasons.AUTH_FAILED);
    }
    noSecretOnTheWire();
  }

  @Test
  @Tag("req:C-347")
  @DisplayName(
      "T-SV-973 (C-347) DescribeInstances answers Monitoring.State (detailed monitoring on or"
          + " off); ListMetrics with a name-only dimension filter (any value) and RecentlyActive"
          + " PT3H finds the CloudWatch agent's series of every path; an endpoint override that"
          + " is not the service's AWS name is refused when the clients open (no request made)")
  void depth() {
    fake.ec2(FakeAwsServer.Ec2Instance.running("i-0a1b2c3d4e5f60011", "m6i.large", Map.of()));
    fake.ec2(FakeAwsServer.Ec2Instance.running("i-0a1b2c3d4e5f60012", "m6i.large", Map.of()));
    fake.detailedMonitoring("i-0a1b2c3d4e5f60011");
    fake.listed(
        "CWAgent", "disk_used_percent", Map.of("InstanceId", "i-0a1b2c3d4e5f60011", "path", "/"));
    fake.listed(
        "CWAgent",
        "disk_used_percent",
        Map.of("InstanceId", "i-0a1b2c3d4e5f60011", "path", "/data"));
    fake.listed("CWAgent", "disk_used_percent", Map.of("host", "ip-10-0-0-9"));
    try (AwsAccountGateway g = factory.open(keyAccess())) {
      Map<String, Boolean> detailed =
          g.describeInstances(Map.of()).stream()
              .collect(Collectors.toMap(Ec2Instance::instanceId, Ec2Instance::detailedMonitoring));
      assertThat(detailed)
          .containsEntry("i-0a1b2c3d4e5f60011", true)
          .containsEntry("i-0a1b2c3d4e5f60012", false);
      List<ListedMetric> disks =
          g.listMetrics(
              "CWAgent",
              "disk_used_percent",
              Map.of("InstanceId", AwsAccountGateway.ANY_VALUE),
              true);
      assertThat(disks)
          .extracting(m -> m.dimensions().get("path"))
          .containsExactlyInAnyOrder("/", "/data");
    }
    assertThat(fake.listMetricsCalls()).contains("CWAgent/disk_used_percent recent");

    // Without the development test endpoint the overrides are checked again when the clients open.
    int before = fake.requests().size();
    SdkAwsAccountGatewayFactory real = factory(null);
    assertThatThrownBy(
            () -> real.open(keyAccess(), Map.of("sts", "https://sts.evil.example")).close())
        .isInstanceOf(AwsFailure.class)
        .extracting(e -> ((AwsFailure) e).reason())
        .isEqualTo(AwsReasons.CONFIGURATION);
    assertThatThrownBy(
            () ->
                real.open(
                        keyAccess(),
                        Map.of(
                            "monitoring", "https://abc.execute-api.ap-northeast-2.amazonaws.com"))
                    .close())
        .isInstanceOf(AwsFailure.class);
    // An allowed override opens (nothing is called until a request).
    real.open(
            keyAccess(),
            Map.of(
                "monitoring",
                "https://vpce-0a1b2c3d.monitoring." + FakeAwsServer.REGION + ".vpce.amazonaws.com"))
        .close();
    assertThat(fake.requests()).hasSize(before);
    noSecretOnTheWire();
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
}
