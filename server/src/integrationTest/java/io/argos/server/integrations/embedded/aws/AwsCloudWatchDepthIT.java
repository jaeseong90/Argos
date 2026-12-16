/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.integrations.aws.account.AwsAccountRunner;
import io.argos.server.metricstore.MetricSeriesIds;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.aws.FakeAwsServer;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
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

/**
 * T-SV-967 to T-SV-972 (ADR-0011 C-347, docs/27 section 3.1 item 8): the CloudWatch depth of an AWS
 * account connection end to end on the real server (PostgreSQL, ClickHouse) with every AWS call
 * sent to the in-process fake ({@code argos.testing.aws-endpoint}): the depth settings and the
 * external id through the API, their validation, one-minute points of an instance with detailed
 * monitoring, the EC2 additions, the CloudWatch agent, imported tags, extra metrics on an {@code
 * aws_resource} entity seen by the connection's team, and {@code aws_collection_ok}.
 */
@Tag("integration")
@Tag("req:C-347")
@Tag("req:SEC-141")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AwsCloudWatchDepthIT {

  private static final String BASE = "/api/v1/admin/aws-accounts";
  private static final String RESOURCES = "/api/v1/aws/resources";
  private static final String KEY_ID = "AKIA0FAKEARGOSDEPTH1";
  private static final String WEB1 = "i-0cc00000000000001";
  private static final String WEB2 = "i-0cc00000000000002";
  private static final String LB = "app/web/50dc6c495c0c9188";
  private static final Pattern UUID_FORMAT =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient member;
  private static ApiTestClient outsider;
  private static FakeAwsServer fake;
  private static String secret;
  private static UUID team;
  private static String accountId;
  private static long logOffset;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    logOffset = IntegrationLogs.offset();
    byte[] b = new byte[30];
    new SecureRandom().nextBytes(b);
    secret = Base64.getEncoder().encodeToString(b);
    fake = FakeAwsServer.start().user(KEY_ID, secret);
    Map<String, String> tags = new LinkedHashMap<>();
    tags.put("env", "prod");
    tags.put("Name", "web-1");
    tags.put("Cost-Center", "cc-42");
    tags.put("aws:cloudformation:stack-name", "web");
    tags.put("SecretRef", "kept-out");
    fake.ec2(FakeAwsServer.Ec2Instance.running(WEB1, "m6i.large", tags));
    fake.detailedMonitoring(WEB1);
    fake.ec2(FakeAwsServer.Ec2Instance.running(WEB2, "t3.micro", Map.of("env", "prod")));
    fake.listed("CWAgent", "mem_used_percent", Map.of("InstanceId", WEB1));
    fake.listed(
        "CWAgent",
        "disk_used_percent",
        Map.of("InstanceId", WEB1, "path", "/", "device", "nvme0n1p1", "fstype", "xfs"));
    fake.listed("AWS/ApplicationELB", "RequestCount", Map.of("LoadBalancer", LB));
    fake.listed(
        "AWS/ApplicationELB",
        "UnHealthyHostCount",
        Map.of("LoadBalancer", LB, "TargetGroup", "targetgroup/api/73e2d6bc24d8a067"));
    fake.metric("CPUUtilization", 42.0)
        .metric("NetworkPacketsIn", 30_000.0)
        .metric("CPUCreditUsage", 0.5)
        .metric("mem_used_percent", 71.5)
        .metric("disk_used_percent", 93.0)
        .metric("RequestCount", 600.0)
        .metric("UnHealthyHostCount", 1.0);
    env = ServerTestEnvironment.start();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.testing.aws-endpoint", fake.endpoint().toString());
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN, o -> o.mustChangePassword(false)));
    TestUsers.TestUser m = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    TestUsers.TestUser o = users.create(Role.VIEWER, x -> x.mustChangePassword(false));
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", m.id());
    sql("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", o.id());
    team = UUID.randomUUID();
    sql(
        "INSERT INTO argos.teams (id, name) VALUES (?, ?)",
        team,
        "aws-" + team.toString().substring(0, 8));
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
        assertThat(fake.requests()).allSatisfy(r -> assertThat(r.raw()).doesNotContain(secret));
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

  private static ClickHouseHttp ch() {
    return env.clickHouse(Account.MIGRATOR);
  }

  private static JsonNode data(ApiResponse r, int status) {
    assertThat(r.status()).as(r.toString()).isEqualTo(status);
    assertThat(r.body()).as(r.path()).doesNotContain(secret).doesNotContain(KEY_ID);
    return r.json().path("data");
  }

  private static Map<String, Object> extra(
      String metric, String stat, Map<String, String> dims, boolean perSecond, int period) {
    Map<String, Object> e = new LinkedHashMap<>();
    e.put("namespace", "AWS/ApplicationELB");
    e.put("metric", metric);
    e.put("stat", stat);
    e.put("dimensions", dims);
    e.put("resource_dimension", "LoadBalancer");
    e.put("per_second", perSecond);
    e.put("period", period);
    return e;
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
    b.put("services", List.of("ec2"));
    b.put("ec2_tag_filters", Map.of("env", "prod"));
    b.put("env_tag", "env");
    b.put("cloudwatch_interval_seconds", 60);
    b.put("monthly_cost_limit_usd", 200.0);
    b.put("period", "auto");
    b.put("settle_minutes", 3);
    b.put("cwagent_namespace", "CWAgent");
    b.put(
        "extra_metrics",
        List.of(
            extra("RequestCount", "Sum", Map.of("LoadBalancer", "*"), true, 60),
            extra(
                "UnHealthyHostCount",
                "Maximum",
                Map.of("LoadBalancer", "*", "TargetGroup", "*"),
                false,
                60)));
    b.put("import_tags", true);
    b.put("exclude_tag_keys", List.of("secret*"));
    b.put(
        "endpoints",
        List.of(
            Map.of(
                "service",
                "monitoring",
                "url",
                "https://vpce-0a1b2c3d.monitoring."
                    + FakeAwsServer.REGION
                    + ".vpce.amazonaws.com")));
    b.put("teams", List.of(team.toString()));
    return b;
  }

  private static JsonNode account() {
    return data(admin.get(BASE + "/" + accountId), 200);
  }

  private static JsonNode item(JsonNode account, String item) {
    for (JsonNode i : account.path("region_status").get(0).path("items")) {
      if (item.equals(i.path("item").asString())) {
        return i;
      }
    }
    return null;
  }

  private static long hostOf(String instanceId) {
    for (JsonNode i : data(admin.get("/api/v1/aws/ec2/instances?account=" + accountId), 200)) {
      if (instanceId.equals(i.path("instance_id").asString())) {
        return EntityIds.parse(i.path("entity_id").asString());
      }
    }
    return 0;
  }

  private static long count(long entity, String name, String extraWhere) {
    return ch().scalarLong(
            "SELECT count() FROM argos.metric_point WHERE entity_id = "
                + Long.toUnsignedString(entity)
                + " AND name = '"
                + name
                + "'"
                + extraWhere);
  }

  private static String newest(long entity, String name, Map<String, String> labels) {
    return ch().scalar(
            "SELECT argMax(value, ts) FROM argos.metric_point WHERE entity_id = "
                + Long.toUnsignedString(entity)
                + " AND name = '"
                + name
                + "' AND series_id = "
                + Long.toUnsignedString(MetricSeriesIds.of(entity, name, labels)))
        .strip();
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-967 the depth settings through the API: create answers every setting, the extra"
          + " metrics with their stored names and a server-made external id (UUID); presets for"
          + " ALB, NLB, NAT, EBS, SQS and Lambda; regenerate makes a new id, a given id is kept, a"
          + " save without one keeps the stored one; audit rows name the settings, not the id")
  void settings() {
    JsonNode a = data(admin.post(BASE, body("depth", secret)), 201);
    accountId = a.path("id").asString();
    assertThat(a.path("period").asString()).isEqualTo("auto");
    assertThat(a.path("settle_minutes").asInt()).isEqualTo(3);
    assertThat(a.path("cwagent_namespace").asString()).isEqualTo("CWAgent");
    assertThat(a.path("import_tags").asBoolean()).isTrue();
    assertThat(a.path("exclude_tag_keys"))
        .extracting(JsonNode::asString)
        .containsExactly("secret*");
    assertThat(a.path("teams")).extracting(JsonNode::asString).containsExactly(team.toString());
    assertThat(a.path("endpoints").get(0).path("service").asString()).isEqualTo("monitoring");
    assertThat(a.path("endpoints").get(0).path("url").asString()).startsWith("https://vpce-");
    assertThat(a.path("extra_metrics"))
        .extracting(e -> e.path("stored_name").asString())
        .containsExactly(
            "aws_cw_applicationelb_requestcount", "aws_cw_applicationelb_unhealthyhostcount");
    assertThat(a.path("extra_metrics").get(0).path("per_second").asBoolean()).isTrue();
    String generated = a.path("external_id").asString();
    assertThat(generated).matches(UUID_FORMAT);

    JsonNode presets = data(admin.get(BASE + "/presets"), 200);
    assertThat(presets)
        .extracting(p -> p.path("key").asString())
        .containsExactly("alb", "nlb", "nat_gateway", "ebs", "sqs", "lambda");
    assertThat(presets.get(0).path("resource_dimension").asString()).isEqualTo("LoadBalancer");
    assertThat(presets.get(0).path("metrics")).isNotEmpty();
    assertThat(member.get(BASE + "/presets").status()).isEqualTo(403);

    Map<String, Object> regen = body("depth", null);
    regen.put("regenerate_external_id", true);
    String regenerated =
        data(admin.put(BASE + "/" + accountId, regen), 200).path("external_id").asString();
    assertThat(regenerated).matches(UUID_FORMAT).isNotEqualTo(generated);
    Map<String, Object> manual = body("depth", null);
    manual.put("external_id", "argos-member-account-7");
    assertThat(data(admin.put(BASE + "/" + accountId, manual), 200).path("external_id").asString())
        .isEqualTo("argos-member-account-7");
    assertThat(
            data(admin.put(BASE + "/" + accountId, body("depth", null)), 200)
                .path("external_id")
                .asString())
        .isEqualTo("argos-member-account-7");
    assertThat(AuditLog.rows(env, "AWS_ACCOUNT_CREATED"))
        .singleElement()
        .satisfies(
            row ->
                assertThat(row.after())
                    .contains("cwagent_namespace")
                    .contains("aws_cw_applicationelb_requestcount")
                    .contains("external_id_set")
                    .doesNotContain(generated)
                    .doesNotContain(secret));
    assertThat(AuditLog.rows(env, "AWS_ACCOUNT_UPDATED"))
        .hasSize(3)
        .allSatisfy(
            row ->
                assertThat(String.valueOf(row.before()) + row.after())
                    .doesNotContain(regenerated)
                    .doesNotContain("argos-member-account-7")
                    .doesNotContain(secret));
  }

  private static void refused(Map<String, Object> b, String field, String code) {
    ApiResponse r = admin.put(BASE + "/" + accountId, b);
    assertThat(r.status()).as(r.toString()).isEqualTo(400);
    assertThat(r.body()).as(r.toString()).contains(field).contains(code);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-968 validation of the depth settings on save: an endpoint override to another host,"
          + " http or with a path, an extra metric with an unknown statistic or a name outside"
          + " aws_cw_, a settle time out of range, an unknown period and an unknown team are 400"
          + " with the field and a code; nothing changes")
  void validation() {
    Map<String, Object> host = body("depth", null);
    host.put("endpoints", List.of(Map.of("service", "monitoring", "url", "https://evil.example")));
    refused(host, "endpoints[0].url", "host_not_allowed");
    Map<String, Object> http = body("depth", null);
    http.put(
        "endpoints",
        List.of(
            Map.of(
                "service", "sts", "url", "http://sts." + FakeAwsServer.REGION + ".amazonaws.com")));
    refused(http, "endpoints[0].url", "https_required");
    Map<String, Object> path = body("depth", null);
    path.put(
        "endpoints",
        List.of(
            Map.of(
                "service",
                "ec2",
                "url",
                "https://ec2." + FakeAwsServer.REGION + ".amazonaws.com/x")));
    refused(path, "endpoints[0].url", "path_not_allowed");
    Map<String, Object> stat = body("depth", null);
    stat.put(
        "extra_metrics",
        List.of(extra("RequestCount", "Median", Map.of("LoadBalancer", "*"), false, 60)));
    refused(stat, "extra_metrics[0].stat", "invalid");
    Map<String, Object> name = body("depth", null);
    Map<String, Object> named =
        extra("RequestCount", "Sum", Map.of("LoadBalancer", "*"), false, 60);
    named.put("name", "aws_ec2_cpu_utilization");
    name.put("extra_metrics", List.of(named));
    refused(name, "extra_metrics[0].name", "invalid");
    Map<String, Object> settle = body("depth", null);
    settle.put("settle_minutes", 16);
    refused(settle, "settle_minutes", "out_of_range");
    Map<String, Object> period = body("depth", null);
    period.put("period", "120");
    refused(period, "period", "invalid");
    Map<String, Object> teams = body("depth", null);
    teams.put("teams", List.of(UUID.randomUUID().toString()));
    refused(teams, "teams", "not_found");
    JsonNode a = account();
    assertThat(a.path("settle_minutes").asInt()).isEqualTo(3);
    assertThat(a.path("extra_metrics")).hasSize(2);
    assertThat(a.path("endpoints").get(0).path("url").asString()).startsWith("https://vpce-");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-969 collection: one-minute points for the instance with detailed monitoring (300 s"
          + " for the other), packets per second by the point's period, the CloudWatch agent's"
          + " memory and disk by path on the host, the EC2 tags imported (aws: and excluded keys"
          + " left out); every item ok, the agent and extra series counted")
  void collection() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> hostOf(WEB1) != 0 && hostOf(WEB2) != 0);
    long web1 = hostOf(WEB1);
    long web2 = hostOf(WEB2);
    Map<String, Integer> periods = new LinkedHashMap<>();
    for (JsonNode i : data(admin.get("/api/v1/aws/ec2/instances?account=" + accountId), 200)) {
      periods.put(i.path("instance_id").asString(), i.path("period_seconds").asInt());
    }
    assertThat(periods).containsEntry(WEB1, 60).containsEntry(WEB2, 300);
    EntityView host = server.bean(EntityRegistry.class).find(web1).orElseThrow();
    assertThat(host.tags())
        .containsEntry("cost_center", "cc-42")
        .doesNotContainKeys("secretref", "aws_cloudformation_stack_name");
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                count(web1, "aws_ec2_mem_used_percent", "") > 0
                    && count(web1, "aws_ec2_disk_used_percent", "") > 0
                    && count(web2, "aws_ec2_network_packets_in", "") > 0);
    // Detailed monitoring: a point a minute (the window reaches back about 20 minutes, the last
    // four minutes are not complete yet); basic monitoring: one every five minutes.
    assertThat(count(web1, "aws_ec2_cpu_utilization", "")).isGreaterThanOrEqualTo(10);
    assertThat(count(web2, "aws_ec2_cpu_utilization", "")).isBetween(1L, 5L);
    assertThat(newest(web1, "aws_ec2_network_packets_in", Map.of())).isEqualTo("500");
    assertThat(newest(web2, "aws_ec2_network_packets_in", Map.of())).isEqualTo("100");
    assertThat(newest(web1, "aws_ec2_mem_used_percent", Map.of())).isEqualTo("71.5");
    assertThat(newest(web1, "aws_ec2_disk_used_percent", Map.of("path", "/"))).isEqualTo("93");
    assertThat(count(web2, "aws_ec2_cpu_credit_usage", "")).isPositive();
    // Every point once: no timestamp of a series written twice.
    assertThat(
            ch().scalarLong(
                    "SELECT count() FROM (SELECT series_id, ts, count() AS n FROM argos.metric_point"
                        + " WHERE entity_id IN ("
                        + Long.toUnsignedString(web1)
                        + ", "
                        + Long.toUnsignedString(web2)
                        + ") GROUP BY series_id, ts HAVING n > 1)"))
        .isZero();

    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode a = account();
              JsonNode c = item(a, AwsAccountRunner.CWAGENT);
              JsonNode x = item(a, AwsAccountRunner.EXTRA_METRICS);
              return c != null
                  && "ok".equals(c.path("status").asString())
                  && x != null
                  && "ok".equals(x.path("status").asString())
                  && "ok".equals(item(a, "cloudwatch").path("status").asString());
            });
    JsonNode a = account();
    assertThat(a.path("inventory").path("cwagent_series").asInt()).isEqualTo(2);
    assertThat(a.path("inventory").path("extra_series").asInt()).isEqualTo(2);
    assertThat(a.path("region_status").get(0).path("extra_metrics"))
        .extracting(
            e ->
                e.path("index").asInt()
                    + ":"
                    + e.path("found").asInt()
                    + "/"
                    + e.path("polled").asInt())
        .containsExactly("0:1/1", "1:1/1");
    assertThat(fake.listMetricsCalls())
        .contains(
            "CWAgent/mem_used_percent recent",
            "CWAgent/disk_used_percent recent",
            "AWS/ApplicationELB/RequestCount recent",
            "AWS/ApplicationELB/UnHealthyHostCount recent");
  }

  private static long resource() {
    return EntityIds.of(
        EntityKind.AWS_RESOURCE,
        "aws:"
            + FakeAwsServer.ACCOUNT
            + ":"
            + FakeAwsServer.REGION
            + ":AWS/ApplicationELB:LoadBalancer="
            + LB);
  }

  private static List<String> listed(ApiTestClient client) {
    List<String> out = new ArrayList<>();
    for (JsonNode r : data(client.get(RESOURCES), 200)) {
      out.add(r.path("entity_id").asString());
    }
    return out;
  }

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-970 extra metrics on an aws_resource: aws:<account>:<region>:<namespace>:<dimension>="
          + "<value> named by the value, the request count per second, the target group a label;"
          + " the AWS resources API lists it with its account, region and namespace and its detail"
          + " the newest point of every series, for the connection's team and administrators")
  void resources() {
    long lb = resource();
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(2))
        .until(() -> count(lb, "aws_cw_applicationelb_requestcount", "") > 0);
    EntityView v = server.bean(EntityRegistry.class).find(lb).orElseThrow();
    assertThat(v.kind()).isEqualTo(EntityKind.AWS_RESOURCE);
    assertThat(v.name()).isEqualTo(LB);
    assertThat(v.tags())
        .containsEntry("aws_account", FakeAwsServer.ACCOUNT)
        .containsEntry("cloud_region", FakeAwsServer.REGION)
        .containsEntry("aws_namespace", "AWS/ApplicationELB");
    assertThat(newest(lb, "aws_cw_applicationelb_requestcount", Map.of())).isEqualTo("10");
    Awaitility.await()
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                count(
                        lb,
                        "aws_cw_applicationelb_unhealthyhostcount",
                        " AND series_id = "
                            + Long.toUnsignedString(
                                MetricSeriesIds.of(
                                    lb,
                                    "aws_cw_applicationelb_unhealthyhostcount",
                                    Map.of("targetgroup", "targetgroup/api/73e2d6bc24d8a067"))))
                    > 0);

    String id = EntityIds.format(lb);
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> listed(member).contains(id));
    assertThat(listed(admin)).contains(id);
    JsonNode row = null;
    for (JsonNode r : data(admin.get(RESOURCES + "?namespace=AWS/ApplicationELB"), 200)) {
      if (id.equals(r.path("entity_id").asString())) {
        row = r;
      }
    }
    assertThat(row).isNotNull();
    assertThat(row.path("aws_account").asString()).isEqualTo(FakeAwsServer.ACCOUNT);
    assertThat(row.path("region").asString()).isEqualTo(FakeAwsServer.REGION);
    assertThat(row.path("namespace").asString()).isEqualTo("AWS/ApplicationELB");
    assertThat(row.path("open_alerts").asInt()).isZero();
    JsonNode detail = data(member.get(RESOURCES + "/" + id), 200);
    assertThat(detail.path("resource").path("name").asString()).isEqualTo(LB);
    Map<String, Double> metrics = new LinkedHashMap<>();
    for (JsonNode m : detail.path("metrics")) {
      metrics.put(m.path("name").asString(), m.path("value").asDouble());
    }
    assertThat(metrics)
        .containsEntry("aws_cw_applicationelb_requestcount", 10.0)
        .containsEntry("aws_cw_applicationelb_unhealthyhostcount", 1.0);
    // Not an AWS resource: 404.
    assertThat(admin.get(RESOURCES + "/" + EntityIds.format(hostOf(WEB1))).status()).isEqualTo(404);
    // A user of no team sees none of it.
    assertThat(listed(outsider)).doesNotContain(id);
    assertThat(outsider.get(RESOURCES + "/" + id).status()).isEqualTo(404);
  }

  private static long collectionEntity() {
    return EntityIds.of(
        EntityKind.AWS_RESOURCE, "aws:" + FakeAwsServer.ACCOUNT + ":" + FakeAwsServer.REGION);
  }

  private static String ok(String item) {
    long e = collectionEntity();
    return ch().scalar(
            "SELECT argMax(value, ts) FROM argos.metric_point WHERE entity_id = "
                + Long.toUnsignedString(e)
                + " AND name = 'aws_collection_ok' AND series_id = "
                + Long.toUnsignedString(
                    MetricSeriesIds.of(
                        e, "aws_collection_ok", Map.of("item", item, "connection", accountId))))
        .strip();
  }

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-971 aws_collection_ok on the account and region's aws_resource every minute: 1 for"
          + " ec2, cloudwatch, cwagent and extra_metrics while they work; a denied GetMetricData"
          + " turns cloudwatch to 0 at the next minute, the other items stay 1")
  void collectionOk() {
    Awaitility.await()
        .atMost(Duration.ofSeconds(120))
        .pollInterval(Duration.ofSeconds(2))
        .until(
            () ->
                "1".equals(ok("ec2"))
                    && "1".equals(ok("cloudwatch"))
                    && "1".equals(ok("cwagent"))
                    && "1".equals(ok("extra_metrics")));
    EntityView v = server.bean(EntityRegistry.class).find(collectionEntity()).orElseThrow();
    assertThat(v.name()).isEqualTo("depth / " + FakeAwsServer.REGION);
    fake.deny("GetMetricData");
    try {
      server.bean(AwsAccountRunner.class).refresh(UUID.fromString(accountId));
      Awaitility.await()
          .atMost(Duration.ofSeconds(150))
          .pollInterval(Duration.ofSeconds(2))
          .until(() -> "0".equals(ok("cloudwatch")));
      assertThat(ok("ec2")).isEqualTo("1");
      assertThat(item(account(), "cloudwatch").path("reason").asString())
          .isEqualTo("aws_access_denied");
    } finally {
      fake.allow("GetMetricData");
    }
  }

  @Test
  @Order(6)
  @DisplayName(
      "T-SV-972 the CloudWatch agent off (empty namespace): no agent search, no cwagent item;"
          + " import_tags off: the imported tags leave the host at the next discovery, the env"
          + " mapping stays")
  void turnedOff() {
    Map<String, Object> off = body("depth", null);
    off.put("cwagent_namespace", "");
    off.put("import_tags", false);
    JsonNode a = data(admin.put(BASE + "/" + accountId, off), 200);
    assertThat(a.path("cwagent_namespace").asString()).isEmpty();
    long web1 = hostOf(WEB1);
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () ->
                !server
                        .bean(EntityRegistry.class)
                        .find(web1)
                        .orElseThrow()
                        .tags()
                        .containsKey("cost_center")
                    && item(account(), AwsAccountRunner.CWAGENT) == null);
    EntityView host = server.bean(EntityRegistry.class).find(web1).orElseThrow();
    assertThat(host.env()).isEqualTo("prod");
    int before = fake.listMetricsCalls().size();
    server.bean(AwsAccountRunner.class).refresh(UUID.fromString(accountId));
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofSeconds(1))
        .until(() -> fake.listMetricsCalls().size() > before);
    assertThat(fake.listMetricsCalls().subList(before, fake.listMetricsCalls().size()))
        .noneMatch(c -> c.startsWith("CWAgent/"));
  }
}
