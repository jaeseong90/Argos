/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.kafka;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.Sensitive;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.embedded.kafka.KafkaClusterService;
import io.argos.server.integrations.kafka.KafkaCluster;
import io.argos.server.integrations.kafka.KafkaReasons;
import io.argos.server.integrations.kafka.KafkaRules;
import io.argos.server.integrations.kafka.KafkaSettings;
import io.argos.server.integrations.kafka.KafkaTester;
import io.argos.server.integrations.runner.TargetHealth.ItemHealth;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Request and response bodies of {@code /api/v1/admin/kafka-clusters} (docs/27 section 4, ADR-0011
 * C-335). The SASL password is write-only: requests carry it, no response does ({@code
 * password_set} only). Host names, topic and group names and the brokers' answers are untrusted
 * text (rendered as text only).
 */
final class KafkaAdminDtos {

  private KafkaAdminDtos() {}

  static @Nullable Instant millis(@Nullable Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
  }

  /** One entry of the inflow watch. */
  record WatchedTopicRequest(
      @Schema(description = "A topic name; exactly one of topic and regex", maxLength = 249)
          String topic,
      @Schema(
              description =
                  "A regular expression on the whole topic name; exactly one of topic and"
                      + " regex",
              maxLength = KafkaRules.MAX_REGEX)
          String regex,
      @Schema(
              description =
                  "Seconds the topic may receive nothing before its inflow counts as"
                      + " stopped: 60 to 86400, default 600")
          @JsonProperty("max_idle_seconds")
          Integer maxIdleSeconds) {}

