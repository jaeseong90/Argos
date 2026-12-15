/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.kafka;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Kafka and MSK clusters for viewers: {@code /api/v1/kafka/*} (docs/27 section 4, ADR-0011 C-335).
 * Visibility follows the entity catalog: administrators and {@code all} users see every cluster,
 * others the clusters assigned to one of their teams; brokers and consumer groups follow their
 * cluster; a hidden or unknown entity is 404.
 */
@RestController
@RequestMapping("/api/v1/kafka")
@RequiresRole(Role.VIEWER)
public class KafkaController {

  private final KafkaQueries queries;

  public KafkaController(KafkaQueries queries) {
    this.queries = queries;
  }

  /** The visible clusters. */
  @GetMapping("/clusters")
  @ArgosLimits(rowsMax = KafkaQueries.MAX_CLUSTERS)
  @Operation(
      operationId = "kafka_clusters_list",
      summary = "List Kafka clusters",
      description =
          "Every visible Kafka cluster entity by name: clusters registered for the Kafka"
              + " integration (source admin_client: the last poll's brokers, partitions, topics"
              + " and consumer groups) and MSK clusters of the AWS integration (source"
              + " cloudwatch: the aws_msk_* metrics of the last 15 minutes), or both. While the"
              + " last poll of a registered cluster failed (state down), brokers_up is null:"
              + " the brokers are unknown (ADR-0011 C-341 (4)).")
  public Envelope<KafkaDtos.ClusterList> list() {
    return Envelope.of(queries.list(principal()));
  }

  /** One cluster with its brokers, topics and consumer groups. */
  @GetMapping("/clusters/{entityId}")
  @Operation(
      operationId = "kafka_clusters_get",
      summary = "Get a Kafka cluster",
      description =
          "Brokers (up, host, rack), topics (inflow, partition state, watched inflow) and"
              + " consumer groups (state, members, lag, estimated time lag, stall). Topics need"
              + " the Admin API (admin_client); an MSK-only cluster shows its brokers and groups"
              + " with CloudWatch figures. While the last poll failed (cluster state down), each"
              + " broker's up is null (unknown) and last_seen says when it was last in the"
              + " metadata (ADR-0011 C-341 (4)).")
  public Envelope<KafkaDtos.ClusterDetail> cluster(@PathVariable("entityId") String entityId) {
    return Envelope.of(queries.cluster(principal(), id(entityId, "entityId")));
  }

  /** One consumer group with its lag per topic. */
  @GetMapping("/clusters/{entityId}/groups/{groupEntityId}")
  @Operation(
      operationId = "kafka_consumer_group_get",
      summary = "Get a Kafka consumer group",
      description =
          "Per topic: partitions, lag in messages, largest partition lag, estimated time lag"
              + " (lag_seconds_lower_bound when older than the offsets kept) and stall.")
  public Envelope<KafkaDtos.GroupDetail> group(
      @PathVariable("entityId") String entityId,
      @PathVariable("groupEntityId") String groupEntityId) {
    return Envelope.of(
        queries.group(principal(), id(entityId, "entityId"), id(groupEntityId, "groupEntityId")));
  }

  private static long id(String text, String field) {
    try {
      return EntityIds.parse(text);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid");
    }
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
