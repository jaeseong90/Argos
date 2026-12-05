/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JSON of notification policies, inhibition rules and rule labels (ADR-0010 C-274): limits and
 * validation errors in the 14 §2.6 format ({@code 400 invalid_request}, one detail per field), and
 * the canonical form.
 */
@Tag("req:F-S17")
@Tag("req:SEC-39")
class RoutingCodecTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static JsonNode json(Object o) {
    return JSON.valueToTree(o);
  }

  private static Map<String, Object> matcher(String label, String op, Object value) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("label", label);
    m.put("op", op);
    m.put(op.equals("in") ? "values" : "value", value);
    return m;
  }

  private static Map<String, Object> policy() {
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("name", "payments to on-call");
    p.put(
        "matchers",
        List.of(matcher("team", "=", "payments"), matcher("env", "in", List.of("prod"))));
    p.put("channels", List.of(UUID.randomUUID().toString()));
    p.put("continue", true);
    p.put("group_by", List.of("app", "team"));
    p.put("renotify_interval", "15m");
    return p;
  }

  /** The details of the 400 a body answers. */
  private static Map<String, String> details(Runnable parse) {
    try {
      parse.run();
    } catch (ApiException e) {
      assertThat(e.errorCode()).isEqualTo(ErrorCode.INVALID_REQUEST);
      Map<String, String> out = new LinkedHashMap<>();
      e.details().forEach(d -> out.put(d.field(), d.reason()));
      return out;
    }
    throw new AssertionError("no ApiException");
  }

  @Test
  @DisplayName(
      "T-SV-060c a valid policy parses and its canonical JSON parses to the same policy"
          + " (matchers, channels, continue, group_by, renotify_interval)")
  void policyRoundTrip() {
    RoutingCodec.PolicySpec p = RoutingCodec.parsePolicy(json(policy()));
    assertThat(p.name()).isEqualTo("payments to on-call");
    assertThat(p.enabled()).isTrue();
    assertThat(p.matchers()).hasSize(2);
    assertThat(p.matchers().get(1).op()).isEqualTo(LabelMatcher.Op.IN);
    assertThat(p.continueMatching()).isTrue();
    assertThat(p.groupBy()).containsExactly("app", "team");
    assertThat(p.renotifyInterval()).isEqualTo(Duration.ofMinutes(15));
    RoutingCodec.PolicySpec again = RoutingCodec.parsePolicy(RoutingCodec.toJson(p));
    assertThat(again).isEqualTo(p);

    Map<String, Object> minimal = new LinkedHashMap<>();
    minimal.put("name", "catch-all");
    RoutingCodec.PolicySpec m = RoutingCodec.parsePolicy(json(minimal));
    assertThat(m.matchers()).isEmpty();
    assertThat(m.channels()).isEmpty();
    assertThat(m.continueMatching()).isFalse();
    assertThat(m.groupBy()).isNull();
    assertThat(m.renotifyInterval()).isNull();
    assertThat(RoutingCodec.toJson(m).path("group_by").isNull()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-060c policy limits and errors: matchers ≤ 8, in values ≤ 20, channels ≤ 10, group_by ≤"
          + " 10, glob 1 to 64 characters, label keys [a-z_][a-z0-9_]{0,31}, renotify 0s or ≥ 5m,"
          + " unknown fields, a value for in / values for =, one detail per field")
  void policyLimits() {
    Map<String, Object> p = policy();
    List<Object> nine = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      nine.add(matcher("k" + i, "=", "v"));
    }
    p.put("matchers", nine);
    assertThat(details(() -> RoutingCodec.parsePolicy(json(p))))
        .containsEntry("matchers", "too_many");

    p.put("matchers", List.of(matcher("env", "in", java.util.Collections.nCopies(21, "x"))));
    assertThat(details(() -> RoutingCodec.parsePolicy(json(p))))
        .containsEntry("matchers[0].values", "too_many");

    List<String> eleven = new ArrayList<>();
    for (int i = 0; i < 11; i++) {
      eleven.add(UUID.randomUUID().toString());
    }
    Map<String, Object> q = policy();
    q.put("channels", eleven);
    q.put("group_by", java.util.Collections.nCopies(11, "app"));
    q.put("renotify_interval", "1m");
    q.put("matchers", List.of(matcher("app", "glob", "x".repeat(65)), matcher("Bad", "=", "x")));
    q.put("color", "red");
    assertThat(details(() -> RoutingCodec.parsePolicy(json(q))))
        .containsEntry("channels", "too_many")
        .containsEntry("group_by", "too_many")
        .containsEntry("renotify_interval", "out_of_range")
        .containsEntry("matchers[0].value", "invalid_value")
        .containsEntry("matchers[1].label", "invalid_key")
        .containsEntry("color", "unknown_field");

    Map<String, Object> r = policy();
    Map<String, Object> both = matcher("env", "in", List.of("prod"));
    both.put("value", "prod");
    r.put("matchers", List.of(both, matcher("env", "~=", "x"), matcher("env", "=", "")));
    r.put("name", " ");
    r.put("channels", List.of("not-a-uuid"));
    assertThat(details(() -> RoutingCodec.parsePolicy(json(r))))
        .containsEntry("matchers[0].value", "not_for_op")
        .containsEntry("matchers[1].op", "invalid")
        .containsEntry("matchers[2].value", "invalid_value")
        .containsEntry("name", "length")
        .containsEntry("channels", "invalid_channel_id");

    Map<String, Object> ok = policy();
    ok.put("renotify_interval", "0s");
    assertThat(RoutingCodec.parsePolicy(json(ok)).renotifyInterval()).isZero();
    ok.put("matchers", java.util.Collections.nCopies(8, matcher("app", "glob", "x".repeat(64))));
    ok.put("group_by", List.of());
    assertThat(RoutingCodec.parsePolicy(json(ok)).groupBy()).isEmpty();
    ok.put("policy_id", UUID.randomUUID().toString());
    ok.put("position", 3);
    ok.put("version", 2);
    assertThat(RoutingCodec.parsePolicy(json(ok)).name())
        .as("response fields are accepted and ignored")
        .isEqualTo("payments to on-call");
  }

  @Test
  @Tag("req:SEC-96")
  @DisplayName(
      "T-API-027a policy team and user targets: teams ≤ 10, users ≤ 20, UUIDs each once, canonical"
          + " JSON round trip; a stored policy without them reads as none")
  void policyTeamAndUserTargets() {
    Map<String, Object> p = policy();
    UUID team = UUID.randomUUID();
    UUID user = UUID.randomUUID();
    p.put("teams", List.of(team.toString(), team.toString()));
    p.put("users", List.of(user.toString()));
    RoutingCodec.PolicySpec spec = RoutingCodec.parsePolicy(json(p));
    assertThat(spec.teams()).containsExactly(team);
    assertThat(spec.users()).containsExactly(user);
    assertThat(RoutingCodec.parsePolicy(RoutingCodec.toJson(spec))).isEqualTo(spec);
    assertThat(spec.toPolicy(UUID.randomUUID(), 0).targetsTeam(team)).isTrue();
    assertThat(spec.toPolicy(UUID.randomUUID(), 0).targetsUser(user)).isTrue();

    List<String> eleven = new ArrayList<>();
    List<String> twentyOne = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      if (i < 11) {
        eleven.add(UUID.randomUUID().toString());
      }
      twentyOne.add(UUID.randomUUID().toString());
    }
    Map<String, Object> q = policy();
    q.put("teams", eleven);
    q.put("users", twentyOne);
    assertThat(details(() -> RoutingCodec.parsePolicy(json(q))))
        .containsEntry("teams", "too_many")
        .containsEntry("users", "too_many");
    Map<String, Object> r = policy();
    r.put("teams", List.of("x"));
    r.put("users", "nobody");
    assertThat(details(() -> RoutingCodec.parsePolicy(json(r))))
        .containsEntry("teams", "invalid_team_id")
        .containsEntry("users", "invalid");

    Map<String, Object> before = policy();
    RoutingCodec.PolicySpec old = RoutingCodec.parsePolicy(json(before));
    assertThat(old.teams()).isEmpty();
    assertThat(old.users()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-060c inhibition rules: source and target 1 to 8 conditions, equal ≤ 10 valid labels;"
          + " canonical JSON round trip")
  void inhibitions() {
    Map<String, Object> i = new LinkedHashMap<>();
    i.put("name", "instance down");
    i.put("source", List.of(matcher("metric", "=", "instance_state")));
    i.put("target", List.of(matcher("metric", "!=", "instance_state")));
    i.put("equal", List.of("app", "env", "instance"));
    RoutingCodec.InhibitionSpec spec = RoutingCodec.parseInhibition(json(i));
    assertThat(spec.equal()).containsExactly("app", "env", "instance");
    assertThat(RoutingCodec.parseInhibition(RoutingCodec.toJson(spec))).isEqualTo(spec);

    Map<String, Object> bad = new LinkedHashMap<>();
    bad.put("name", "x");
    bad.put("source", List.of());
    bad.put("equal", List.of("App"));
    assertThat(details(() -> RoutingCodec.parseInhibition(json(bad))))
        .containsEntry("source", "required")
        .containsEntry("target", "required")
        .containsEntry("equal", "invalid_key");
  }

  @Test
  @DisplayName(
      "T-SV-060c reorder: every id once (duplicates, bad ids, more than 100 refused); preview label"
          + " sets: at most 20 valid keys with 1 to 256 character values")
  void orderAndLabelSets() {
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    assertThat(
            RoutingCodec.parseOrder(
                json(Map.of("policy_ids", List.of(a.toString(), b.toString()))), 100))
        .containsExactly(a, b);
    assertThat(
            details(
                () ->
                    RoutingCodec.parseOrder(
                        json(Map.of("policy_ids", List.of(a.toString(), a.toString()))), 100)))
        .containsEntry("policy_ids", "duplicate");
    assertThat(
            details(() -> RoutingCodec.parseOrder(json(Map.of("policy_ids", List.of("x"))), 100)))
        .containsEntry("policy_ids", "invalid_id");
    assertThat(details(() -> RoutingCodec.parseOrder(json(Map.of()), 100)))
        .containsEntry("policy_ids", "required");

    assertThat(
            RoutingCodec.parseLabelSet(json(Map.of("team", "a", "instance", "shop-1")), "labels"))
        .containsEntry("instance", "shop-1");
    Map<String, String> many = new LinkedHashMap<>();
    for (int i = 0; i < 21; i++) {
      many.put("k" + i, "v");
    }
    assertThat(details(() -> RoutingCodec.parseLabelSet(json(many), "labels")))
        .containsEntry("labels", "too_many");
    assertThat(details(() -> RoutingCodec.parseLabelSet(json(Map.of("A", "x", "b", "")), "labels")))
        .containsEntry("labels.A", "invalid_key")
        .containsEntry("labels.b", "invalid_value");
  }

  @Test
  @DisplayName(
      "T-SV-060d rule labels: at most 10, keys [a-z_][a-z0-9_]{0,31}, the built-in names reserved,"
          + " values 1 to 64 characters without control characters; stored sorted and round-trip"
          + " through the rule codec; a rule without labels has {}")
  void ruleLabels() {
    Map<String, Object> rule = new LinkedHashMap<>();
    rule.put("name", "r");
    rule.put("target", Map.of("app_id", 1, "type", "app"));
    rule.put("metric", "error_rate");
    rule.put("condition", Map.of("operator", ">=", "warn", 0.05));
    rule.put("labels", Map.of("team", "payments", "tier", "1"));
    RuleSpec spec = RuleCodec.parse(json(rule));
    assertThat(spec.labels())
        .containsExactly(Map.entry("team", "payments"), Map.entry("tier", "1"));
    assertThat(RuleCodec.parse(RuleCodec.toJson(spec)).labels()).isEqualTo(spec.labels());
    assertThat(spec.withEnabled(false).labels()).isEqualTo(spec.labels());

    rule.remove("labels");
    assertThat(RuleCodec.toJson(RuleCodec.parse(json(rule))).path("labels").isEmpty()).isTrue();

    Map<String, String> eleven = new LinkedHashMap<>();
    for (int i = 0; i < 11; i++) {
      eleven.put("k" + i, "v");
    }
    rule.put("labels", eleven);
    assertThat(details(() -> RuleCodec.parse(json(rule)))).containsEntry("labels", "too_many");
    Map<String, Object> bad = new LinkedHashMap<>();
    bad.put("severity", "x");
    bad.put("Team", "x");
    bad.put("tier", "x".repeat(65));
    bad.put("zone", "a\nb");
    bad.put("num", 3);
    rule.put("labels", bad);
    assertThat(details(() -> RuleCodec.parse(json(rule))))
        .containsEntry("labels.severity", "reserved_key")
        .containsEntry("labels.Team", "invalid_key")
        .containsEntry("labels.tier", "length")
        .containsEntry("labels.zone", "control_character")
        .containsEntry("labels.num", "not_a_string");
  }
}