  /** {@code POST /kafka-clusters} and {@code PUT /kafka-clusters/{id}}: the cluster's fields. */
  record ClusterRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, maxLength = KafkaRules.MAX_NAME) String name,
      @Schema(description = "The environment of the cluster entity", maxLength = 64) String env,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "1 to 10 host:port entries (an IPv6 address in brackets)")
          @JsonProperty("bootstrap_servers")
          List<String> bootstrapServers,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"plaintext", "ssl", "sasl_plaintext", "sasl_ssl"})
          @JsonProperty("security_protocol")
          String securityProtocol,
      @Schema(
              description = "sasl_* only; aws_msk_iam only with sasl_ssl",
              allowableValues = {"scram_sha_512", "scram_sha_256", "plain", "aws_msk_iam"})
          @JsonProperty("sasl_mechanism")
          String saslMechanism,
      @Schema(
              description = "The SASL user of scram_sha_512, scram_sha_256 and plain",
              maxLength = KafkaRules.MAX_USERNAME)
          String username,
      @Schema(
              description =
                  "Write-only SASL password of scram_* and plain. Required on create, and on"
                      + " update when the destination (bootstrap servers, mechanism, user, CA"
                      + " bundle) changes or TLS gets weaker",
              maxLength = 256)
          @Sensitive
          String password,
      @Schema(
              description =
                  "PEM CA bundle TLS trusts instead of the JDK's (ssl and sasl_ssl only). On"
                      + " update: absent keeps it, an empty text removes it")
          @JsonProperty("ca_bundle")
          String caBundle,
      @Schema(description = "Default true; false only with TLS")
          @JsonProperty("tls_verify_hostname")
          Boolean tlsVerifyHostname,
      @Schema(
              description =
                  "The AWS MSK cluster ARN: the identity of the cluster entity, shared with the"
                      + " AWS integration's MSK discovery",
              maxLength = 256)
          @JsonProperty("msk_cluster_arn")
          String mskClusterArn,
      @Schema(
              description =
                  "aws_msk_iam only: the IAM role to assume; absent signs in with the server's"
                      + " default AWS credentials",
              maxLength = 2048)
          @JsonProperty("aws_role_arn")
          String awsRoleArn,
      @Schema(description = "15 to 300, default 30") @JsonProperty("interval_seconds")
          Integer intervalSeconds,
      @Schema(
              description = "Regular expression on the whole consumer group id",
              maxLength = KafkaRules.MAX_REGEX)
          @JsonProperty("group_include")
          String groupInclude,
      @Schema(maxLength = KafkaRules.MAX_REGEX) @JsonProperty("group_exclude") String groupExclude,
      @Schema(
              description = "Regular expression on the whole topic name",
              maxLength = KafkaRules.MAX_REGEX)
          @JsonProperty("topic_include")
          String topicInclude,
      @Schema(maxLength = KafkaRules.MAX_REGEX) @JsonProperty("topic_exclude") String topicExclude,
      @Schema(description = "At most 50 entries") @JsonProperty("watched_topics")
          List<WatchedTopicRequest> watchedTopics,
      @Schema(description = "60 to 3600, default 300") @JsonProperty("stall_window_seconds")
          Integer stallWindowSeconds,
      @Schema(description = "1 to 1000; absent: the brokers seen in the last 24 hours")
          @JsonProperty("expected_brokers")
          Integer expectedBrokers,
      @Schema(description = "Default true") Boolean enabled,
      @Schema(description = "Team ids (at most 16); on update absent keeps the stored ones")
          @JsonProperty("team_ids")
          List<String> teamIds) {

    KafkaClusterService.Command command() {
      List<KafkaRules.WatchedInput> watched = null;
      if (watchedTopics != null) {
        watched = new ArrayList<>();
        for (WatchedTopicRequest w : watchedTopics) {
          watched.add(
              w == null
                  ? null
                  : new KafkaRules.WatchedInput(w.topic(), w.regex(), w.maxIdleSeconds()));
        }
      }
      Set<UUID> teams = null;
      if (teamIds != null) {
        if (teamIds.size() > KafkaRules.MAX_TEAMS) {
          throw new ApiException(ErrorCode.INVALID_REQUEST)
              .detail("team_ids", "max_" + KafkaRules.MAX_TEAMS);
        }
        teams = new LinkedHashSet<>();
        for (String text : teamIds) {
          if (text == null || !ObjectAccessPolicy.isUuidV4(text)) {
            throw new ApiException(ErrorCode.INVALID_REQUEST, "A team id is not valid")
                .detail("team_ids", "invalid");
          }
          teams.add(UUID.fromString(text));
        }
      }
      return new KafkaClusterService.Command(
          name,
          env,
          bootstrapServers,
          securityProtocol,
          saslMechanism,
          username,
          password,
          caBundle,
          tlsVerifyHostname,
          mskClusterArn,
          awsRoleArn,
          intervalSeconds,
          groupInclude,
          groupExclude,
          topicInclude,
          topicExclude,
          watched,
          stallWindowSeconds,
          expectedBrokers,
          enabled,
          teams);
    }

    /** Never the password. */
    @Override
    public String toString() {
      return "ClusterRequest[" + name + ", " + bootstrapServers + "]";
    }
  }

  /**
   * {@code POST /kafka-clusters/test} and {@code POST /kafka-clusters/{id}/test}: the values to
   * test (with a saved cluster and no password, its stored password for the same destination).
   */
  @Schema(name = "KafkaClusterTestRequest")
  record TestRequest(@Schema(requiredMode = RequiredMode.REQUIRED) ClusterRequest cluster) {}

  /** One entry of the inflow watch. */
  record WatchedTopicView(
      @ArgosUntrusted String pattern,
      boolean regex,
      @JsonProperty("max_idle_seconds") int maxIdleSeconds) {}

  /** The last poll of a cluster. */
  @Schema(name = "KafkaClusterHealth")
  record HealthView(
      @Schema(allowableValues = {"pending", "ok", "warning", "critical", "unknown", "disabled"})
          String state,
      @Nullable String reason,
      @Nullable String hint,
      @Schema(description = "The client's error class names only") @ArgosUntrusted
          @Nullable String detail,
      @Schema(description = "cluster_id, brokers, topics, groups, partitions, ...") @ArgosUntrusted
          Map<String, String> facts,
      @JsonProperty("last_run_at") @Nullable Instant lastRunAt,
      @JsonProperty("last_ok_at") @Nullable Instant lastOkAt,
      @JsonProperty("duration_ms") long durationMs,
      @JsonProperty("next_run_at") @Nullable Instant nextRunAt) {

    static HealthView of(KafkaCluster c, @Nullable ItemHealth h) {
      if (!c.active()) {
        return new HealthView("disabled", null, null, null, Map.of(), null, null, 0, null);
      }
      if (h == null) {
        return new HealthView("pending", null, null, null, Map.of(), null, null, 0, null);
      }
      return new HealthView(
          Reasons.PENDING.equals(h.reason()) ? "pending" : h.status().key(),
          h.reason(),
          h.hint(),
          h.detail(),
          h.facts(),
          millis(h.lastRunAt()),
          millis(h.lastOkAt()),
          h.durationMs(),
          millis(h.nextRunAt()));
    }
  }

  /** A cluster as an administrator sees it (never the password). */
  record ClusterView(
      String id,
      @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String env,
      @JsonProperty("bootstrap_servers") @ArgosUntrusted List<String> bootstrapServers,
      @JsonProperty("security_protocol") String securityProtocol,
      @JsonProperty("sasl_mechanism") @Nullable String saslMechanism,
      @ArgosUntrusted @Nullable String username,
      @JsonProperty("password_set") boolean passwordSet,
      @JsonProperty("ca_bundle") @ArgosUntrusted @Nullable String caBundle,
      @JsonProperty("ca_bundle_sha256") @Nullable String caBundleSha256,
      @JsonProperty("tls_verify_hostname") boolean tlsVerifyHostname,
      @JsonProperty("msk_cluster_arn") @ArgosUntrusted @Nullable String mskClusterArn,
      @JsonProperty("aws_role_arn") @ArgosUntrusted @Nullable String awsRoleArn,
      @JsonProperty("interval_seconds") int intervalSeconds,
      @JsonProperty("group_include") @ArgosUntrusted @Nullable String groupInclude,
      @JsonProperty("group_exclude") @ArgosUntrusted @Nullable String groupExclude,
      @JsonProperty("topic_include") @ArgosUntrusted @Nullable String topicInclude,
      @JsonProperty("topic_exclude") @ArgosUntrusted @Nullable String topicExclude,
      @JsonProperty("watched_topics") List<WatchedTopicView> watchedTopics,
      @JsonProperty("stall_window_seconds") int stallWindowSeconds,
      @JsonProperty("expected_brokers") @Nullable Integer expectedBrokers,
      boolean enabled,
      @JsonProperty("team_ids") List<String> teamIds,
      @Schema(description = "The kafka_cluster entity once the first poll found the cluster")
          @JsonProperty("entity_id")
          @Nullable String entityId,
      @JsonProperty("kafka_cluster_id") @ArgosUntrusted @Nullable String kafkaClusterId,
      HealthView health,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("created_by") @ArgosUntrusted @Nullable String createdBy,
      @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by") @ArgosUntrusted @Nullable String updatedBy) {

    static ClusterView of(KafkaClusterService.View v) {
      KafkaCluster c = v.cluster();
      KafkaSettings s = c.settings();
      Long entity = c.entityId();
      return new ClusterView(
          c.id().toString(),
          s.name(),
          s.env(),
          s.bootstrapServers(),
          s.security().key(),
          s.saslMechanism() == null ? null : s.saslMechanism().key(),
          s.username(),
          c.passwordSet(),
          s.caBundle() == null ? null : s.caBundle().pem(),
          s.caBundle() == null ? null : s.caBundle().sha256(),
          s.verifyHostname(),
          s.mskClusterArn(),
          s.awsRoleArn(),
          s.intervalSeconds(),
          s.groupInclude(),
          s.groupExclude(),
          s.topicInclude(),
          s.topicExclude(),
          s.watchedTopics().stream()
              .map(w -> new WatchedTopicView(w.pattern(), w.regex(), w.maxIdleSeconds()))
              .toList(),
          s.stallWindowSeconds(),
          s.expectedBrokers(),
          s.enabled(),
          s.teamIds().stream().map(UUID::toString).sorted().toList(),
          entity == null ? null : EntityIds.format(entity),
          c.kafkaClusterId(),
          HealthView.of(c, v.health()),
          millis(c.createdAt()),
          v.row().createdByName(),
          millis(c.updatedAt()),
          v.row().updatedByName());
    }
  }

  /** One step of a connection test. */
  @Schema(name = "KafkaClusterTestStep")
  record TestStepView(
      @Schema(allowableValues = {"connect", "topics", "offsets", "groups", "configs"}) String step,
      @Schema(allowableValues = {"ok", "warning", "failed", "skipped"}) String status,
      @Nullable String reason,
      @Schema(description = "What was found, or the client's error class names") @ArgosUntrusted
          @Nullable String detail,
      @JsonProperty("duration_ms") long durationMs) {}

  /** A connection test result. */
  @Schema(name = "KafkaClusterTestResult")
  record TestResultView(
      @Schema(allowableValues = {"ok", "warning", "failed"}) String status,
      @Nullable String reason,
      @Nullable String hint,
      @JsonProperty("duration_ms") long durationMs,
      List<TestStepView> steps,
      @Schema(description = "cluster_id, brokers, controller, topics, groups") @ArgosUntrusted
          Map<String, String> facts) {

    static TestResultView of(KafkaTester.Report r) {
      return new TestResultView(
          r.status().key(),
          r.reason(),
          r.hint() == null && r.reason() != null ? KafkaReasons.hint(r.reason()) : r.hint(),
          r.durationMs(),
          r.steps().stream()
              .map(
                  s ->
                      new TestStepView(
                          s.id(), s.status().key(), s.reason(), s.detail(), s.durationMs()))
              .toList(),
          r.facts());
    }
  }
}
