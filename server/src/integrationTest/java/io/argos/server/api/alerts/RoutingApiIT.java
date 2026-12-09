/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.alerts;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentTokens;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * The routing REST API of 14 §4.13 {@code /alerts/routing/*} (ADR-0010 C-274) on a real server and
 * PostgreSQL: notification policy and inhibition rule CRUD, reorder, limits, validation errors in
 * the 14 §2.6 format, the history in {@code alert_policy_history} (no audit row), the preview of a
 * rule and of a label set, rule labels, the channel delete refusal while a policy uses it, and the
 * roles (viewer reads and previews, operator writes).
 */
@Tag("integration")
@Tag("req:F-S17")
@Tag("req:SEC-49")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RoutingApiIT {

  private static final String BASE = "/api/v1/alerts/routing";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient viewer;
  private static ApiTestClient operator;
  private static ApiTestClient admin;
  private static int appId;
  private static String appName;
  private static String channelA;
  private static String channelB;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    server = ArgosTestServer.start(env);
    viewer = login(Role.VIEWER);
    operator = login(Role.OPERATOR);
    admin = login(Role.ADMIN);
    appName = "routing-" + Long.toHexString(System.nanoTime());
    try (Connection c = env.connect(PgAccount.APP)) {
      appId = AgentTokens.ensureApp(c, appName, "prod");
      try (PreparedStatement ps =
          c.prepareStatement("UPDATE argos.apps SET app_group = 'retail' WHERE id = ?")) {
        ps.setInt(1, appId);
        ps.executeUpdate();
      }
      channelA = channel(c, "ops-a");
      channelB = channel(c, "ops-b");
    }
  }

  /** A channel row (masked config only: these tests never deliver). */
  private static String channel(Connection c, String name) throws Exception {
    UUID id = UUID.randomUUID();
    try (PreparedStatement ps =
        c.prepareStatement(
            "INSERT INTO argos.notification_channels (id, name, type, config_enc, config_masked,"
                + " enabled, created_at, updated_at) VALUES (?, ?, 'webhook', ?, '{}'::jsonb,"
                + " TRUE, now(), now())")) {
      ps.setObject(1, id);
      ps.setString(2, name);
      ps.setBytes(3, new byte[] {1});
      ps.executeUpdate();
    }
    return id.toString();
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.close();
    }
    if (env != null) {
      env.close();
    }
  }

  private static ApiTestClient login(Role role) {
    TestUsers.TestUser user = new TestUsers(env).create(role);
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static Map<String, Object> matcher(String label, String op, Object value) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("label", label);
    m.put("op", op);
    m.put(op.equals("in") ? "values" : "value", value);
    return m;
  }

  private static Map<String, Object> policy(String name, List<Object> matchers, String... ch) {
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("name", name);
    p.put("matchers", matchers);
    p.put("channels", List.of(ch));
    return p;
  }

  private static Map<String, String> details(ApiResponse r) {
    Map<String, String> out = new LinkedHashMap<>();
    for (JsonNode d : r.json().path("error").path("details")) {
      out.put(d.path("field").asString(), d.path("reason").asString());
    }
    return out;
  }

  private static List<List<Object>> rows(String sql, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      List<List<Object>> out = new ArrayList<>();
      try (ResultSet rs = ps.executeQuery()) {
        int n = rs.getMetaData().getColumnCount();
        while (rs.next()) {
          List<Object> row = new ArrayList<>();
          for (int i = 1; i <= n; i++) {
            row.add(rs.getObject(i));
          }
          out.add(row);
        }
      }
      return out;
    }
  }

  private static List<String> policyNames() {
    ApiResponse r = viewer.get(BASE + "/policies");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    List<String> names = new ArrayList<>();
    for (JsonNode p : r.json().path("data")) {
      names.add(p.path("name").asString());
    }
    return names;
  }

  @Test
  @Order(1)
  @DisplayName(
      "T-API-019a policies: operator creates (201, appended), replaces (version 2), reorders and"
          + " deletes (positions close up); viewer reads but every write is 403; each change is an"
          + " alert_policy_history row and no audit row")
  void policyCrud() throws Exception {
    ApiResponse a =
        operator.post(
            BASE + "/policies",
            policy("payments", List.of(matcher("team", "=", "payments")), channelA));
    assertThat(a.status()).as(a.toString()).isEqualTo(201);
    JsonNode pa = a.json().path("data");
    assertThat(pa.path("position").asInt()).isZero();
    assertThat(pa.path("version").asInt()).isEqualTo(1);
    assertThat(pa.path("continue").asBoolean()).isFalse();
    assertThat(pa.path("group_by").isNull()).isTrue();
    assertThat(pa.path("matchers").path(0).path("label").asString()).isEqualTo("team");
    String idA = pa.path("policy_id").asString();

    Map<String, Object> second =
        policy("critical", List.of(matcher("severity", "in", List.of("critical"))), channelB);
    second.put("continue", true);
    second.put("group_by", List.of("app"));
    second.put("renotify_interval", "10m");
    ApiResponse b = operator.post(BASE + "/policies", second);
    assertThat(b.status()).as(b.toString()).isEqualTo(201);
    String idB = b.json().path("data").path("policy_id").asString();
    assertThat(b.json().path("data").path("position").asInt()).isEqualTo(1);
    assertThat(b.json().path("data").path("renotify_interval").asString()).isEqualTo("10m");

    assertThat(viewer.post(BASE + "/policies", policy("x", List.of())).status()).isEqualTo(403);
    assertThat(viewer.put(BASE + "/policies/" + idA, policy("x", List.of())).status())
        .isEqualTo(403);
    assertThat(viewer.delete(BASE + "/policies/" + idA).status()).isEqualTo(403);
    assertThat(
            viewer.put(BASE + "/policies/order", Map.of("policy_ids", List.of(idB, idA))).status())
        .isEqualTo(403);
    assertThat(policyNames()).containsExactly("payments", "critical");

    ApiResponse u =
        operator.put(
            BASE + "/policies/" + idA,
            policy("payments v2", List.of(matcher("team", "glob", "pay*")), channelA, channelB));
    assertThat(u.status()).as(u.toString()).isEqualTo(200);
    assertThat(u.json().path("data").path("version").asInt()).isEqualTo(2);
    assertThat(u.json().path("data").path("position").asInt()).isZero();

    ApiResponse o = operator.put(BASE + "/policies/order", Map.of("policy_ids", List.of(idB, idA)));
    assertThat(o.status()).as(o.toString()).isEqualTo(200);
    assertThat(policyNames()).containsExactly("critical", "payments v2");
    ApiResponse stale = operator.put(BASE + "/policies/order", Map.of("policy_ids", List.of(idA)));
    assertThat(stale.status()).as("not every policy: 409").isEqualTo(409);
    assertThat(details(stale)).containsEntry("policy_ids", "not_current");

    ApiResponse d = operator.delete(BASE + "/policies/" + idB);
    assertThat(d.status()).isEqualTo(204);
    ApiResponse left = viewer.get(BASE + "/policies");
    assertThat(left.json().path("data").path(0).path("position").asInt())
        .as("positions close up")
        .isZero();
    assertThat(operator.delete(BASE + "/policies/" + idB).status()).isEqualTo(404);

    assertThat(
            rows(
                "SELECT object_kind, action FROM argos.alert_policy_history"
                    + " ORDER BY changed_at, id"))
        .containsExactly(
            List.of("policy", "created"),
            List.of("policy", "created"),
            List.of("policy", "updated"),
            List.of("policy_order", "reordered"),
            List.of("policy", "deleted"));
    ApiResponse h = viewer.get(BASE + "/history?limit=10");
    assertThat(h.status()).isEqualTo(200);
    assertThat(h.json().path("data").path(0).path("action").asString()).isEqualTo("deleted");
    assertThat(h.json().path("data").path(0).path("changed_by_name").asString()).isNotEmpty();
    assertThat(
            rows(
                "SELECT action FROM argos.audit_logs WHERE target_type IN ('policy',"
                    + " 'inhibition', 'notification_policy') OR action ILIKE '%POLIC%'"
                    + " OR action ILIKE '%INHIBIT%'"))
        .as("no audit event (C-274 (6))")
        .isEmpty();
    assertThat(viewer.get(BASE + "/history?limit=500").status()).isEqualTo(400);
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-API-019b validation in the 14 §2.6 format (one detail per field) and limits: an unknown"
          + " channel, 9 matchers, a regular expression operator, 101 policies (limit_exceeded),"
          + " 51 inhibition rules, the channel delete refused while a policy uses it")
  void validationAndLimits() throws Exception {
    ApiResponse unknown =
        operator.post(BASE + "/policies", policy("x", List.of(), UUID.randomUUID().toString()));
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(unknown.json().path("error").path("code").asString()).isEqualTo("invalid_request");
    assertThat(details(unknown)).containsEntry("channels", "channel_not_found");
    List<Object> nine = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      nine.add(matcher("k" + i, "=", "v"));
    }
    Map<String, Object> bad = policy("x", nine);
    bad.put("group_by", List.of("Team"));
    ApiResponse many = operator.post(BASE + "/policies", bad);
    assertThat(details(many))
        .containsEntry("matchers", "too_many")
        .containsEntry("group_by", "invalid_key");
    ApiResponse regex =
        operator.post(BASE + "/policies", policy("x", List.of(matcher("app", "=~", "sh.*"))));
    assertThat(details(regex)).containsEntry("matchers[0].op", "invalid");

    int existing = policyNames().size();
    for (int i = existing; i < 100; i++) {
      ApiResponse r = operator.post(BASE + "/policies", policy("p" + i, List.of()));
      assertThat(r.status()).as(r.toString()).isEqualTo(201);
    }
    ApiResponse full = operator.post(BASE + "/policies", policy("p100", List.of()));
    assertThat(full.status()).isEqualTo(400);
    assertThat(full.json().path("error").path("code").asString()).isEqualTo("limit_exceeded");
    assertThat(details(full)).containsEntry("policies", "max_100");

    // The default network inhibition rules of PG V036 (docs/24 section 10) count toward the 50.
    int existingInhibitions = viewer.get(BASE + "/inhibitions").json().path("data").size();
    assertThat(existingInhibitions).isLessThan(50);
    for (int i = existingInhibitions; i < 50; i++) {
      ApiResponse r = operator.post(BASE + "/inhibitions", inhibition("i" + i));
      assertThat(r.status()).as(r.toString()).isEqualTo(201);
    }
    ApiResponse fullI = operator.post(BASE + "/inhibitions", inhibition("i50"));
    assertThat(fullI.status()).isEqualTo(400);
    assertThat(details(fullI)).containsEntry("inhibitions", "max_50");

    // Policy "payments v2" (order test) uses channel A.
    ApiResponse del = admin.delete("/api/v1/alerts/channels/" + channelA);
    assertThat(del.status()).as(del.toString()).isEqualTo(409);
    assertThat(details(del)).containsEntry("channel", "referenced_by_policy");

    // Clean up for the following tests: every policy and inhibition rule.
    for (JsonNode p : viewer.get(BASE + "/policies").json().path("data")) {
      assertThat(operator.delete(BASE + "/policies/" + p.path("policy_id").asString()).status())
          .isEqualTo(204);
    }
    for (JsonNode p : viewer.get(BASE + "/inhibitions").json().path("data")) {
      assertThat(
              operator.delete(BASE + "/inhibitions/" + p.path("inhibition_id").asString()).status())
          .isEqualTo(204);
    }
  }

  private static Map<String, Object> inhibition(String name) {
    Map<String, Object> i = new LinkedHashMap<>();
    i.put("name", name);
    i.put("source", List.of(matcher("metric", "=", "instance_state")));
    i.put("target", List.of(matcher("metric", "!=", "instance_state")));
    i.put("equal", List.of("app", "env", "instance"));
    return i;
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-API-019c inhibition rules CRUD (viewer 403 on writes) and the preview: a saved rule's"
          + " labels (built-in + own), per severity the matched policies in order, the channels with"
          + " their source (rule, policy; each once) and the inhibition rules that target it; a"
          + " label set alone; viewer may preview")
  void inhibitionsAndPreview() {
    ApiResponse i = operator.post(BASE + "/inhibitions", inhibition("instance down"));
    assertThat(i.status()).as(i.toString()).isEqualTo(201);
    String inhibitionId = i.json().path("data").path("inhibition_id").asString();
    assertThat(i.json().path("data").path("equal").size()).isEqualTo(3);
    assertThat(viewer.post(BASE + "/inhibitions", inhibition("x")).status()).isEqualTo(403);
    Map<String, Object> changed = inhibition("instance down (edited)");
    changed.put("enabled", false);
    ApiResponse e = operator.put(BASE + "/inhibitions/" + inhibitionId, changed);
    assertThat(e.status()).as(e.toString()).isEqualTo(200);
    assertThat(e.json().path("data").path("enabled").asBoolean()).isFalse();
    assertThat(
            operator
                .put(BASE + "/inhibitions/" + inhibitionId, inhibition("instance down"))
                .status())
        .isEqualTo(200);

    Map<String, Object> first =
        policy("payments", List.of(matcher("team", "=", "payments")), channelB, channelA);
    first.put("continue", true);
    String p1 =
        operator.post(BASE + "/policies", first).json().path("data").path("policy_id").asString();
    String p2 =
        operator
            .post(
                BASE + "/policies",
                policy("critical", List.of(matcher("severity", "=", "critical")), channelA))
            .json()
            .path("data")
            .path("policy_id")
            .asString();
    operator.post(
        BASE + "/policies", policy("never", List.of(matcher("app", "=", "other")), channelB));

    Map<String, Object> rule = new LinkedHashMap<>();
    rule.put("name", "p95 checkout");
    rule.put("target", Map.of("app_id", appId, "type", "app"));
    rule.put("metric", "response_time_p95");
    rule.put("condition", Map.of("operator", ">=", "warn", 1000, "critical", 3000));
    rule.put("channels", Map.of("warn", List.of(channelA), "critical", List.of()));
    rule.put("labels", Map.of("team", "payments"));
    ApiResponse saved = operator.post("/api/v1/alerts/rules", rule);
    assertThat(saved.status()).as(saved.toString()).isEqualTo(201);
    assertThat(saved.json().path("data").path("labels").path("team").asString())
        .isEqualTo("payments");
    Map<String, Object> reserved = new LinkedHashMap<>(rule);
    reserved.put("labels", Map.of("severity", "x"));
    ApiResponse refused = operator.post("/api/v1/alerts/rules", reserved);
    assertThat(refused.status()).isEqualTo(400);
    assertThat(details(refused)).containsEntry("labels.severity", "reserved_key");

    ApiResponse preview = viewer.post(BASE + "/preview", Map.of("rule", rule));
    assertThat(preview.status()).as(preview.toString()).isEqualTo(200);
    JsonNode results = preview.json().path("data").path("results");
    assertThat(results.size()).isEqualTo(2);
    JsonNode warn = results.path(0);
    assertThat(warn.path("severity").asString()).isEqualTo("warn");
    assertThat(warn.path("labels").path("app").asString()).isEqualTo(appName);
    assertThat(warn.path("labels").path("app_group").asString()).isEqualTo("retail");
    assertThat(warn.path("labels").path("env").asString()).isEqualTo("prod");
    assertThat(warn.path("labels").path("rule").asString()).isEqualTo("p95 checkout");
    assertThat(warn.path("labels").path("target_type").asString()).isEqualTo("app");
    assertThat(warn.path("labels").path("team").asString()).isEqualTo("payments");
    assertThat(warn.path("matched_policies").size()).isEqualTo(1);
    assertThat(warn.path("matched_policies").path(0).path("policy_id").asString()).isEqualTo(p1);
    assertThat(warn.path("channels").path(0).path("channel_id").asString()).isEqualTo(channelA);
    assertThat(warn.path("channels").path(0).path("source").asString()).isEqualTo("rule");
    assertThat(warn.path("channels").path(1).path("channel_id").asString()).isEqualTo(channelB);
    assertThat(warn.path("channels").path(1).path("policy_id").asString()).isEqualTo(p1);
    assertThat(warn.path("channels").size()).as("channel A once").isEqualTo(2);
    assertThat(warn.path("inhibition_rules").path(0).path("inhibition_id").asString())
        .isEqualTo(inhibitionId);
    assertThat(warn.path("inhibited_by").isNull()).as("no active source").isTrue();
    JsonNode crit = results.path(1);
    assertThat(crit.path("severity").asString()).isEqualTo("critical");
    assertThat(crit.path("matched_policies").size())
        .as("payments continues to critical")
        .isEqualTo(2);
    assertThat(crit.path("matched_policies").path(1).path("policy_id").asString()).isEqualTo(p2);
    assertThat(crit.path("channels").path(0).path("source").asString()).isEqualTo("policy");

    ApiResponse labels =
        viewer.post(
            BASE + "/preview", Map.of("labels", Map.of("severity", "critical", "app", "x")));
    assertThat(labels.status()).as(labels.toString()).isEqualTo(200);
    JsonNode only = labels.json().path("data").path("results").path(0);
    assertThat(only.path("severity").asString()).isEqualTo("critical");
    assertThat(only.path("matched_policies").path(0).path("policy_id").asString()).isEqualTo(p2);
    assertThat(viewer.post(BASE + "/preview", Map.of()).status()).isEqualTo(400);
    assertThat(details(viewer.post(BASE + "/preview", Map.of("labels", Map.of("Bad", "x")))))
        .containsEntry("labels.Bad", "invalid_key");
    // Network device monitoring inserts default inhibition rules with fixed 6e646d00- ids (V036).
    int own = 0;
    for (JsonNode inh : viewer.get(BASE + "/inhibitions").json().path("data")) {
      if (!inh.path("inhibition_id").asString().startsWith("6e646d00-")) {
        own++;
      }
    }
    assertThat(own).isEqualTo(1);
    assertThat(operator.delete(BASE + "/inhibitions/" + inhibitionId).status()).isEqualTo(204);
  }
}
