/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.aws;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.Sensitive;
import io.argos.server.integrations.aws.AwsRules;
import io.argos.server.integrations.aws.account.AwsAccount;
import io.argos.server.integrations.aws.account.AwsAccountRules;
import io.argos.server.integrations.aws.account.AwsAccountRunner;
import io.argos.server.integrations.aws.account.AwsCost;
import io.argos.server.integrations.embedded.aws.AwsAccountService;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * Request and response bodies of {@code /api/v1/admin/aws-accounts} (docs/27 section 4, ADR-0011
 * C-334, SEC-141). The secret access key is write-only: requests carry it, no response does ({@code
 * secret_set} only, the key id masked). Operator text (names, tag keys and values, cluster names)
 * is untrusted text (rendered as text only).
 */
final class AwsAccountDtos {

  private AwsAccountDtos() {}

  static @Nullable Instant millis(@Nullable Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
  }

  /** A connection to create or replace. */
  record AccountRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "1 to 64 characters, unique")
          String name,
      @Schema(description = "Poll this account (default true)") Boolean enabled,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"access_key", "instance_role"},
              description =
                  "access_key: an IAM user's access key stored encrypted; instance_role: the"
                      + " server's own credentials (web identity, container or EC2 instance"
                      + " profile)")
          String auth,
      @Schema(description = "access_key only: AKIA followed by 16 characters", maxLength = 20)
          @JsonProperty("access_key_id")
          String accessKeyId,
      @Schema(
              description =
                  "Write-only (40 characters). Required on create and when the access key id"
                      + " changes; absent keeps the stored one",
              maxLength = 40)
          @JsonProperty("secret_access_key")
          @Sensitive
          String secretAccessKey,
      @Schema(description = "A role to assume with these credentials (same partition)")
          @JsonProperty("role_arn")
          String roleArn,
      @Schema(description = "The external id of the role (needs role_arn)")
          @JsonProperty("external_id")
          String externalId,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "1 to 10 regions of one partition, e.g. ap-northeast-2")
          List<String> regions,
      @ArraySchema(
              arraySchema =
                  @Schema(requiredMode = RequiredMode.REQUIRED, description = "ec2, msk or both"),
              schema = @Schema(allowableValues = {"ec2", "msk"}))
          List<String> services,
      @Schema(
              description =
                  "EC2 discovery: instances whose tags match every key=value (at most 10; keys"
                      + " starting aws: are refused)")
          @JsonProperty("ec2_tag_filters")
          Map<String, String> ec2TagFilters,
      @Schema(description = "The EC2 tag key whose value becomes the host's env tag")
          @JsonProperty("env_tag")
          String envTag,
      @Schema(
              description =
                  "The EC2 tag key whose value names the Argos team of a new host (unknown team"
                      + " names are ignored)")
          @JsonProperty("team_tag")
          String teamTag,
      @Schema(description = "The EC2 tag key whose value names the host (default: private DNS)")
          @JsonProperty("name_tag")
          String nameTag,
      @Schema(
              description =
                  "MSK cluster names whose total inflow is watched (msk_inflow_stopped), at most"
                      + " 50")
          @JsonProperty("flow_watch_clusters")
          List<String> flowWatchClusters,
      @Schema(description = "EC2 status and discovery interval, 60 to 3600 (default 60)")
          @JsonProperty("status_interval_seconds")
          Integer statusIntervalSeconds,
      @Schema(description = "CloudWatch interval, 60 to 3600 (default 300)")
          @JsonProperty("cloudwatch_interval_seconds")
          Integer cloudWatchIntervalSeconds,
      @Schema(
              description =
                  "The monthly CloudWatch cost cap in USD, 1 to 10000 (default 50); a save whose"
                      + " estimate exceeds it is refused (422 cost_limit), and a connection that"
                      + " grows past it requests only the metrics it pays for (cost_limited)")
          @JsonProperty("monthly_cost_limit_usd")
          Double monthlyCostLimitUsd) {

    @Override
    public String toString() {
      return "AccountRequest[name=" + name + ", auth=" + auth + "]";
    }

    AwsAccountService.Command command() {
      return new AwsAccountService.Command(
          name,
          enabled,
          auth,
          accessKeyId,
          secretAccessKey,
          roleArn,
          externalId,
          regions,
          services,
          ec2TagFilters,
          envTag,
          teamTag,
          nameTag,
          flowWatchClusters,
          statusIntervalSeconds,
          cloudWatchIntervalSeconds,
          monthlyCostLimitUsd);
    }
  }

  /** A connection test: unsaved values, or a saved connection's values with these changes. */
  @Schema(name = "AwsAccountTestRequest")
  record TestRequest(
      @Schema(
              description =
                  "A saved connection: an absent secret_access_key uses its stored secret (UUID)")
          @JsonProperty("account_id")
          String accountId,
      @Schema(requiredMode = RequiredMode.REQUIRED) String name,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"access_key", "instance_role"})
          String auth,
      @JsonProperty("access_key_id") String accessKeyId,
      @Schema(description = "Write-only") @JsonProperty("secret_access_key") @Sensitive
          String secretAccessKey,
      @JsonProperty("role_arn") String roleArn,
      @JsonProperty("external_id") String externalId,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<String> regions,
      @ArraySchema(
              arraySchema = @Schema(requiredMode = RequiredMode.REQUIRED),
              schema = @Schema(allowableValues = {"ec2", "msk"}))
          List<String> services,
      @JsonProperty("ec2_tag_filters") Map<String, String> ec2TagFilters,
      @JsonProperty("cloudwatch_interval_seconds") Integer cloudWatchIntervalSeconds,
      @JsonProperty("monthly_cost_limit_usd") Double monthlyCostLimitUsd) {

    @Override
    public String toString() {
      return "TestRequest[name=" + name + ", auth=" + auth + "]";
    }

    AwsAccountService.Command command() {
      return new AwsAccountService.Command(
          name,
          true,
          auth,
          accessKeyId,
          secretAccessKey,
          roleArn,
          externalId,
          regions,
          services,
          ec2TagFilters,
          null,
          null,
          null,
          null,
          null,
          cloudWatchIntervalSeconds,
          monthlyCostLimitUsd);
    }
  }

  /** What the CloudWatch polls cover. */
  record InventoryView(
      int instances,
      @Schema(description = "t-family instances (one more metric each)") int burstable,
      int clusters,
      int brokers,
      @JsonProperty("consumer_lag_pairs") int consumerLagPairs,
      @JsonProperty("metrics_per_poll") long metricsPerPoll) {

    static InventoryView of(AwsCost.Inventory i) {
      return new InventoryView(
          i.instances(),
          i.burstable(),
          i.clusters(),
          i.brokers(),
          i.lagPairs(),
          i.metricsPerPoll());
    }
  }

  /**
   * What the monthly cap lets the CloudWatch polls request (docs/27 section 3.1.5): computed by the
   * runner after every discovery from what every region found.
   */
  record CostView(
      @Schema(
              description =
                  "pending: nothing discovered yet, nothing billable requested; ok: everything"
                      + " discovered is polled; cost_limited: the requests are trimmed to fit the"
                      + " cap (the series of the incident-declaring templates kept first)",
              allowableValues = {"pending", "ok", "cost_limited"})
          String status,
      @Schema(description = "The monthly CloudWatch estimate in USD of everything discovered")
          @JsonProperty("estimate_usd")
          double estimateUsd,
      @Schema(description = "The monthly CloudWatch estimate in USD of what is requested")
          @JsonProperty("requested_usd")
          double requestedUsd,
      @JsonProperty("limit_usd") double limitUsd,
      @Schema(description = "Metrics per poll of everything discovered")
          @JsonProperty("metrics_per_poll")
          long metricsPerPoll,
      @Schema(description = "Metrics per poll requested") @JsonProperty("requested_per_poll")
          long requestedPerPoll,
      @Schema(description = "Metrics per poll left out by the cap")
          @JsonProperty("dropped_per_poll")
          long droppedPerPoll,
      @Schema(
              description =
                  "Instances, clusters, brokers and consumer group and topic pairs that lost at"
                      + " least one metric")
          @JsonProperty("dropped_targets")
          int droppedTargets,
      @JsonProperty("checked_at") @Nullable Instant checkedAt) {

    static CostView of(AwsAccountRunner.CostPlan p) {
      return new CostView(
          p.status(),
          p.estimateUsd(),
          p.plannedUsd(),
          p.limitUsd(),
          p.metricsPerPoll(),
          p.requestedPerPoll(),
          p.droppedPerPoll(),
          p.droppedTargets(),
          millis(p.checkedAt()));
    }
  }

  /** The runner's health of one item in one region. */
  @Schema(name = "AwsAccountItemHealth")
  record ItemView(
      @Schema(allowableValues = {"ec2", "msk", "cloudwatch"}) String item,
      @Schema(allowableValues = {"ok", "warning", "critical", "pending"}) String status,
      @Nullable String reason,
      @Nullable String hint,
      @Schema(description = "The AWS error code and HTTP status, scrubbed") @ArgosUntrusted
          @Nullable String detail,
      @Schema(description = "The IAM action of the failed call, e.g. ec2:DescribeInstances")
          @Nullable String permission,
      @JsonProperty("last_ok_at") @Nullable Instant lastOkAt,
      @JsonProperty("checked_at") @Nullable Instant checkedAt) {}

  /** The runner's view of a connection in one region. */
  record RegionView(
      String region,
      @Schema(description = "The 12-digit AWS account id the credentials belong to")
          @JsonProperty("aws_account")
          @Nullable String awsAccount,
      @Schema(description = "MSK Serverless clusters seen (not supported)")
          @JsonProperty("serverless_clusters")
          int serverlessClusters,
      InventoryView inventory,
      List<ItemView> items) {

    static RegionView of(AwsAccountRunner.RegionStatus s) {
      List<ItemView> items = new ArrayList<>();
      new TreeMap<>(s.health())
          .forEach(
              (item, h) ->
                  items.add(
                      new ItemView(
                          item,
                          h.status(),
                          h.reason(),
                          h.reason() == null
                              ? null
                              : AwsAccountRules.hint(h.reason(), h.permission()),
                          h.detail(),
                          h.permission(),
                          millis(h.lastOkAt()),
                          millis(h.checkedAt()))));
      return new RegionView(
          s.region(),
          s.awsAccount(),
          s.serverlessClusters(),
          InventoryView.of(s.inventory()),
          items);
    }
  }

  /** A connection ({@code GET} item, {@code GET /{id}}, the answer of a save). */
  record AccountView(
      String id,
      @ArgosUntrusted String name,
      boolean enabled,
      @Schema(allowableValues = {"access_key", "instance_role"}) String auth,
      @Schema(description = "The last four characters, the rest masked")
          @JsonProperty("access_key_id")
          @Nullable String accessKeyId,
      @Schema(description = "Whether a secret access key is stored (it is write-only)")
          @JsonProperty("secret_set")
          boolean secretSet,
      @JsonProperty("role_arn") @ArgosUntrusted @Nullable String roleArn,
      @JsonProperty("external_id") @ArgosUntrusted @Nullable String externalId,
      List<String> regions,
      List<String> services,
      @JsonProperty("ec2_tag_filters") @ArgosUntrusted Map<String, String> ec2TagFilters,
      @JsonProperty("env_tag") @ArgosUntrusted @Nullable String envTag,
      @JsonProperty("team_tag") @ArgosUntrusted @Nullable String teamTag,
      @JsonProperty("name_tag") @ArgosUntrusted @Nullable String nameTag,
      @JsonProperty("flow_watch_clusters") @ArgosUntrusted List<String> flowWatchClusters,
      @JsonProperty("status_interval_seconds") int statusIntervalSeconds,
      @JsonProperty("cloudwatch_interval_seconds") int cloudWatchIntervalSeconds,
      @JsonProperty("monthly_cost_limit_usd") double monthlyCostLimitUsd,
      @Schema(
              description =
                  "The monthly CloudWatch estimate in USD of what the runner found (USD 0.01 per"
                      + " 1,000 metrics requested)")
          @JsonProperty("estimate_usd")
          double estimateUsd,
      CostView cost,
      InventoryView inventory,
      @JsonProperty("region_status") List<RegionView> regionStatus,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt) {

    static AccountView of(AwsAccountService.View v) {
      AwsAccount a = v.account();
      AwsAccount.Settings s = a.settings();
      return new AccountView(
          a.id().toString(),
          a.name(),
          a.enabled(),
          a.auth().key(),
          AwsRules.maskKeyId(a.accessKeyId()),
          a.secretStored(),
          a.roleArn(),
          a.externalId(),
          s.regions(),
          AwsAccount.SERVICES.stream().filter(s::has).toList(),
          new TreeMap<>(s.ec2TagFilters()),
          s.envTag(),
          s.teamTag(),
          s.nameTag(),
          s.flowWatchClusters(),
          s.statusIntervalSeconds(),
          s.cloudWatchIntervalSeconds(),
          s.monthlyCostLimitUsd(),
          v.estimateUsd(),
          CostView.of(v.cost()),
          InventoryView.of(v.inventory()),
          v.status().stream().map(RegionView::of).toList(),
          millis(v.createdAt()),
          millis(a.updatedAt()));
    }
  }

  /** One step of a test. */
  @Schema(name = "AwsAccountTestStep")
  record TestStepView(
      String region,
      @Schema(allowableValues = {"sts", "ec2", "msk"}) String item,
      @Schema(allowableValues = {"ok", "warning", "critical"}) String status,
      @Nullable String reason,
      @Nullable String hint,
      @ArgosUntrusted @Nullable String detail,
      @Nullable String permission,
      @Schema(
              description =
                  "What was found: instances, running; clusters, serverless_unsupported, brokers,"
                      + " consumer_lag_pairs")
          Map<String, Integer> found) {}

  /** A test result. */
  @Schema(name = "AwsAccountTestResult")
  record TestResultView(
      boolean ok,
      @JsonProperty("aws_account") @Nullable String awsAccount,
      List<TestStepView> steps,
      InventoryView inventory,
      @JsonProperty("estimate_usd") double estimateUsd,
      @JsonProperty("monthly_cost_limit_usd") double monthlyCostLimitUsd) {

    static TestResultView of(AwsAccountService.TestResult r) {
      return new TestResultView(
          r.ok(),
          r.awsAccount(),
          r.steps().stream()
              .map(
                  s ->
                      new TestStepView(
                          s.region(),
                          s.service(),
                          s.status(),
                          s.reason(),
                          s.hint(),
                          s.detail(),
                          s.permission(),
                          s.found()))
              .toList(),
          InventoryView.of(r.inventory()),
          r.estimateUsd(),
          r.costLimitUsd());
    }
  }
}
