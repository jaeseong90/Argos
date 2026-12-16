/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.aws;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.integrations.aws.account.AwsAccountGateway;
import io.argos.server.integrations.aws.account.AwsAccountRunner;
import io.argos.server.integrations.aws.account.AwsInventory.Ec2Fact;
import io.argos.server.integrations.aws.account.AwsInventory.MskFact;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The EC2 and MSK facts of the AWS account connections (docs/27 section 4, ADR-0011 C-334): what
 * {@code DescribeInstances}, {@code DescribeInstanceStatus}, {@code ListClustersV2} and {@code
 * ListNodes} said at the last poll. Viewers see the instances and clusters whose entities they may
 * see (the entity catalog's visibility); the facts are in memory and refilled within one interval
 * after a restart.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class AwsInventoryController {

  /** Instances in one answer at most. */
  static final int MAX_INSTANCES = AwsAccountGateway.MAX_INSTANCES;

  private final ObjectProvider<AwsAccountRunner> runner;
  private final ObjectProvider<EntityAccess> access;

  public AwsInventoryController(
      ObjectProvider<AwsAccountRunner> runner, ObjectProvider<EntityAccess> access) {
    this.runner = runner;
    this.access = access;
  }

  /** The status checks of an instance. */
  public record StatusChecksView(
      @Schema(
              description =
                  "ok, impaired, insufficient-data, not-applicable, initializing; null"
                      + " before the first status call")
          @ArgosUntrusted
          @Nullable String system,
      @ArgosUntrusted @Nullable String instance,
      @ArgosUntrusted @Nullable String ebs) {}

  /** A scheduled event that is not completed or canceled. */
  public record ScheduledEventView(
      @Schema(description = "e.g. instance-retirement, system-reboot") String code,
      @JsonProperty("not_before") @Nullable Instant notBefore,
      @ArgosUntrusted @Nullable String description) {}

  /** An EC2 instance (list item and detail). */
  public record Ec2InstanceView(
      @JsonProperty("entity_id") String entityId,
      @JsonProperty("account_id") String accountId,
      String region,
      @JsonProperty("instance_id") String instanceId,
      @ArgosUntrusted String name,
      @Schema(
              description =
                  "pending, running, stopping, stopped, shutting-down, terminated; archived 24"
                      + " hours after it terminated")
          String state,
      @JsonProperty("instance_type") @Nullable String instanceType,
      @JsonProperty("availability_zone") @Nullable String availabilityZone,
      @JsonProperty("private_dns_name") @ArgosUntrusted @Nullable String privateDnsName,
      @JsonProperty("launch_time") @Nullable Instant launchTime,
      @JsonProperty("status_checks") StatusChecksView statusChecks,
      @JsonProperty("scheduled_events") List<ScheduledEventView> scheduledEvents,
      @Schema(
              description =
                  "The instance's tags as imported (at most 50, aws: and excluded keys never), or"
                      + " the account's mapped tags only (env, team and name tag keys) when tag"
                      + " import is off")
          @ArgosUntrusted
          Map<String, String> tags,
      @JsonProperty("seen_at") Instant seenAt,
      @Schema(
              description =
                  "The CloudWatch period of the instance's metrics in seconds: 60 with detailed"
                      + " monitoring (period auto) or the account's fixed period, else 300",
              allowableValues = {"60", "300"})
          @JsonProperty("period_seconds")
          int periodSeconds) {

    static Ec2InstanceView of(Ec2Fact f) {
      return new Ec2InstanceView(
          EntityIds.format(f.entityId()),
          f.accountId().toString(),
          f.region(),
          f.instanceId(),
          f.name(),
          f.state(),
          f.instanceType(),
          f.availabilityZone(),
          f.privateDnsName(),
          millis(f.launchTime()),
          new StatusChecksView(f.systemCheck(), f.instanceCheck(), f.ebsCheck()),
          f.scheduledEvents().stream()
              .map(e -> new ScheduledEventView(e.code(), millis(e.notBefore()), e.description()))
              .toList(),
          new TreeMap<>(f.tags()),
          millis(f.seenAt()),
          f.period());
    }
  }

  /** An MSK cluster. */
  public record MskClusterView(
      @JsonProperty("entity_id") String entityId,
      @JsonProperty("account_id") String accountId,
      String region,
      @ArgosUntrusted String arn,
      @ArgosUntrusted String name,
      @Schema(description = "PROVISIONED (Serverless is not supported)")
          @JsonProperty("cluster_type")
          String clusterType,
      @Schema(
              description =
                  "ACTIVE, CREATING, DELETING, FAILED, HEALING, MAINTENANCE, REBOOTING_BROKER,"
                      + " UPDATING")
          String state,
      @JsonProperty("kafka_version") @Nullable String kafkaVersion,
      @JsonProperty("broker_instance_type") @Nullable String brokerInstanceType,
      @JsonProperty("broker_count") @Nullable Integer brokerCount,
      @Schema(description = "EBS volume size per broker in GiB") @JsonProperty("storage_gib")
          @Nullable Integer storageGib,
      @JsonProperty("broker_ids") List<Integer> brokerIds,
      @Schema(description = "Consumer groups with lag metrics in CloudWatch")
          @JsonProperty("consumer_groups")
          int consumerGroups,
      @Schema(description = "Whether its total inflow is watched (msk_inflow_stopped)")
          @JsonProperty("flow_watched")
          boolean flowWatched,
      @JsonProperty("seen_at") Instant seenAt) {

    static MskClusterView of(MskFact f) {
      AwsAccountGateway.MskCluster c = f.cluster();
      return new MskClusterView(
          EntityIds.format(f.entityId()),
          f.accountId().toString(),
          f.region(),
          c.arn(),
          c.name(),
          c.type(),
          c.state(),
          c.kafkaVersion(),
          c.brokerInstanceType(),
          c.brokerCount(),
          c.storageGib(),
          f.brokers(),
          f.consumerGroups(),
          f.flowWatched(),
          millis(f.seenAt()));
    }
  }

  /**
   * The EC2 instances of the account connections, by name; {@code account} (UUID), {@code region}
   * and {@code state} filter.
   */
  @GetMapping("/api/v1/aws/ec2/instances")
  @ArgosLimits(rowsMax = MAX_INSTANCES)
  public Envelope<List<Ec2InstanceView>> instances(
      @RequestParam(name = "account", required = false) @Nullable String account,
      @RequestParam(name = "region", required = false) @Nullable String region,
      @RequestParam(name = "state", required = false) @Nullable String state) {
    ArgosPrincipal principal = principal();
    UUID accountId =
        account == null || account.isBlank()
            ? null
            : ObjectAccessPolicy.requireUuidV4(account, "account");
    AwsAccountRunner r = runner.getIfAvailable();
    if (r == null) {
      return Envelope.of(List.of(), false);
    }
    List<Ec2Fact> matching = new ArrayList<>();
    for (Ec2Fact f : r.instances()) {
      if ((accountId == null || accountId.equals(f.accountId()))
          && (region == null || region.isBlank() || region.equals(f.region()))
          && (state == null || state.isBlank() || state.equals(f.state()))) {
        matching.add(f);
      }
    }
    Set<Long> visible = visible(principal, matching.stream().map(Ec2Fact::entityId).toList());
    List<Ec2InstanceView> out = new ArrayList<>();
    boolean truncated = false;
    for (Ec2Fact f : matching) {
      if (!visible.contains(f.entityId())) {
        continue;
      }
      if (out.size() >= MAX_INSTANCES) {
        truncated = true;
        break;
      }
      out.add(Ec2InstanceView.of(f));
    }
    return Envelope.of(out, truncated);
  }

  /** The EC2 facts of a host entity. 404 when it is not an instance of a connection or hidden. */
  @GetMapping("/api/v1/aws/ec2/instances/{entityId}")
  public Envelope<Ec2InstanceView> instance(@PathVariable("entityId") String entityId) {
    long id = entityId(entityId);
    ArgosPrincipal principal = principal();
    AwsAccountRunner r = runner.getIfAvailable();
    Ec2Fact f = r == null ? null : r.instance(id).orElse(null);
    if (f == null || !canSee(principal, id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return Envelope.of(Ec2InstanceView.of(f));
  }

  /** The MSK facts of a kafka_cluster entity. 404 when it is not an MSK cluster or hidden. */
  @GetMapping("/api/v1/aws/msk/clusters/{entityId}")
  public Envelope<MskClusterView> cluster(@PathVariable("entityId") String entityId) {
    long id = entityId(entityId);
    ArgosPrincipal principal = principal();
    AwsAccountRunner r = runner.getIfAvailable();
    MskFact f = r == null ? null : r.cluster(id).orElse(null);
    if (f == null || !canSee(principal, id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return Envelope.of(MskClusterView.of(f));
  }

  private boolean canSee(ArgosPrincipal principal, long id) {
    EntityAccess a = access.getIfAvailable();
    return a == null ? principal.hasRole(Role.ADMIN) : a.canSee(principal, id);
  }

  private Set<Long> visible(ArgosPrincipal principal, List<Long> ids) {
    EntityAccess a = access.getIfAvailable();
    if (a == null) {
      return principal.hasRole(Role.ADMIN) ? Set.copyOf(ids) : Set.of();
    }
    return a.visible(principal, ids);
  }

  private static long entityId(String text) {
    try {
      return EntityIds.parse(text);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  private static @Nullable Instant millis(@Nullable Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
  }
}
