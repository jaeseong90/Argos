/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.AlertRuleService;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.templates.AwsTemplates;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.aws.account.AwsAccountRunner;
import io.argos.server.metricstore.api.Aggregation;
import io.argos.server.metricstore.api.MetricQuery;
import io.argos.server.metricstore.api.MetricQueryResult;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.aws.FakeAwsServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * T-SV-649, T-SV-650, T-SV-653, T-SV-654, T-SV-658 and T-SV-659 (docs/27 sections 2 to 4, ADR-0011
 * C-334, SEC-141): the AWS account connection end to end on the real server (PostgreSQL,
 * ClickHouse) with every AWS call sent to the in-process fake ({@code argos.testing.aws-endpoint}).
 * Validation, the connection test with the IAM action of a denied call, the write-only secret
 * (never in an answer, an audit row, a column in clear or the server log), EC2 discovery with a tag
 * filter and the status checks as metrics, the team tag, MSK cluster, broker and consumer group
 * entities with lag metrics, the EC2 and MSK views and who sees them, the cost cap on save (with
 * the inline discovery of a new connection) and at run time (trimmed requests), a terminated
 * instance, and an impaired instance's alert declaring an incident for the team its tag names.
 */
@Tag("integration")
@Tag("req:SEC-141")
@Tag("req:C-334")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AwsAccountsApiIT {

  static final String BASE = "/api/v1/admin/aws-accounts";
  static final String EC2 = "/api/v1/aws/ec2/instances";
  private static final String KEY_ID = "AKIA0FAKEARGOSAWS001";
  private static final String WEB1 = "i-0aa00000000000001";
  private static final String WEB2 = "i-0aa00000000000002";
  private static final String DEV1 = "i-0aa00000000000003";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient member;
  private static ApiTestClient outsider;
  private static FakeAwsServer fake;
  private static FakeAwsServer.MskCluster orders;
  private static String secret;
  private static String teamName;
  private static UUID team;
  private static String accountId;
  private static long web1;
  private static long logOffset;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    logOffset = IntegrationLogs.offset();
    byte[] b = new byte[30];
    new SecureRandom().nextBytes(b);
    secret = Base64.getEncoder().encodeToString(b);
    teamName = "payments-" + UUID.randomUUID().toString().substring(0, 8);
    fake = FakeAwsServer.start().user(KEY_ID, secret);
    fake.ec2(
        FakeAwsServer.Ec2Instance.running(
                WEB1, "m6i.large", Map.of("env", "prod", "Name", "web-1", "team", teamName))
            .checks("impaired", "ok", "ok"));
    fake.ec2(FakeAwsServer.Ec2Instance.running(WEB2, "t3.micro", Map.of("env", "prod")));
    fake.ec2(FakeAwsServer.Ec2Instance.running(DEV1, "m6i.large", Map.of("env", "dev")));
    orders = FakeAwsServer.MskCluster.provisioned("orders", 2);
    fake.msk(orders);
    fake.listed(
        "AWS/Kafka",
        "EstimatedMaxTimeLag",
        Map.of("Cluster Name", "orders", "Consumer Group", "billing", "Topic", "orders.v1"));
    fake.metric("EstimatedMaxTimeLag", 420.0)
        .metric("MaxOffsetLag", 1200.0)
        .metric("CPUUtilization", 42.0)
        .metric("OfflinePartitionsCount", 0.0);
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.alert.group-window", "1s");
    p.put("argos.testing.aws-endpoint", fake.endpoint().toString());
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    TestUsers.TestUser m = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    TestUsers.TestUser o = users.create(Role.VIEWER, x -> x.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", m.id());
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", o.id());
    team = UUID.randomUUID();
    sql("INSERT INTO argos.teams (id, name) VALUES (?, ?)", team, teamName);
    sql("INSERT INTO argos.team_members (team_id, user_id) VALUES (?, ?)", team, m.id());
    member = login(m);
    outsider = login(o);
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      String log = IntegrationLogs.since(logOffset);
      assertThat(log).as("server log").doesNotContain(secret).doesNotContain(KEY_ID);
      if (fake != null) {
        assertThat(fake.requests())
            .as("every request to the registered region, signed, none with the secret")
            .allSatisfy(
                r -> {
                  assertThat(r.region()).isEqualTo(FakeAwsServer.REGION);
                  assertThat(r.raw()).doesNotContain(secret);
                });
      }
    } finally {
      if (fake != null) {
        fake.close();
      }
      if (server != null) {
        server.close();
      }
      if (env != null) {
        env.close();
      }
    }
  }

  private static ApiTestClient login(TestUsers.TestUser user) {
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static void sql(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static List<String> column(String statement, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<String> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
      return out;
    }
  }

  private static Map<String, Object> body(String name, String key) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", name);
    b.put("auth", "access_key");
    b.put("access_key_id", KEY_ID);
    if (key != null) {
      b.put("secret_access_key", key);
    }
    b.put("regions", List.of(FakeAwsServer.REGION));
    b.put("services", List.of("ec2", "msk"));
    b.put("ec2_tag_filters", Map.of("env", "prod"));
    b.put("env_tag", "env");
    b.put("team_tag", "team");
    b.put("flow_watch_clusters", List.of("orders"));
    return b;
  }

  private static void noSecret(ApiResponse r) {
    assertThat(r.body()).as(r.path()).doesNotContain(secret).doesNotContain(KEY_ID);
  }

  private static JsonNode data(ApiResponse r, int status) {
    assertThat(r.status()).as(r.toString()).isEqualTo(status);
    return r.json().path("data");
  }

  private static JsonNode step(JsonNode result, String item) {
    for (JsonNode s : result.path("steps")) {
      if (item.equals(s.path("item").asString())) {
        return s;
      }
    }
    throw new AssertionError("no step " + item + " in " + result);
  }

  private static JsonNode instance(ApiTestClient client, String instanceId) {
    for (JsonNode i : data(client.get(EC2 + "?account=" + accountId), 200)) {
      if (instanceId.equals(i.path("instance_id").asString())) {
        return i;
      }
    }
    return null;
  }

  private static List<MetricQueryResult.Series> series(
      String metric, Map<String, List<String>> filters, List<String> groupBy) {
    Instant now = Instant.now();
    return server
        .bean(MetricQueryService.class)
        .query(
            new MetricQuery(
                metric,
                filters,
                Aggregation.LAST,
                Aggregation.MAX,
                groupBy,
                now.minus(Duration.ofMinutes(30)),
                now.plusSeconds(60),
                null),
            null)
        .series()
        .stream()
        .filter(s -> s.values().stream().anyMatch(v -> v != null))
        .toList();
  }

  private static Double last(MetricQueryResult.Series s) {
    Double out = null;
    for (Double v : s.values()) {
      if (v != null) {
        out = v;
      }
    }
    return out;
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-653a validation: a region that is none, a missing secret, a cap out of range and an"
          + " aws: tag filter answer 400 with the field and a code; a viewer gets 403")
  void validation() {
    Map<String, Object> region = body("bad-region", secret);
    region.put("regions", List.of("seoul"));
    ApiResponse r = admin.post(BASE, region);
    assertThat(r.status()).as(r.toString()).isEqualTo(400);
    assertThat(r.body()).contains("regions").contains("invalid");
    noSecret(r);

    ApiResponse noKey = admin.post(BASE, body("no-key", null));
    assertThat(noKey.status()).as(noKey.toString()).isEqualTo(400);
    assertThat(noKey.body()).contains("secret_access_key").contains("required");

    Map<String, Object> cap = body("cap", secret);
    cap.put("monthly_cost_limit_usd", 0.5);
    ApiResponse capped = admin.post(BASE, cap);
    assertThat(capped.status()).isEqualTo(400);
    assertThat(capped.body()).contains("monthly_cost_limit_usd").contains("out_of_range");
    noSecret(capped);

    Map<String, Object> tag = body("tag", secret);
    tag.put("ec2_tag_filters", Map.of("aws:autoscaling:groupName", "web"));
    ApiResponse tagged = admin.post(BASE, tag);
    assertThat(tagged.status()).isEqualTo(400);
    assertThat(tagged.body()).contains("ec2_tag_filters");

    assertThat(member.post(BASE, body("viewer", secret)).status()).isEqualTo(403);
    assertThat(member.get(BASE).status()).isEqualTo(403);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-653b the connection test: the AWS account, sts, ec2 and msk ok with what was found and"
          + " the monthly estimate; a denied DescribeInstanceStatus fails only ec2 with"
          + " aws_access_denied and the IAM action (T-SV-648); a wrong secret fails sts with"
          + " aws_auth_failed; no answer or audit row holds the secret")
  void connectionTest() {
    JsonNode ok = data(admin.post(BASE + "/test", body("test", secret)), 200);
    assertThat(ok.path("ok").asBoolean()).isTrue();
    assertThat(ok.path("aws_account").asString()).isEqualTo(FakeAwsServer.ACCOUNT);
    assertThat(step(ok, "sts").path("status").asString()).isEqualTo("ok");
    JsonNode ec2 = step(ok, "ec2");
    assertThat(ec2.path("status").asString()).isEqualTo("ok");
    assertThat(ec2.path("found").path("instances").asInt()).isEqualTo(2);
    JsonNode msk = step(ok, "msk");
    assertThat(msk.path("found").path("clusters").asInt()).isEqualTo(1);
    assertThat(msk.path("found").path("brokers").asInt()).isEqualTo(2);
    assertThat(msk.path("found").path("consumer_lag_pairs").asInt()).isEqualTo(1);
    assertThat(ok.path("inventory").path("instances").asInt()).isEqualTo(2);
    assertThat(ok.path("inventory").path("burstable").asInt()).isEqualTo(1);
    assertThat(ok.path("estimate_usd").asDouble()).isPositive();
    assertThat(ok.path("monthly_cost_limit_usd").asDouble()).isEqualTo(50.0);

    fake.deny("DescribeInstanceStatus");
    try {
      ApiResponse denied = admin.post(BASE + "/test", body("test", secret));
      noSecret(denied);
      JsonNode d = data(denied, 200);
      assertThat(d.path("ok").asBoolean()).isFalse();
      JsonNode e = step(d, "ec2");
      assertThat(e.path("status").asString()).isEqualTo("critical");
      assertThat(e.path("reason").asString()).isEqualTo("aws_access_denied");
      assertThat(e.path("permission").asString()).isEqualTo("ec2:DescribeInstanceStatus");
      assertThat(e.path("hint").asString()).contains("ec2:DescribeInstanceStatus");
      assertThat(step(d, "msk").path("status").asString()).isEqualTo("ok");
    } finally {
      fake.allow("DescribeInstanceStatus");
    }

    JsonNode wrong = data(admin.post(BASE + "/test", body("test", "y".repeat(40))), 200);
    assertThat(wrong.path("ok").asBoolean()).isFalse();
    JsonNode sts = step(wrong, "sts");
    assertThat(sts.path("reason").asString()).isEqualTo("aws_auth_failed");
    assertThat(sts.path("permission").asString()).isEqualTo("sts:GetCallerIdentity");
    assertThat(sts.path("hint").asString()).isNotBlank();
    assertThat(AuditLog.rows(env, "AWS_ACCOUNT_TESTED"))
        .hasSizeGreaterThanOrEqualTo(3)
        .allSatisfy(
            a ->
                assertThat(String.valueOf(a.before()) + a.after() + a.reason())
                    .doesNotContain(secret)
                    .doesNotContain(KEY_ID));
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-653c create: 201 with secret_set and a masked key id; the secret is an envelope at"
          + " rest and in no answer or audit row (T-SV-650); a second account of the same name is"
          + " 409; list and detail show it")
  void create() throws Exception {
    ApiResponse r = admin.post(BASE, body("prod", secret));
    noSecret(r);
    JsonNode a = data(r, 201);
    accountId = a.path("id").asString();
    assertThat(a.path("secret_set").asBoolean()).isTrue();
    assertThat(a.has("secret_access_key")).isFalse();
    assertThat(a.path("access_key_id").asString())
        .startsWith("****")
        .endsWith(KEY_ID.substring(KEY_ID.length() - 4));
    assertThat(a.path("services")).extracting(JsonNode::asString).containsExactly("ec2", "msk");
    assertThat(a.path("cloudwatch_interval_seconds").asInt()).isEqualTo(300);
    assertThat(a.path("monthly_cost_limit_usd").asDouble()).isEqualTo(50.0);

    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT secret_enc, access_key_id FROM argos.aws_accounts WHERE id = ?::uuid")) {
      ps.setString(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
        assertThat(new String(rs.getBytes(1), StandardCharsets.UTF_8))
            .startsWith("v1:")
            .doesNotContain(secret);
        assertThat(rs.getString(2)).isEqualTo(KEY_ID);
      }
    }
    assertThat(AuditLog.rows(env, "AWS_ACCOUNT_CREATED"))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.targetId()).isEqualTo(accountId);
              assertThat(row.after()).contains("prod").doesNotContain(secret);
              assertThat(row.after()).doesNotContain(KEY_ID);
            });

    ApiResponse duplicate = admin.post(BASE, body("prod", secret));
    assertThat(duplicate.status()).as(duplicate.toString()).isEqualTo(409);

    ApiResponse list = admin.get(BASE);
    noSecret(list);
    assertThat(data(list, 200)).extracting(n -> n.path("id").asString()).contains(accountId);
    ApiResponse one = admin.get(BASE + "/" + accountId);
    noSecret(one);
    assertThat(data(one, 200).path("name").asString()).isEqualTo("prod");
    assertThat(admin.get(BASE + "/" + UUID.randomUUID()).status()).isEqualTo(404);
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-654a collection: the prod instances only (tag filter), host entities with the"
          + " ec2:<instance id> alias and the cloud tags, the impaired status check as 1 and the"
          + " CloudWatch CPU; the MSK cluster, its brokers and the consumer group member_of it,"
          + " the lag in seconds per topic; every item ok; the requested-metrics counter counts")
  void collection() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> instance(admin, WEB1) != null && instance(admin, WEB2) != null);
    assertThat(instance(admin, DEV1)).isNull();
    JsonNode w = instance(admin, WEB1);
    assertThat(w.path("name").asString()).isEqualTo("web-1");
    assertThat(w.path("state").asString()).isEqualTo("running");
    assertThat(w.path("instance_type").asString()).isEqualTo("m6i.large");
    assertThat(w.path("region").asString()).isEqualTo(FakeAwsServer.REGION);
    assertThat(w.path("status_checks").path("system").asString()).isEqualTo("impaired");
    assertThat(w.path("tags").path("env").asString()).isEqualTo("prod");
    assertThat(w.path("tags").path("team").asString()).isEqualTo(teamName);
    web1 = EntityIds.parse(w.path("entity_id").asString());

    EntityRegistry entities = server.bean(EntityRegistry.class);
    EntityView host = entities.find(web1).orElseThrow();
    assertThat(host.kind()).isEqualTo(EntityKind.HOST);
    assertThat(host.env()).isEqualTo("prod");
    assertThat(host.identityKey()).endsWith(".compute.internal");
    assertThat(host.tags())
        .containsEntry("cloud_provider", "aws")
        .containsEntry("aws_instance_id", WEB1)
        .containsEntry("aws_account", FakeAwsServer.ACCOUNT);
    assertThat(server.bean(EntityAliases.class).resolve(EntityKind.HOST, "ec2:" + WEB1))
        .isEqualTo(web1);

    String hostKey = host.identityKey();
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                series(
                            "aws_ec2_status_check_failed",
                            Map.of("host", List.of(hostKey)),
                            List.of("host"))
                        .stream()
                        .anyMatch(s -> Double.valueOf(1.0).equals(last(s)))
                    && series(
                            "aws_ec2_cpu_utilization",
                            Map.of("host", List.of(hostKey)),
                            List.of("host"))
                        .stream()
                        .anyMatch(s -> Double.valueOf(42.0).equals(last(s))));

    long cluster = EntityIds.of(EntityKind.KAFKA_CLUSTER, orders.arn());
    JsonNode c = data(admin.get("/api/v1/aws/msk/clusters/" + EntityIds.format(cluster)), 200);
    assertThat(c.path("name").asString()).isEqualTo("orders");
    assertThat(c.path("state").asString()).isEqualTo("ACTIVE");
    assertThat(c.path("broker_ids")).extracting(JsonNode::asInt).containsExactly(1, 2);
    assertThat(c.path("consumer_groups").asInt()).isEqualTo(1);
    assertThat(c.path("flow_watched").asBoolean()).isTrue();
    long group = EntityIds.of(EntityKind.KAFKA_CONSUMER_GROUP, orders.arn() + "/billing");
    assertThat(entities.find(group).orElseThrow().name()).isEqualTo("billing");
    assertThat(entities.relations(group))
        .anySatisfy(
            rel -> {
              assertThat(rel.relation()).isEqualTo(RelationKind.MEMBER_OF);
              assertThat(rel.toId()).isEqualTo(cluster);
            });
    long broker = EntityIds.of(EntityKind.KAFKA_BROKER, orders.arn() + "/2");
    assertThat(entities.find(broker).orElseThrow().name()).isEqualTo("2");
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                series(
                        "aws_msk_consumer_estimated_max_time_lag_seconds",
                        Map.of("kafka_cluster", List.of("orders")),
                        List.of("consumer_group", "topic"))
                    .stream()
                    .anyMatch(
                        s ->
                            "billing".equals(s.group().get("consumer_group"))
                                && "orders.v1".equals(s.group().get("topic"))
                                && Double.valueOf(420.0).equals(last(s))));
    assertThat(
            series(
                "aws_msk_cluster_active",
                Map.of("kafka_cluster", List.of("orders")),
                List.of("kafka_cluster")))
        .singleElement()
        .satisfies(s -> assertThat(last(s)).isEqualTo(1.0));

    JsonNode account = data(admin.get(BASE + "/" + accountId), 200);
    assertThat(account.path("inventory").path("instances").asInt()).isEqualTo(2);
    assertThat(account.path("inventory").path("brokers").asInt()).isEqualTo(2);
    assertThat(account.path("estimate_usd").asDouble()).isPositive();
    JsonNode region = account.path("region_status").get(0);
    assertThat(region.path("aws_account").asString()).isEqualTo(FakeAwsServer.ACCOUNT);
    assertThat(region.path("items"))
        .extracting(i -> i.path("item").asString() + "=" + i.path("status").asString())
        // cwagent: the CloudWatch agent namespace is on by default (ADR-0011 C-347).
        .containsExactlyInAnyOrder("ec2=ok", "msk=ok", "cloudwatch=ok", "cwagent=ok");

    Counter requested =
        server.bean(MeterRegistry.class).find("argos.aws.cloudwatch.metrics.requested").counter();
    assertThat(requested).isNotNull();
    assertThat(requested.count()).isPositive();
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-654b who sees what: the team the EC2 team tag names was assigned to web-1 on first"
          + " sight, so its member lists web-1 but not web-2 and opens its detail; a user of no"
          + " team sees no instance and gets 404 for the instance and the MSK cluster")
  void visibility() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> instance(member, WEB1) != null);
    assertThat(instance(member, WEB2)).isNull();
    assertThat(
            data(member.get(EC2 + "/" + EntityIds.format(web1)), 200)
                .path("instance_id")
                .asString())
        .isEqualTo(WEB1);
    assertThat(data(outsider.get(EC2), 200)).isEmpty();
    assertThat(outsider.get(EC2 + "/" + EntityIds.format(web1)).status()).isEqualTo(404);
    long cluster = EntityIds.of(EntityKind.KAFKA_CLUSTER, orders.arn());
    assertThat(outsider.get("/api/v1/aws/msk/clusters/" + EntityIds.format(cluster)).status())
        .isEqualTo(404);
    assertThat(admin.get(EC2 + "/" + EntityIds.format(cluster)).status()).isEqualTo(404);
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-659 the outage flow: the ec2_status_check_failed template's rule fires on the impaired"
          + " instance and declares an incident without an application that names the team the"
          + " EC2 team tag assigned and the host")
  void incident() throws Exception {
    DefaultTemplates.Template t =
        AwsTemplates.all().stream()
            .filter(x -> x.key().equals(AwsTemplates.EC2_STATUS_CHECK_FAILED))
            .findFirst()
            .orElseThrow();
    ObjectNode rule =
        RuleCodec.toJson(DefaultTemplates.instantiate(t, t.parts().get(0), null, null));
    rule.put("for", "0s");
    UUID ruleId = server.bean(AlertRuleService.class).create(rule, null).id();
    Awaitility.await()
        .atMost(Duration.ofSeconds(120))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () -> {
              server.bean(AlertEngine.class).evaluateNow();
              return !column(
                      "SELECT DISTINCT incident_id::text FROM argos.incident_alerts"
                          + " WHERE rule_id = ?",
                      ruleId)
                  .isEmpty();
            });
    UUID id =
        UUID.fromString(
            column(
                    "SELECT DISTINCT incident_id::text FROM argos.incident_alerts WHERE rule_id = ?",
                    ruleId)
                .get(0));
    assertThat(column("SELECT team_id::text FROM argos.incident_teams WHERE incident_id = ?", id))
        .containsExactly(team.toString());
    assertThat(
            column("SELECT entity_id::text FROM argos.incident_entities WHERE incident_id = ?", id))
        .contains(Long.toString(web1));
    assertThat(column("SELECT app_id::text FROM argos.incident_apps WHERE incident_id = ?", id))
        .isEmpty();
  }

  @Test
  @Order(7)
  @DisplayName(
      "T-SV-649 the cost cap on save: a cap below the estimate of what the account found is 422"
          + " cost_limit and nothing changes; a save without a secret keeps the stored one and the"
          + " audit row records no secret")
  void costCap() {
    Map<String, Object> b = body("prod", null);
    b.put("cloudwatch_interval_seconds", 60);
    b.put("monthly_cost_limit_usd", 1.0);
    ApiResponse refused = admin.put(BASE + "/" + accountId, b);
    assertThat(refused.status()).as(refused.toString()).isEqualTo(422);
    assertThat(refused.body()).contains("cost_limit");
    noSecret(refused);
    JsonNode a = data(admin.get(BASE + "/" + accountId), 200);
    assertThat(a.path("cloudwatch_interval_seconds").asInt()).isEqualTo(300);
    assertThat(a.path("monthly_cost_limit_usd").asDouble()).isEqualTo(50.0);

    Map<String, Object> keep = body("prod", null);
    keep.put("monthly_cost_limit_usd", 60.0);
    ApiResponse saved = admin.put(BASE + "/" + accountId, keep);
    noSecret(saved);
    JsonNode s = data(saved, 200);
    assertThat(s.path("secret_set").asBoolean()).isTrue();
    assertThat(s.path("monthly_cost_limit_usd").asDouble()).isEqualTo(60.0);
    assertThat(AuditLog.rows(env, "AWS_ACCOUNT_UPDATED"))
        .singleElement()
        .satisfies(
            row ->
                assertThat(String.valueOf(row.before()) + row.after())
                    .doesNotContain(secret)
                    .doesNotContain(KEY_ID)
                    .doesNotContain("secret_changed"));
  }

  private static JsonNode cost() {
    return data(admin.get(BASE + "/" + accountId), 200).path("cost");
  }

  private static FakeAwsServer.Ec2Instance extra(int n) {
    return FakeAwsServer.Ec2Instance.running(
        String.format(Locale.ROOT, "i-0bb%014d", n), "m6i.large", Map.of("env", "prod"));
  }

  @Test
  @Order(8)
  @DisplayName(
      "T-SV-649b the cap at run time: discovery grows past the cap, the CloudWatch requests stop"
          + " growing at what the cap pays for, the account shows cost_limited with the estimate,"
          + " the cap and what was dropped, the gauge argos_aws_cost_limited is 1 and a WARN names"
          + " the account; status checks go on; a save that keeps the cost is accepted, a higher"
          + " cap ends the trim")
  void growthTrimmed() throws Exception {
    // 56 metrics a poll (USD 4.84 a month: 11 an instance, 3 more for the t3, 31 of MSK, C-347)
    // fit a cap of USD 5, which pays for 57.
    Map<String, Object> five = body("prod", null);
    five.put("monthly_cost_limit_usd", 5.0);
    assertThat(
            data(admin.put(BASE + "/" + accountId, five), 200)
                .path("monthly_cost_limit_usd")
                .asDouble())
        .isEqualTo(5.0);
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode c = cost();
              return "ok".equals(c.path("status").asString())
                  && c.path("limit_usd").asDouble() == 5.0
                  && c.path("metrics_per_poll").asLong() == 56;
            });
    AwsAccountRunner runner = server.bean(AwsAccountRunner.class);
    UUID id = UUID.fromString(accountId);
    long logFrom = IntegrationLogs.offset();

    // Three more instances: 89 metrics, USD 7.69 > USD 5.
    for (int n = 1; n <= 3; n++) {
      fake.ec2(extra(n));
    }
    runner.refresh(id);
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> cost().path("metrics_per_poll").asLong() == 89);
    JsonNode c = cost();
    assertThat(c.path("status").asString()).isEqualTo("cost_limited");
    assertThat(c.path("estimate_usd").asDouble()).isEqualTo(7.69);
    assertThat(c.path("requested_usd").asDouble()).isEqualTo(4.92);
    assertThat(c.path("limit_usd").asDouble()).isEqualTo(5.0);
    assertThat(c.path("requested_per_poll").asLong()).isEqualTo(57);
    assertThat(c.path("dropped_per_poll").asLong()).isEqualTo(32);
    // 19 outage and alert series first, then 38 of the 70 detail series in key order: the
    // instances ec2/i-0aa...1 (10), ec2/i-0aa...2 (12), ec2/i-0bb...1 (10) and 6 of
    // ec2/i-0bb...2; dropped: 4 of i-0bb...2, i-0bb...3, the cluster's two, the brokers' seven
    // each and the lag pair's two offset series.
    assertThat(c.path("dropped_targets").asInt()).isEqualTo(6);
    MeterRegistry meters = server.bean(MeterRegistry.class);
    Awaitility.await()
        .atMost(Duration.ofSeconds(10))
        .until(
            () -> {
              Gauge g =
                  meters
                      .find(AwsAccountConfiguration.COST_LIMITED)
                      .tag("account", accountId)
                      .gauge();
              return g != null && g.value() == 1.0;
            });
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode region =
                  data(admin.get(BASE + "/" + accountId), 200).path("region_status").get(0);
              for (JsonNode i : region.path("items")) {
                if ("cloudwatch".equals(i.path("item").asString())) {
                  return "warning".equals(i.path("status").asString())
                      && "aws_cost_limit".equals(i.path("reason").asString());
                }
              }
              return false;
            });
    JsonNode region = data(admin.get(BASE + "/" + accountId), 200).path("region_status").get(0);
    assertThat(region.path("items"))
        .extracting(i -> i.path("item").asString() + "=" + i.path("status").asString())
        .contains("ec2=ok", "msk=ok");
    assertThat(IntegrationLogs.since(logFrom))
        .contains("CloudWatch requests are trimmed")
        .contains(accountId)
        .doesNotContain(secret);

    // Ten more: 199 metrics, every request still 57.
    Counter requested = meters.find(AwsAccountConfiguration.REQUESTED).counter();
    assertThat(requested).isNotNull();
    int mark = fake.requests("GetMetricData").size();
    double counted = requested.count();
    for (int n = 4; n <= 13; n++) {
      fake.ec2(extra(n));
    }
    runner.refresh(id);
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> cost().path("metrics_per_poll").asLong() == 199);
    int grown = fake.requests("GetMetricData").size();
    runner.refresh(id);
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              List<FakeAwsServer.Request> since = fake.requests("GetMetricData");
              return since.size() > grown
                  && requested.count() - counted == 57.0 * since.subList(mark, since.size()).size();
            });
    List<FakeAwsServer.Request> calls = fake.requests("GetMetricData");
    assertThat(calls.subList(mark, calls.size()))
        .isNotEmpty()
        .allSatisfy(r -> assertThat(r.metrics()).isEqualTo(57));
    assertThat(cost().path("requested_per_poll").asLong()).isEqualTo(57);
    assertThat(cost().path("estimate_usd").asDouble()).isEqualTo(17.19);

    // A save that keeps the estimate and the cap is accepted while trimmed; a higher cap ends it.
    ApiResponse same = admin.put(BASE + "/" + accountId, five);
    assertThat(same.status()).as(same.toString()).isEqualTo(200);
    Map<String, Object> sixty = body("prod", null);
    sixty.put("monthly_cost_limit_usd", 60.0);
    assertThat(admin.put(BASE + "/" + accountId, sixty).status()).isEqualTo(200);
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                "ok".equals(cost().path("status").asString())
                    && meters
                            .find(AwsAccountConfiguration.COST_LIMITED)
                            .tag("account", accountId)
                            .gauge()
                            .value()
                        == 0.0);
    assertThat(IntegrationLogs.since(logFrom)).contains("no longer trimmed");
  }

  @Test
  @Order(9)
  @DisplayName(
      "T-SV-644 (server) a terminated instance stays listed as terminated with aws_ec2_running 0"
          + " (archived after 24 hours: AwsAccountRunnerTest)")
  void terminated() {
    fake.ec2(
        FakeAwsServer.Ec2Instance.running(WEB2, "t3.micro", Map.of("env", "prod"))
            .state("terminated"));
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode i = instance(admin, WEB2);
              return i != null && "terminated".equals(i.path("state").asString());
            });
    assertThat(data(admin.get(EC2 + "?account=" + accountId + "&state=terminated"), 200).size())
        .isEqualTo(1);
  }

  @Test
  @Order(10)
  @DisplayName(
      "T-SV-653d delete: 204, the row and its envelope are gone, the runner stops listing its"
          + " instances, the deletion is audited")
  void delete() throws Exception {
    assertThat(admin.delete(BASE + "/" + accountId).status()).isEqualTo(204);
    assertThat(admin.get(BASE + "/" + accountId).status()).isEqualTo(404);
    assertThat(column("SELECT count(*) FROM argos.aws_accounts WHERE id = ?::uuid", accountId))
        .containsExactly("0");
    Awaitility.await()
        .atMost(Duration.ofSeconds(10))
        .until(() -> data(admin.get(EC2 + "?account=" + accountId), 200).isEmpty());
    assertThat(AuditLog.rows(env, "AWS_ACCOUNT_DELETED")).hasSize(1);
    MeterRegistry meters = server.bean(MeterRegistry.class);
    Awaitility.await()
        .atMost(Duration.ofSeconds(10))
        .until(
            () ->
                meters.find(AwsAccountConfiguration.COST_LIMITED).tag("account", accountId).gauge()
                    == null);
  }

  @Test
  @Order(11)
  @DisplayName(
      "T-SV-658 the cap on save of a new connection: the discovery of the test runs inline; over"
          + " the cap it is 422 cost_limit and nothing is saved; when that discovery fails the"
          + " connection is saved, its cost plan stays pending and no CloudWatch metric is"
          + " requested")
  void capOnCreate() throws Exception {
    int listed = fake.requests("DescribeInstances").size();
    Map<String, Object> over = body("prod-capped", secret);
    over.put("monthly_cost_limit_usd", 1.0);
    ApiResponse refused = admin.post(BASE, over);
    assertThat(refused.status()).as(refused.toString()).isEqualTo(422);
    assertThat(refused.body()).contains("cost_limit").contains("estimate_usd");
    noSecret(refused);
    assertThat(fake.requests("DescribeInstances").size())
        .as("discovered inline")
        .isGreaterThan(listed);
    assertThat(column("SELECT count(*) FROM argos.aws_accounts WHERE name = ?", "prod-capped"))
        .containsExactly("0");
    assertThat(AuditLog.rows(env, "AWS_ACCOUNT_CREATED")).hasSize(1);

    int metricCalls = fake.requests("GetMetricData").size();
    JsonNode pending = data(admin.post(BASE, body("prod-unreachable", "z".repeat(40))), 201);
    String id = pending.path("id").asString();
    assertThat(pending.path("cost").path("status").asString()).isEqualTo("pending");
    // The runner tries (sts fails) and requests nothing billable.
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              for (JsonNode r : data(admin.get(BASE + "/" + id), 200).path("region_status")) {
                for (JsonNode i : r.path("items")) {
                  if ("aws_auth_failed".equals(i.path("reason").asString())) {
                    return true;
                  }
                }
              }
              return false;
            });
    JsonNode after = data(admin.get(BASE + "/" + id), 200);
    assertThat(after.path("cost").path("status").asString()).isEqualTo("pending");
    assertThat(after.path("cost").path("requested_per_poll").asLong()).isZero();
    assertThat(fake.requests("GetMetricData")).hasSize(metricCalls);
    assertThat(admin.delete(BASE + "/" + id).status()).isEqualTo(204);
  }
}
