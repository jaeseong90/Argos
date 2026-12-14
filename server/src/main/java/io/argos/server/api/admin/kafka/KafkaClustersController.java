/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.kafka;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.integrations.embedded.kafka.KafkaClusterService;
import io.argos.server.integrations.kafka.KafkaRules;
import io.argos.server.web.security.RateLimitBucket;
import io.argos.server.web.security.RateLimited;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Kafka clusters of the Kafka integration: {@code /api/v1/admin/kafka-clusters} (docs/27 sections
 * 3.2 and 4, ADR-0011 C-335, SEC-140, SEC-141). Administrators only: the clusters are global
 * objects, their SASL passwords are write-only, and a connection test reaches the brokers. Every
 * change and every test is audited.
 */
@RestController
@RequestMapping("/api/v1/admin/kafka-clusters")
@RequiresRole(Role.ADMIN)
public class KafkaClustersController {

  private final KafkaClusterService service;

  public KafkaClustersController(KafkaClusterService service) {
    this.service = service;
  }

  /** The registered clusters, by name, with the runner's state. */
  @GetMapping
  @ArgosLimits(rowsMax = KafkaRules.MAX_CLUSTERS)
  @Operation(
      operationId = "admin_kafka_clusters_list",
      summary = "List Kafka clusters",
      description =
          "The registered Kafka and MSK clusters by name with the last poll's state. The SASL"
              + " password is never returned (password_set only).")
  public Envelope<List<KafkaAdminDtos.ClusterView>> list() {
    List<KafkaClusterService.View> all = service.list();
    boolean truncated = all.size() > KafkaRules.MAX_CLUSTERS;
    return Envelope.of(
        (truncated ? all.subList(0, KafkaRules.MAX_CLUSTERS) : all)
            .stream().map(KafkaAdminDtos.ClusterView::of).toList(),
        truncated);
  }

  /** One cluster. */
  @GetMapping("/{id}")
  @Operation(operationId = "admin_kafka_clusters_get", summary = "Get a Kafka cluster")
  public Envelope<KafkaAdminDtos.ClusterView> get(@PathVariable("id") String id) {
    return Envelope.of(KafkaAdminDtos.ClusterView.of(service.get(clusterId(id))));
  }

  /**
   * Registers a cluster (at most 50, names unique without case). 409 {@code secret_unavailable}
   * without a master key when a password is given.
   */
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.KAFKA_CLUSTER_CREATED)
  @Operation(
      operationId = "admin_kafka_clusters_create",
      summary = "Register a Kafka cluster",
      description =
          "At most 50 clusters (limit_exceeded). The password of scram_* and plain is required"
              + " and write-only; it is stored as a master key envelope (409 secret_unavailable"
              + " without a master key).")
  public Envelope<KafkaAdminDtos.ClusterView> create(
      @RequestBody(required = false) KafkaAdminDtos.ClusterRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "required");
    }
    ArgosPrincipal principal = principal();
    return Envelope.of(
        KafkaAdminDtos.ClusterView.of(
            service.create(body.command(), Actor.user(principal, request), principal.userId())));
  }

  /**
   * Replaces a cluster's fields; the password only when given (required again when the destination
   * changes or TLS gets weaker).
   */
  @PutMapping("/{id}")
  @ArgosAudit(AuditEvent.KAFKA_CLUSTER_UPDATED)
  @Operation(
      operationId = "admin_kafka_clusters_update",
      summary = "Change a Kafka cluster",
      description =
          "Absent password keeps the stored one for the same destination (bootstrap servers,"
              + " mechanism, user, CA bundle, no weaker TLS); otherwise password"
              + " required_for_destination_change.")
  public Envelope<KafkaAdminDtos.ClusterView> update(
      @PathVariable("id") String id,
      @RequestBody(required = false) KafkaAdminDtos.ClusterRequest body,
      HttpServletRequest request) {
    UUID clusterId = clusterId(id);
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "required");
    }
    ArgosPrincipal principal = principal();
    return Envelope.of(
        KafkaAdminDtos.ClusterView.of(
            service.update(
                clusterId, body.command(), Actor.user(principal, request), principal.userId())));
  }

  /** Deletes a cluster and its encrypted password (its entities and metrics stay). */
  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.KAFKA_CLUSTER_DELETED)
  @Operation(operationId = "admin_kafka_clusters_delete", summary = "Delete a Kafka cluster")
  public void delete(@PathVariable("id") String id, HttpServletRequest request) {
    UUID clusterId = clusterId(id);
    service.delete(clusterId, Actor.user(principal(), request));
  }

  /**
   * Tests values that are not saved (two tests at a time at most): describeCluster, listTopics,
   * listOffsets, listGroups and describeConfigs of a few topics and groups, read-only.
   */
  @PostMapping("/test")
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(AuditEvent.KAFKA_CLUSTER_TESTED)
  @Operation(
      operationId = "admin_kafka_clusters_test",
      summary = "Test Kafka connection settings",
      description =
          "Read-only Admin API calls with the given values (two tests at a time, 429 busy). The"
              + " result carries reason codes and the client's error class names only.")
  public Envelope<KafkaAdminDtos.TestResultView> test(
      @RequestBody(required = false) KafkaAdminDtos.TestRequest body, HttpServletRequest request) {
    if (body == null || body.cluster() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cluster", "required");
    }
    return Envelope.of(
        KafkaAdminDtos.TestResultView.of(
            service.test(body.cluster().command(), null, Actor.user(principal(), request))));
  }

  /**
   * Tests changed values of a saved cluster; without a password the stored one is used for the same
   * destination only.
   */
  @PostMapping("/{id}/test")
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(AuditEvent.KAFKA_CLUSTER_TESTED)
  @Operation(
      operationId = "admin_kafka_clusters_test_saved",
      summary = "Test a saved Kafka cluster",
      description =
          "As POST /test; an absent password uses the stored one when the destination is the"
              + " same. An absent body tests the saved values.")
  public Envelope<KafkaAdminDtos.TestResultView> testSaved(
      @PathVariable("id") String id,
      @RequestBody(required = false) KafkaAdminDtos.TestRequest body,
      HttpServletRequest request) {
    UUID clusterId = clusterId(id);
    KafkaClusterService.Command command =
        body == null || body.cluster() == null
            ? service.savedCommand(clusterId)
            : body.cluster().command();
    return Envelope.of(
        KafkaAdminDtos.TestResultView.of(
            service.test(command, clusterId, Actor.user(principal(), request))));
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  private static UUID clusterId(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "id");
  }
}
