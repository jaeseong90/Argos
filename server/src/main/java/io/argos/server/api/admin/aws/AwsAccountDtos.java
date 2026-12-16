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
import io.argos.server.integrations.aws.account.AwsExtraMetrics;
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
import java.util.UUID;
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
      @Schema(
              description =
                  "The external id the role trusts (2 to 1224 characters of [\\w+=,.@:/-]). Absent"
                      + " on create: a random UUID; absent on update: the stored one is kept",
              maxLength = 1224)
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
          Double monthlyCostLimitUsd,
      @Schema(
              description =
                  "CloudWatch period of the EC2 and CloudWatch agent metrics: auto (60 s for"
                      + " instances with detailed monitoring, else 300 s), 60 or 300 (default auto)",
              allowableValues = {"auto", "60", "300"})
          String period,
      @Schema(
              description =
                  "Minutes after the end of its period before a CloudWatch point is written, 1 to"
                      + " 15 (default 3)",
              minimum = "1",
              maximum = "15")
          @JsonProperty("settle_minutes")
          Integer settleMinutes,
      @Schema(
              description =
                  "The CloudWatch agent namespace (default CWAgent); an empty string turns the agent"
                      + " metrics off",
              maxLength = 255)
          @JsonProperty("cwagent_namespace")
          String cwagentNamespace,
      @ArraySchema(
              arraySchema = @Schema(description = "Extra CloudWatch metrics, at most 50 entries"),
              maxItems = 50)
          @JsonProperty("extra_metrics")
          List<ExtraMetricRequest> extraMetrics,
      @Schema(
              description =
                  "Import the EC2 tags as host tags (default true; at most 50 per instance, aws:"
                      + " keys never)")
          @JsonProperty("import_tags")
          Boolean importTags,
      @ArraySchema(
              arraySchema =
                  @Schema(
                      description =
                          "Tag key globs never imported (* and ?, case ignored), at most 50"),
              maxItems = 50)
          @JsonProperty("exclude_tag_keys")
          List<String> excludeTagKeys,
      @ArraySchema(
              arraySchema =
                  @Schema(
                      description =
                          "Endpoint overrides (VPC interface endpoints), one per service and"
                              + " region"))
          List<EndpointRequest> endpoints,
      @ArraySchema(
              arraySchema =
                  @Schema(
                      description =
                          "Team ids whose members see this connection's aws_resource entities (at"
                              + " most 20; none: administrators only)"),
              maxItems = 20)
          List<String> teams,
      @Schema(description = "Update only: replace the external id with a new random UUID")
          @JsonProperty("regenerate_external_id")
          Boolean regenerateExternalId) {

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
          monthlyCostLimitUsd,
          period,
          settleMinutes,
          cwagentNamespace,
          ExtraMetricRequest.inputs(extraMetrics),
          importTags,
          excludeTagKeys,
          EndpointRequest.endpoints(endpoints),
          teams,
          regenerateExternalId);
    }
  }

  /** One extra CloudWatch metric entry to save (ADR-0011 C-347). */
  @Schema(name = "AwsExtraMetricRequest")
  record ExtraMetricRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The CloudWatch namespace, e.g. AWS/ApplicationELB",
              maxLength = 255)
          String namespace,
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = 255) String metric,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Average, Sum, Minimum, Maximum, SampleCount or p50 to p99.9")
          String stat,
      @Schema(
              description =
                  "Dimension conditions name=value, at most 10; * matches any value. A series"
                      + " must have exactly these dimension names")
          Map<String, String> dimensions,
      @Schema(description = "The dimension whose value names the aws_resource entity")
          @JsonProperty("resource_dimension")
          String resourceDimension,
      @Schema(description = "Divide a Sum by the period (per second)") @JsonProperty("per_second")
          Boolean perSecond,
      @Schema(
              description = "60 or 300 (default 300)",
              allowableValues = {"60", "300"})
          Integer period,
      @Schema(
              description =
                  "The stored metric name (default aws_cw_<namespace>_<metric>); a given name"
                      + " starts with aws_cw_")
          String name) {

    static @Nullable List<AwsExtraMetrics.Input> inputs(@Nullable List<ExtraMetricRequest> in) {
      if (in == null) {
        return null;
      }
      List<AwsExtraMetrics.Input> out = new ArrayList<>();
      for (ExtraMetricRequest e : in) {
        out.add(
            e == null
                ? null
                : new AwsExtraMetrics.Input(
                    e.namespace,
                    e.metric,
                    e.stat,
                    e.dimensions,
                    e.resourceDimension,
                    e.perSecond,
                    e.period,
                    e.name));
      }
      return out;
    }
  }

  /** An endpoint override to save. */
  @Schema(name = "AwsEndpointRequest")
  record EndpointRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"monitoring", "ec2", "sts", "kafka"})
          String service,
      @Schema(description = "One of the connection's regions; absent: every region") String region,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "https://<host> (port 443 only, no path, query or user info); the host is the"
                      + " service's own AWS endpoint name: [vpce-<id>.]<service>[-fips][.<region>]"
                      + "[.vpce] under amazonaws.com, amazonaws.com.cn or api.aws")
          String url) {

    static @Nullable List<AwsAccount.Endpoint> endpoints(@Nullable List<EndpointRequest> in) {
      if (in == null) {
        return null;
      }
      List<AwsAccount.Endpoint> out = new ArrayList<>();
      for (EndpointRequest e : in) {
        out.add(
            new AwsAccount.Endpoint(
                e == null || e.service == null ? "" : e.service,
                e == null ? null : e.region,
                e == null || e.url == null ? "" : e.url));
      }
      return out;
    }
  }

  /** A saved extra CloudWatch metric entry. */
  @Schema(name = "AwsExtraMetric")
  record ExtraMetricView(
      @ArgosUntrusted String namespace,
      @ArgosUntrusted String metric,
      String stat,
      @ArgosUntrusted Map<String, String> dimensions,
      @JsonProperty("resource_dimension") @ArgosUntrusted @Nullable String resourceDimension,
      @JsonProperty("per_second") boolean perSecond,
      int period,
      @Schema(description = "The name given, or null for the derived one") @Nullable String name,
      @Schema(description = "The stored metric name") @JsonProperty("stored_name")
          String storedName) {

    static ExtraMetricView of(AwsAccount.ExtraMetric e) {
      return new ExtraMetricView(
          e.namespace(),
          e.metric(),
          e.stat(),
          new TreeMap<>(e.dimensions()),
          e.resourceDimension(),
          e.perSecond(),
          e.period(),
          e.name(),
          AwsExtraMetrics.storedName(e));
    }
  }

  /** A saved endpoint override. */
  @Schema(name = "AwsEndpoint")
  record EndpointView(
      @Schema(allowableValues = {"monitoring", "ec2", "sts", "kafka"}) @ArgosUntrusted
          String service,
      @Schema(description = "One of the connection's regions; null: every region")
          @Nullable String region,
      @ArgosUntrusted String url) {}

  /** One metric of a preset. */
  @Schema(name = "AwsExtraMetricPresetMetric")
  record PresetMetricView(String metric, String stat, Map<String, String> dimensions) {}

  /** A preset of extra metrics for one kind of AWS resource. */
  @Schema(name = "AwsExtraMetricPreset")
  record PresetView(
      @Schema(allowableValues = {"alb", "nlb", "nat_gateway", "ebs", "sqs", "lambda"}) String key,
      String name,
      String namespace,
      @JsonProperty("resource_dimension") String resourceDimension,
      List<PresetMetricView> metrics) {

    static PresetView of(AwsExtraMetrics.Preset p) {
      return new PresetView(
          p.key(),
          p.name(),
          p.namespace(),
          p.resourceDimension(),
          p.metrics().stream()
              .map(m -> new PresetMetricView(m.metric(), m.stat(), new TreeMap<>(m.dimensions())))
              .toList());
    }
  }

  /** The series of one extra metric entry in one region. */
  @Schema(name = "AwsExtraMetricCount")
  record ExtraCountView(
      @Schema(description = "The entry's index in extra_metrics") int index,
      @Schema(description = "Series ListMetrics found that match") int found,
      @Schema(description = "Series polled (at most 500 per entry)") int polled) {}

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
      @JsonProperty("monthly_cost_limit_usd") Double monthlyCostLimitUsd,
      @Schema(allowableValues = {"auto", "60", "300"}) String period,
      @JsonProperty("cwagent_namespace") String cwagentNamespace,
      @JsonProperty("extra_metrics") List<ExtraMetricRequest> extraMetrics,
      List<EndpointRequest> endpoints) {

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
          monthlyCostLimitUsd,
          period,
          null,
          cwagentNamespace,
          ExtraMetricRequest.inputs(extraMetrics),
          null,
          null,
          EndpointRequest.endpoints(endpoints),
          null,
          null);
    }
  }

  /** What the CloudWatch polls cover. */
  record InventoryView(
      int instances,
      @Schema(description = "t-family instances (one more metric each)") int burstable,
      int clusters,
      int brokers,
      @JsonProperty("consumer_lag_pairs") int consumerLagPairs,
      @Schema(description = "CloudWatch agent series of running instances (one metric each)")
          @JsonProperty("cwagent_series")
          int cwagentSeries,
      @Schema(description = "Extra metric series polled (one metric each)")
          @JsonProperty("extra_series")
          int extraSeries,
      @JsonProperty("metrics_per_poll") long metricsPerPoll) {

    static InventoryView of(AwsCost.Inventory i) {
      return new InventoryView(
          i.instances(),
          i.burstable(),
          i.clusters(),
          i.brokers(),
          i.lagPairs(),
          i.cwagentSeries(),
          i.extraSeries(),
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
      @Schema(allowableValues = {"ec2", "msk", "cloudwatch", "cwagent", "extra_metrics"})
          String item,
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
      List<ItemView> items,
      @Schema(description = "The series of every extra metric entry in this region")
          @JsonProperty("extra_metrics")
          List<ExtraCountView> extraMetrics) {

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
          items,
          s.extraMetrics().stream()
              .map(c -> new ExtraCountView(c.index(), c.found(), c.polled()))
              .toList());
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
      @Schema(
              description =
                  "The external id to put in the trust policy of the role (generated on create)")
          @JsonProperty("external_id")
          @ArgosUntrusted
          @Nullable String externalId,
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
      @Schema(allowableValues = {"auto", "60", "300"}) String period,
      @JsonProperty("settle_minutes") int settleMinutes,
      @Schema(description = "Empty: the CloudWatch agent metrics are off")
          @JsonProperty("cwagent_namespace")
          @ArgosUntrusted
          String cwagentNamespace,
      @JsonProperty("extra_metrics") List<ExtraMetricView> extraMetrics,
      @JsonProperty("import_tags") boolean importTags,
      @JsonProperty("exclude_tag_keys") @ArgosUntrusted List<String> excludeTagKeys,
      List<EndpointView> endpoints,
      @Schema(description = "Team ids that see the connection's aws_resource entities")
          List<String> teams,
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
          s.depth().period(),
          s.depth().settleMinutes(),
          s.depth().cwagentNamespace(),
          s.depth().extraMetrics().stream().map(ExtraMetricView::of).toList(),
          s.depth().importTags(),
          s.depth().excludeTagKeys(),
          s.depth().endpoints().stream()
              .map(e -> new EndpointView(e.service(), e.region(), e.url()))
              .toList(),
          s.depth().teams().stream().map(UUID::toString).toList(),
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
      @Schema(allowableValues = {"sts", "ec2", "msk", "cwagent", "extra_metrics"}) String item,
      @Schema(allowableValues = {"ok", "warning", "critical"}) String status,
      @Nullable String reason,
      @Nullable String hint,
      @ArgosUntrusted @Nullable String detail,
      @Nullable String permission,
      @Schema(
              description =
                  "What was found: instances, running; clusters, serverless_unsupported, brokers,"
                      + " consumer_lag_pairs; series (cwagent, extra_metrics), without_instance_id"
                      + " (cwagent), found (extra_metrics, before the caps)")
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
