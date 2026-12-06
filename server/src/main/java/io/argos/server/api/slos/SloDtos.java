/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.slos;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.AlertRuleService.RuleView;
import io.argos.server.alert.rule.RuleDurations;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.slo.BurnWindow;
import io.argos.server.slo.SloMath;
import io.argos.server.slo.SloService;
import io.argos.server.slo.SloStatus;
import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The JSON of {@code /api/v1/slos} (ADR-0010 C-285 (9), 14 §4.21). Ratios are 0..1 ({@code sli},
 * {@code budget_remaining} may be negative when the budget is overspent); targets are percentages
 * (99.9); burn rates are multiples (1 spends the budget exactly over the window). A value that
 * needs a request is null without one (no data, never 0 or 100%).
 */
public final class SloDtos {

  private SloDtos() {}

  /** The request body of {@code POST /slos} and {@code PUT /slos/{sloId}} (documentation). */
  @Schema(name = "SloRequest")
  public record Request(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "1 to 100 characters, one line")
          String name,
      @Schema(description = "At most 1,000 characters, plain text") @Nullable String description,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The application; it cannot change on PUT")
          @JsonProperty("app_id")
          int appId,
      @Schema(description = "One service of the application (its key), or null for all of them")
          @JsonProperty("service_id")
          @Nullable String serviceId,
      @Schema(description = "Null, or the application's environment") @Nullable String env,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"availability", "latency"},
              description =
                  "availability: non-error requests / all (the error of the error rate); latency:"
                      + " requests at or under latency_threshold / all")
          @JsonProperty("sli_type")
          String sliType,
      @Schema(
              allowableValues = {"apdex_t", "apdex_4t"},
              description =
                  "Required for latency, absent for availability: apdex_t = elapsed at or under"
                      + " the Apdex T stamped on each request at receipt (the service's override or"
                      + " the application's T), apdex_4t = at or under 4 T")
          @JsonProperty("latency_threshold")
          @Nullable String latencyThreshold,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              minimum = "90",
              maximum = "99.99",
              description = "Percent, at most two decimals")
          @JsonProperty("target_percent")
          double targetPercent,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The rolling window in days: 7, 28 or 30")
          @JsonProperty("window_days")
          int windowDays,
      @Schema(description = "The owning team (GET /teams), or null") @JsonProperty("team_id")
          @Nullable String teamId) {}

  /**
   * The burn rates of the windows ending now; null without a request in a window.
   *
   * @param m5 5 minutes
   * @param m30 30 minutes
   * @param h1 1 hour
   * @param h6 6 hours
   * @param h24 24 hours
   */
  @Schema(name = "SloBurnRates")
  public record BurnRates(
      @JsonProperty("5m") @Nullable Double m5,
      @JsonProperty("30m") @Nullable Double m30,
      @JsonProperty("1h") @Nullable Double h1,
      @JsonProperty("6h") @Nullable Double h6,
      @JsonProperty("24h") @Nullable Double h24) {}

  /**
   * The computed state of an SLO.
   *
   * @param state healthy, at_risk, exhausted or no_data
   * @param sli good / total over the window, null without a request
   * @param total requests of the window
   * @param good good requests of the window
   * @param bad bad requests of the window
   * @param allowedBad the bad requests the budget allows over the window
   * @param budgetRemaining 1 − bad / allowed bad (negative when overspent), null without a request
   * @param burnRates the burn rates
   * @param windowFrom the window start
   * @param windowTo the window end
   * @param evaluatedAt when the values were computed; null when they could not be (storage
   *     unavailable), every value then empty
   */
  @Schema(name = "SloStatus")
  public record Status(
      @Schema(allowableValues = {"healthy", "at_risk", "exhausted", "no_data"}) String state,
      @Nullable Double sli,
      long total,
      long good,
      long bad,
      @JsonProperty("allowed_bad") double allowedBad,
      @JsonProperty("budget_remaining") @Nullable Double budgetRemaining,
      @JsonProperty("burn_rates") BurnRates burnRates,
      @JsonProperty("window_from") Instant windowFrom,
      @JsonProperty("window_to") Instant windowTo,
      @JsonProperty("evaluated_at") @Nullable Instant evaluatedAt) {

    static Status of(@Nullable SloStatus s, SloRow row, Instant now) {
      if (s == null) {
        return new Status(
            SloMath.State.NO_DATA.wire(),
            null,
            0,
            0,
            0,
            0,
            null,
            new BurnRates(null, null, null, null, null),
            SloMath.windowStart(now, row.windowDays()),
            SloMath.windowEnd(now),
            null);
      }
      return new Status(
          s.state().wire(),
          s.sli(),
          s.total(),
          s.good(),
          s.bad(),
          s.allowedBad(),
          s.remaining(),
          new BurnRates(
              s.burnRate(BurnWindow.M5),
              s.burnRate(BurnWindow.M30),
              s.burnRate(BurnWindow.H1),
              s.burnRate(BurnWindow.H6),
              s.burnRate(BurnWindow.H24)),
          s.windowFrom(),
          s.windowTo(),
          s.evaluatedAt());
    }
  }

  /** One SLO. */
  @Schema(name = "Slo")
  public record Slo(
      long id,
      String name,
      @Nullable String description,
      @JsonProperty("app_id") int appId,
      @JsonProperty("app_name") @ArgosUntrusted String appName,
      @JsonProperty("app_env") @ArgosUntrusted String appEnv,
      @JsonProperty("service_id") @Nullable String serviceId,
      @JsonProperty("service_name") @ArgosUntrusted @Nullable String serviceName,
      @ArgosUntrusted @Nullable String env,
      @Schema(allowableValues = {"availability", "latency"}) @JsonProperty("sli_type")
          String sliType,
      @Schema(allowableValues = {"apdex_t", "apdex_4t"}) @JsonProperty("latency_threshold")
          @Nullable String latencyThreshold,
      @JsonProperty("target_percent") double targetPercent,
      @JsonProperty("window_days") int windowDays,
      @JsonProperty("team_id") @Nullable String teamId,
      @JsonProperty("team_name") @Nullable String teamName,
      @Schema(description = "1 / (1 - target): the burn rate when every request is bad")
          @JsonProperty("max_burn_rate")
          double maxBurnRate,
      Status status,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt) {

    static Slo of(SloService.View v, Instant now) {
      SloRow r = v.row();
      return new Slo(
          r.id(),
          r.name(),
          r.description(),
          r.appId(),
          r.appName(),
          r.appEnv(),
          r.serviceId() == null ? null : Long.toUnsignedString(r.serviceId()),
          v.serviceName(),
          r.env(),
          r.sliType(),
          r.latencyThreshold(),
          r.targetPercent().doubleValue(),
          r.windowDays(),
          r.teamId() == null ? null : r.teamId().toString(),
          r.teamName(),
          SloMath.maxBurnRate(r.targetPercent()),
          Status.of(v.status(), r, now),
          r.createdAt(),
          r.updatedAt());
    }
  }

  /**
   * An alert rule of an SLO.
   *
   * @param id the rule id
   * @param name its name
   * @param metric slo_burn_rate or slo_budget_remaining
   * @param enabled whether it is evaluated
   * @param window the rule window (1h, 6h or 24h for a burn rate)
   * @param operator the comparison
   * @param warn the warn threshold, or null
   * @param critical the critical threshold, or null
   */
  @Schema(name = "SloAlertRule")
  public record Rule(
      String id,
      String name,
      @Schema(allowableValues = {"slo_burn_rate", "slo_budget_remaining"}) String metric,
      boolean enabled,
      String window,
      String operator,
      @Nullable Double warn,
      @Nullable Double critical) {

    static Rule of(RuleView r) {
      return new Rule(
          r.id().toString(),
          r.spec().name(),
          r.spec().metric(),
          r.spec().enabled(),
          RuleDurations.format(r.spec().window()),
          r.spec().condition().operator().symbol(),
          r.spec().condition().warn(),
          r.spec().condition().critical());
    }
  }

  /**
   * One SLO with its alert rules.
   *
   * @param slo the SLO
   * @param rules its alert rules
   * @param apdexTMs the Apdex T in force now for a latency SLI (ms), else null
   */
  @Schema(name = "SloDetail")
  public record Detail(
      Slo slo, List<Rule> rules, @JsonProperty("apdex_t_ms") @Nullable Integer apdexTMs) {

    static Detail of(SloService.Detail d, Instant now) {
      return new Detail(
          Slo.of(d.view(), now), d.rules().stream().map(Rule::of).toList(), d.apdexTMs());
    }
  }

  /**
   * One hour of the charts.
   *
   * @param ts the start of the hour
   * @param total requests
   * @param bad bad requests
   * @param sli the hour's SLI, null without a request
   * @param budgetRemaining the budget left after this hour (cumulated from the window start over
   *     the bad requests the whole window allows), null without a request in the window
   */
  @Schema(name = "SloSeriesPoint")
  public record Point(
      Instant ts,
      long total,
      long bad,
      @Nullable Double sli,
      @JsonProperty("budget_remaining") @Nullable Double budgetRemaining) {}

  /**
   * The window charts.
   *
   * @param from the window start
   * @param to the window end
   * @param stepSeconds the bucket (3600)
   * @param points one point per hour, oldest first
   */
  @Schema(name = "SloSeries")
  public record Series(
      Instant from,
      Instant to,
      @JsonProperty("step_seconds") long stepSeconds,
      List<Point> points) {

    static Series of(SloService.Series s) {
      return new Series(
          s.from(),
          s.to(),
          3_600,
          s.points().stream()
              .map(p -> new Point(p.ts(), p.total(), p.bad(), p.sli(), p.budgetRemaining()))
              .toList());
    }
  }

  /**
   * A burn-rate rule made.
   *
   * @param kind fast or slow
   * @param ruleId the rule id
   * @param name its name
   */
  @Schema(name = "SloCreatedRule")
  public record CreatedRule(
      @Schema(allowableValues = {"fast", "slow"}) String kind,
      @JsonProperty("rule_id") String ruleId,
      String name) {}

  /**
   * A burn-rate rule not made.
   *
   * @param kind fast or slow
   * @param reason exists (a burn-rate rule of that window exists) or threshold_above_max_burn_rate
   */
  @Schema(name = "SloSkippedRule")
  public record SkippedRule(
      @Schema(allowableValues = {"fast", "slow"}) String kind,
      @Schema(allowableValues = {"exists", "threshold_above_max_burn_rate"}) String reason) {}

  /** What {@code POST /slos/{sloId}/alert-rules} did. */
  @Schema(name = "SloRuleCreation")
  public record RuleCreation(List<CreatedRule> created, List<SkippedRule> skipped) {

    static RuleCreation of(SloService.RuleCreation r) {
      return new RuleCreation(
          r.created().stream()
              .map(c -> new CreatedRule(c.kind(), c.rule().id().toString(), c.rule().spec().name()))
              .toList(),
          r.skipped().stream().map(s -> new SkippedRule(s.kind(), s.reason())).toList());
    }
  }
}
