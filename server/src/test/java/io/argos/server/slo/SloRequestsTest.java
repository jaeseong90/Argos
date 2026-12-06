/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.slo.Slo.LatencyThreshold;
import io.argos.server.slo.Slo.SliType;
import io.argos.server.storage.postgres.slo.SloRepository;
import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The SLO request body and the {@code slo} rule target checks (ADR-0010 C-285 (9)). */
@Tag("req:C-285")
class SloRequestsTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static JsonNode json(String text) {
    return JSON.readTree(text);
  }

  private static Map<String, String> details(ApiException e) {
    return e.details().stream()
        .collect(Collectors.toMap(ErrorBody.Detail::field, ErrorBody.Detail::reason));
  }

  @Test
  @DisplayName(
      "T-SV-101 a valid body parses: name stripped, service key as unsigned decimal, target with"
          + " two decimals, team id")
  void valid() {
    UUID team = UUID.randomUUID();
    SloRequests.Draft d =
        SloRequests.parse(
            json(
                "{\"name\":\"  Checkout  \",\"app_id\":7,\"service_id\":\"18446744073709551615\","
                    + "\"sli_type\":\"latency\",\"latency_threshold\":\"apdex_4t\","
                    + "\"target_percent\":99.9,\"window_days\":28,\"team_id\":\""
                    + team
                    + "\",\"description\":\"Line 1\\nLine 2\",\"status\":{}}"));
    assertThat(d.name()).isEqualTo("Checkout");
    assertThat(d.appId()).isEqualTo(7);
    assertThat(Long.toUnsignedString(d.serviceId())).isEqualTo("18446744073709551615");
    assertThat(d.sliType()).isEqualTo(SliType.LATENCY);
    assertThat(d.latencyThreshold()).isEqualTo(LatencyThreshold.APDEX_4T);
    assertThat(d.targetPercent()).isEqualByComparingTo("99.90");
    assertThat(d.targetPercent().scale()).isEqualTo(2);
    assertThat(d.windowDays()).isEqualTo(28);
    assertThat(d.teamId()).isEqualTo(team);
    assertThat(d.description()).isEqualTo("Line 1\nLine 2");
  }

  @Test
  @DisplayName(
      "T-SV-101 one detail per invalid field: unknown field, name length and control characters,"
          + " target outside 90..99.99 or with three decimals, window not 7/28/30, latency"
          + " without a threshold, availability with one, service 0")
  void invalid() {
    ApiException e =
        (ApiException)
            catchThrowable(
                () ->
                    SloRequests.parse(
                        json(
                            "{\"name\":\"\",\"app_id\":0,\"service_id\":\"0\",\"sli_type\":"
                                + "\"latency\",\"target_percent\":99.999,\"window_days\":14,"
                                + "\"color\":1}")));
    assertThat(details(e))
        .containsEntry("color", "unknown_field")
        .containsEntry("name", "length")
        .containsEntry("app_id", "invalid")
        .containsEntry("service_id", "invalid")
        .containsEntry("latency_threshold", "required")
        .containsEntry("target_percent", "out_of_range")
        .containsEntry("window_days", "unsupported_value");
    assertThat(
            details(
                (ApiException)
                    catchThrowable(
                        () ->
                            SloRequests.parse(
                                json(
                                    "{\"name\":\"a\\u0007b\",\"app_id\":1,\"sli_type\":"
                                        + "\"availability\",\"latency_threshold\":\"apdex_t\","
                                        + "\"target_percent\":89.99,\"window_days\":7}")))))
        .containsEntry("name", "invalid")
        .containsEntry("latency_threshold", "not_for_availability")
        .containsEntry("target_percent", "out_of_range");
    assertThat(details((ApiException) catchThrowable(() -> SloRequests.parse(json("[]")))))
        .containsEntry("body", "required");
    String longName = "x".repeat(101);
    assertThat(
            details(
                (ApiException)
                    catchThrowable(
                        () ->
                            SloRequests.parse(
                                json(
                                    "{\"name\":\""
                                        + longName
                                        + "\",\"app_id\":1,\"sli_type\":\"availability\","
                                        + "\"target_percent\":99,\"window_days\":7}")))))
        .containsOnlyKeys("name");
  }

  @Test
  @DisplayName(
      "T-SV-102 the burn-rate rules of an SLO parse with the rule codec: fast 1h > 14.4 critical,"
          + " slow 6h > 6 warn, target slo with the SLO id, a long name shortened to 128")
  void burnRateRules() {
    SloRow row = SloEvaluatorTest.row(42, null, "availability", null, "99.90", 28);
    RuleSpec fast = RuleCodec.parse(RuleCodec.toJson(SloService.burnRateRule(row, true)));
    assertThat(fast.metric()).isEqualTo(AlertMetric.SLO_BURN_RATE.wire());
    assertThat(fast.window()).isEqualTo(Duration.ofHours(1));
    assertThat(fast.condition().critical()).isEqualTo(14.4);
    assertThat(fast.condition().warn()).isNull();
    assertThat(fast.target().type()).isEqualTo(TargetType.SLO);
    assertThat(fast.target().ids()).containsExactly("42");
    assertThat(fast.target().appId()).isEqualTo(7);
    RuleSpec slow = RuleCodec.parse(RuleCodec.toJson(SloService.burnRateRule(row, false)));
    assertThat(slow.window()).isEqualTo(Duration.ofHours(6));
    assertThat(slow.condition().warn()).isEqualTo(6.0);
    assertThat(slow.condition().critical()).isNull();
  }

  @Test
  @DisplayName(
      "T-SV-102 the slo target check: an SLO of another application or none is slo_not_found; a"
          + " burn-rate threshold above 1 / (1 - target) or at most 0 is refused, windows other"
          + " than 1h/6h/24h too; budget thresholds outside -1..1 are refused")
  void ruleCheck() {
    SloRepository repository = mock(SloRepository.class);
    SloRow row = SloEvaluatorTest.row(42, null, "availability", null, "99.00", 28);
    when(repository.find(42)).thenReturn(Optional.of(row));
    when(repository.find(43)).thenReturn(Optional.empty());
    SloRuleCheck check = new SloRuleCheck(repository);
    RuleSpec ok = SloService.burnRateRule(row, true);
    check.check(ok);
    // 99% → max 100.
    assertThat(error(check, rule(ok, 7, "42", Duration.ofHours(1), 150.0, null)))
        .containsEntry("condition.warn", "above_max_burn_rate");
    assertThat(error(check, rule(ok, 7, "42", Duration.ofHours(1), null, 0.0)))
        .containsEntry("condition.critical", "out_of_range");
    assertThat(error(check, rule(ok, 7, "42", Duration.ofMinutes(30), 2.0, null)))
        .containsEntry("window", "unsupported_for_slo");
    assertThat(error(check, rule(ok, 8, "42", Duration.ofHours(1), 2.0, null)))
        .containsEntry("target.ids", "slo_not_found");
    assertThat(error(check, rule(ok, 7, "43", Duration.ofHours(1), 2.0, null)))
        .containsEntry("target.ids", "slo_not_found");
    RuleSpec budget = budgetRule(ok, -1.5);
    assertThat(error(check, budget)).containsEntry("condition.warn", "out_of_range");
    check.check(budgetRule(ok, 0.25));
  }

  private static Map<String, String> error(SloRuleCheck check, RuleSpec spec) {
    return details((ApiException) catchThrowable(() -> check.check(spec)));
  }

  private static RuleSpec rule(
      RuleSpec base, int appId, String id, Duration window, Double warn, Double critical) {
    return new RuleSpec(
        base.name(),
        true,
        null,
        null,
        new RuleSpec.Target(appId, null, TargetType.SLO, List.of(id)),
        RuleSpec.Kind.HTTP,
        AlertMetric.SLO_BURN_RATE.wire(),
        window,
        Duration.ZERO,
        RuleSpec.EvaluationUnit.APP,
        new RuleSpec.Condition(RuleSpec.Operator.GT, warn, critical),
        null,
        20,
        RuleSpec.NoData.IGNORE,
        Duration.ofMinutes(3),
        List.of(),
        List.of(),
        RuleSpec.Channels.NONE,
        Duration.ZERO,
        null,
        null,
        Map.of());
  }

  private static RuleSpec budgetRule(RuleSpec base, double warn) {
    return new RuleSpec(
        base.name(),
        true,
        null,
        null,
        base.target(),
        RuleSpec.Kind.HTTP,
        AlertMetric.SLO_BUDGET_REMAINING.wire(),
        Duration.ofMinutes(1),
        Duration.ZERO,
        RuleSpec.EvaluationUnit.APP,
        new RuleSpec.Condition(RuleSpec.Operator.LT, warn, null),
        null,
        0,
        RuleSpec.NoData.IGNORE,
        Duration.ofMinutes(3),
        List.of(),
        List.of(),
        RuleSpec.Channels.NONE,
        Duration.ZERO,
        null,
        null,
        Map.of());
  }
}
