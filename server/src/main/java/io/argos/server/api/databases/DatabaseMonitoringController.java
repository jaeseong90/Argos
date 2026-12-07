/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.embedded.IntegrationTargetService;
import io.argos.server.integrations.runner.TargetHealth;
import io.argos.server.integrations.spi.ItemStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * The monitoring status of a database entity for everyone who may see it (ADR-0011 C-289, C-295
 * (4)): {@code GET /api/v1/databases/{entityId}/monitoring}. Whether the database (an instance, or
 * an AWS cluster through its member instances) is monitored, its last connection check, and the
 * status and reason code of each collection item. No secret, no account, no driver detail and no
 * database message: those are for administrators ({@code /admin/integrations}). A hidden entity, an
 * unknown one and one that is not a database answer 404.
 */
@RestController
@RequiresRole(Role.VIEWER)
public class DatabaseMonitoringController {

  private final IntegrationTargetService service;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;

  public DatabaseMonitoringController(
      IntegrationTargetService service,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access) {
    this.service = service;
    this.registry = registry;
    this.access = access;
  }

  /** One item of a monitored instance. */
  record ItemView(
      String item,
      @Schema(allowableValues = {"ok", "warning", "critical", "unknown"}) String status,
      @Nullable String reason,
      @JsonProperty("last_run_at") @Nullable Instant lastRunAt,
      @JsonProperty("last_ok_at") @Nullable Instant lastOkAt) {}

  /** One monitored instance behind the entity. */
  record InstanceView(
      @Schema(description = "The DATABASE entity of the instance (unsigned decimal)")
          @JsonProperty("entity_id")
          String entityId,
      @ArgosUntrusted String name,
      String vendor,
      String variant,
      @Schema(description = "instance (the entity itself) or cluster_member") String role,
      boolean enabled,
      @Schema(allowableValues = {"pending", "connected", "backoff", "disabled", "runner_disabled"})
          String state,
      @Schema(allowableValues = {"ok", "warning", "critical", "unknown"}) String overall,
      @Nullable String reason,
      @JsonProperty("last_check_at") @Nullable Instant lastCheckAt,
      @JsonProperty("next_check_at") @Nullable Instant nextCheckAt,
      @JsonProperty("server_version") @Nullable String serverVersion,
      List<ItemView> items) {}

  /** {@code GET /databases/{entityId}/monitoring}. */
  record MonitoringView(
      @JsonProperty("entity_id") String entityId,
      boolean monitored,
      @Schema(
              description = "The worst status of the monitored instances; unknown when none",
              allowableValues = {"ok", "warning", "critical", "unknown"})
          String overall,
      @Nullable String reason,
      @JsonProperty("last_check_at") @Nullable Instant lastCheckAt,
      List<InstanceView> instances) {}

  /** The monitoring status of a database entity. */
  @GetMapping("/api/v1/databases/{entityId}/monitoring")
  public Envelope<MonitoringView> monitoring(@PathVariable("entityId") String entityId) {
    long id;
    try {
      id = EntityIds.parse(entityId);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entityId", "invalid");
    }
    ArgosPrincipal principal =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    EntityRegistry r = registry.getIfAvailable();
    EntityAccess a = access.getIfAvailable();
    Optional<EntityView> entity = r == null ? Optional.empty() : r.find(id);
    boolean visible = a == null ? principal.hasRole(Role.ADMIN) : a.canSee(principal, id);
    if (entity.isEmpty() || entity.get().kind() != EntityKind.DATABASE || !visible) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    List<InstanceView> instances = new ArrayList<>();
    ItemStatus overall = null;
    String reason = null;
    Instant last = null;
    for (IntegrationTargetService.View v : service.monitoring(id)) {
      IntegrationTarget t = v.target();
      TargetHealth h = v.health();
      List<ItemView> items =
          h.items().stream()
              .map(
                  i ->
                      new ItemView(
                          i.item(),
                          i.status().key(),
                          i.reason(),
                          millis(i.lastRunAt()),
                          millis(i.lastOkAt())))
              .toList();
      instances.add(
          new InstanceView(
              EntityIds.format(t.spec().entityId()),
              t.name(),
              t.spec().vendor().key(),
              t.placement().variant().key(),
              t.spec().entityId() == id ? "instance" : "cluster_member",
              t.enabled(),
              h.state().key(),
              h.overall().key(),
              h.reason(),
              millis(h.lastCheckAt()),
              millis(h.nextCheckAt()),
              h.serverVersion() != null ? h.serverVersion() : t.serverVersion(),
              items));
      if (t.enabled()) {
        if (overall == null || h.overall().worse(overall) != overall) {
          reason = h.reason();
        }
        overall = overall == null ? h.overall() : overall.worse(h.overall());
      }
      if (h.lastCheckAt() != null && (last == null || h.lastCheckAt().isAfter(last))) {
        last = h.lastCheckAt();
      }
    }
    instances.sort(Comparator.comparing(InstanceView::name));
    boolean monitored = !instances.isEmpty();
    ItemStatus status = overall == null ? ItemStatus.UNKNOWN : overall;
    String why = monitored ? reason : null;
    if (monitored && overall == null) {
      why = Reasons.TARGET_DISABLED;
    }
    return Envelope.of(
        new MonitoringView(
            EntityIds.format(id),
            monitored,
            status.key(),
            status == ItemStatus.OK ? null : why,
            millis(last),
            instances));
  }

  private static @Nullable Instant millis(@Nullable Instant i) {
    return i == null ? null : i.truncatedTo(ChronoUnit.MILLIS);
  }
}
