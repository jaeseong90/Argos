/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.integrations;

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
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.embedded.IntegrationTargetService;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.web.security.RateLimitBucket;
import io.argos.server.web.security.RateLimited;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 * Database monitoring targets: {@code /api/v1/admin/integrations/*} (ADR-0011 C-295 (4), SEC-100).
 * Administrators only (an administrator always has the {@code all} application scope): the targets
 * are global objects, their passwords are write-only, and a connection test reaches a host. Every
 * change and every test is audited.
 */
@RestController
@RequestMapping("/api/v1/admin/integrations")
@RequiresRole(Role.ADMIN)
public class IntegrationsController {

  private final IntegrationTargetService service;

  public IntegrationsController(IntegrationTargetService service) {
    this.service = service;
  }

  /** The monitored databases, by name, with the runner's status. */
  @GetMapping("/targets")
  @ArgosLimits(rowsMax = TargetRules.MAX_TARGETS)
  public Envelope<List<IntegrationDtos.TargetView>> list() {
    List<IntegrationTargetService.View> all = service.list();
    boolean truncated = all.size() > TargetRules.MAX_TARGETS;
    List<CollectionItem> catalog = service.items();
    return Envelope.of(
        (truncated ? all.subList(0, TargetRules.MAX_TARGETS) : all)
            .stream().map(v -> IntegrationDtos.TargetView.of(v, catalog)).toList(),
        truncated);
  }

  /** One monitored database. */
  @GetMapping("/targets/{id}")
  public Envelope<IntegrationDtos.TargetView> get(@PathVariable("id") String id) {
    return Envelope.of(IntegrationDtos.TargetView.of(service.get(targetId(id)), service.items()));
  }

  /**
   * Registers a database (at most 200; one per server instance). 409 {@code secret_unavailable}
   * without a master key.
   */
  @PostMapping("/targets")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.INTEGRATION_TARGET_CREATED)
  public Envelope<IntegrationDtos.TargetView> create(
      @RequestBody(required = false) IntegrationDtos.TargetRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("vendor", "required");
    }
    ArgosPrincipal principal = principal();
    return Envelope.of(
        IntegrationDtos.TargetView.of(
            service.create(body.command(), Actor.user(principal, request), principal.userId()),
            service.items()));
  }

  /**
   * Replaces a database's fields; the password only when given (required again when the destination
   * changes).
   */
  @PutMapping("/targets/{id}")
  @ArgosAudit(AuditEvent.INTEGRATION_TARGET_UPDATED)
  public Envelope<IntegrationDtos.TargetView> update(
      @PathVariable("id") String id,
      @RequestBody(required = false) IntegrationDtos.TargetRequest body,
      HttpServletRequest request) {
    UUID targetId = targetId(id);
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("vendor", "required");
    }
    ArgosPrincipal principal = principal();
    return Envelope.of(
        IntegrationDtos.TargetView.of(
            service.update(
                targetId, body.command(), Actor.user(principal, request), principal.userId()),
            service.items()));
  }

  /** Deletes a database and its encrypted password. */
  @DeleteMapping("/targets/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.INTEGRATION_TARGET_DELETED)
  public void delete(@PathVariable("id") String id, HttpServletRequest request) {
    UUID targetId = targetId(id);
    service.delete(targetId, Actor.user(principal(), request));
  }

  /**
   * Tests a connection with values that are not saved (two tests at a time at most). The database's
   * response is reported as reason codes and a scrubbed message only.
   */
  @PostMapping("/targets/test")
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(AuditEvent.INTEGRATION_TARGET_TESTED)
  public Envelope<IntegrationDtos.TestResultView> test(
      @RequestBody(required = false) IntegrationDtos.TestRequest body, HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("vendor", "required");
    }
    UUID targetId =
        body.targetId() == null || body.targetId().isBlank()
            ? null
            : ObjectAccessPolicy.requireUuidV4(body.targetId(), "target_id");
    return Envelope.of(
        IntegrationDtos.TestResultView.of(
            service.test(body.command(), targetId, Actor.user(principal(), request))));
  }

  /**
   * Tests CloudWatch access with settings that are not saved (docs/21 section 5.4): the caller
   * identity, the DB instance, one metric and the events, in the target's region only. AWS errors
   * are reported as reason codes and scrubbed AWS error codes; no secret is returned or logged.
   */
  @PostMapping("/targets/test-cloudwatch")
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(AuditEvent.INTEGRATION_TARGET_TESTED)
  public Envelope<IntegrationDtos.CloudWatchTestResultView> testCloudWatch(
      @RequestBody(required = false) IntegrationDtos.CloudWatchTestRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cloudwatch", "required");
    }
    UUID targetId =
        body.targetId() == null || body.targetId().isBlank()
            ? null
            : ObjectAccessPolicy.requireUuidV4(body.targetId(), "target_id");
    return Envelope.of(
        IntegrationDtos.CloudWatchTestResultView.of(
            service.testCloudWatch(body.command(), targetId, Actor.user(principal(), request))));
  }

  /** The runner's health of a database, per collection item. */
  @GetMapping("/targets/{id}/health")
  public Envelope<IntegrationDtos.HealthView> health(@PathVariable("id") String id) {
    return Envelope.of(IntegrationDtos.HealthView.of(service.health(targetId(id))));
  }

  /**
   * The JDBC drivers: shipped ones and the jars of the driver directory (names, versions, SHA-256,
   * supported server versions) and the targets that use each.
   */
  @GetMapping("/drivers")
  @RateLimited(RateLimitBucket.HEAVY)
  public Envelope<IntegrationDtos.DriversView> drivers() {
    Map<UUID, String[]> targets = new HashMap<>();
    for (IntegrationTargetService.View v : service.list()) {
      IntegrationTarget t = v.target();
      targets.put(t.id(), new String[] {t.name(), t.spec().vendor().key()});
    }
    return Envelope.of(
        IntegrationDtos.DriversView.of(service.drivers(), service.healthAll(), targets));
  }

  /** The collection items a target can have (the form's toggles). */
  @GetMapping("/items")
  public Envelope<List<IntegrationDtos.ItemCatalogView>> items() {
    return Envelope.of(service.items().stream().map(IntegrationDtos.ItemCatalogView::of).toList());
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  private static UUID targetId(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "id");
  }
}
