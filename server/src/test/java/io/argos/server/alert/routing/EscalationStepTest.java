/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.api.error.ApiException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * The escalation steps of policies and teams and the rule options of ADR-0010 C-285 (3), (6), (8):
 * validation, limits and the stored JSON.
 */
@Tag("req:F-S17")
class EscalationStepTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String CH = UUID.randomUUID().toString();

  private static List<EscalationStep> parse(String json, int max) {
    return EscalationStep.parse(JSON.readTree(json), "escalation", max);
  }

  private static String detail(Runnable r) {
    try {
      r.run();
    } catch (ApiException e) {
      return e.details().get(0).field() + ":" + e.details().get(0).reason();
    }
    throw new AssertionError("no ApiException");
  }

  @Test
  @DisplayName(
      "T-SV-081c steps: after_minutes 5 to 1,440 rising, include_warn default false, at most 3"
          + " (policy) or 2 (team), targets at most 10 channels, 10 teams, 20 users; stored JSON"
          + " round-trips")
  void validation() {
    List<EscalationStep> ok =
        parse(
            "[{\"after_minutes\":5,\"channels\":[\""
                + CH
                + "\"]},{\"after_minutes\":30,"
                + "\"include_warn\":true}]",
            3);
    assertThat(ok).hasSize(2);
    assertThat(ok.get(0).includeWarn()).isFalse();
    assertThat(ok.get(0).applies(false)).isFalse();
    assertThat(ok.get(0).applies(true)).isTrue();
    assertThat(ok.get(1).empty()).isTrue();
    assertThat(parse(EscalationStep.toJson(ok).toString(), 3)).isEqualTo(ok);
    assertThat(detail(() -> parse("[{\"after_minutes\":4}]", 3)))
        .isEqualTo("escalation[0].after_minutes:out_of_range");
    assertThat(detail(() -> parse("[{\"after_minutes\":1441}]", 3)))
        .isEqualTo("escalation[0].after_minutes:out_of_range");
    assertThat(detail(() -> parse("[{\"after_minutes\":30},{\"after_minutes\":30}]", 3)))
        .isEqualTo("escalation[1].after_minutes:not_ascending");
    assertThat(
            detail(
                () ->
                    parse(
                        "[{\"after_minutes\":5},{\"after_minutes\":10},{\"after_minutes\":15}]",
                        EscalationStep.MAX_TEAM_STEPS)))
        .isEqualTo("escalation:too_many");
    assertThat(detail(() -> parse("[{\"after_minutes\":5,\"users\":[\"x\"]}]", 3)))
        .isEqualTo("escalation[0].users:invalid_id");
    assertThat(detail(() -> parse("[{\"after_minutes\":5,\"pager\":true}]", 3)))
        .isEqualTo("escalation[0].pager:unknown_field");
    StringBuilder many = new StringBuilder("[{\"after_minutes\":5,\"channels\":[");
    for (int i = 0; i < 11; i++) {
      many.append(i == 0 ? "" : ",").append('"').append(UUID.randomUUID()).append('"');
    }
    many.append("]}]");
    assertThat(detail(() -> parse(many.toString(), 3)))
        .isEqualTo("escalation[0].channels:too_many");
  }

  @Test
  @DisplayName(
      "T-SV-081c a policy keeps its escalation steps and renotify_max (0 to 100) in its stored"
          + " spec")
  void policySpec() {
    RoutingCodec.PolicySpec p =
        RoutingCodec.parsePolicy(
            JSON.readTree(
                "{\"name\":\"p\",\"renotify_max\":3,\"escalation\":[{\"after_minutes\":10,"
                    + "\"channels\":[\""
                    + CH
                    + "\"]}]}"));
    assertThat(p.renotifyMax()).isEqualTo(3);
    assertThat(p.escalation()).hasSize(1);
    RoutingCodec.PolicySpec back = RoutingCodec.parsePolicy(RoutingCodec.toJson(p));
    assertThat(back).isEqualTo(p);
    assertThatThrownBy(
            () -> RoutingCodec.parsePolicy(JSON.readTree("{\"name\":\"p\",\"renotify_max\":101}")))
        .isInstanceOf(ApiException.class);
  }

  @Test
  @DisplayName(
      "T-SV-083c rule options: renotify_max 0 to 100, on_fire_capture none/thread_dump/"
          + "thread_dump_and_histogram (not for a server rule), declare_incident off/on_critical;"
          + " defaults and canonical JSON")
  void ruleOptions() {
    String base =
        "{\"name\":\"r\",\"target\":{\"app_id\":1,\"type\":\"app\"},\"metric\":\"error_rate\","
            + "\"condition\":{\"operator\":\">=\",\"critical\":0.2}";
    RuleSpec plain = RuleCodec.parse(JSON.readTree(base + "}"));
    assertThat(plain.options()).isEqualTo(RuleSpec.Options.DEFAULT);
    assertThat(RuleCodec.toJson(plain).path("on_fire_capture").asString()).isEqualTo("none");
    RuleSpec set =
        RuleCodec.parse(
            JSON.readTree(
                base
                    + ",\"renotify_max\":5,\"on_fire_capture\":\"thread_dump_and_histogram\","
                    + "\"declare_incident\":\"on_critical\"}"));
    assertThat(set.options().renotifyMax()).isEqualTo(5);
    assertThat(set.options().onFireCapture()).isEqualTo(RuleSpec.Capture.THREAD_DUMP_AND_HISTOGRAM);
    assertThat(set.options().declareIncident()).isEqualTo(RuleSpec.DeclareIncident.ON_CRITICAL);
    assertThat(RuleCodec.parse(RuleCodec.toJson(set))).isEqualTo(set);
    assertThat(detail(() -> RuleCodec.parse(JSON.readTree(base + ",\"renotify_max\":101}"))))
        .isEqualTo("renotify_max:out_of_range");
    String server =
        "{\"name\":\"s\",\"target\":{\"type\":\"server\"},\"metric\":\"argos_server_ingest_lag_seconds\","
            + "\"condition\":{\"operator\":\">=\",\"warn\":30},\"on_fire_capture\":\"thread_dump\"}";
    assertThat(detail(() -> RuleCodec.parse(JSON.readTree(server))))
        .isEqualTo("on_fire_capture:not_for_target");
  }
}
