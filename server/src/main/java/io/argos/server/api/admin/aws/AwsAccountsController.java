/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.admin.aws;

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
import io.argos.server.integrations.aws.account.AwsExtraMetrics;
import io.argos.server.integrations.embedded.aws.AwsAccountService;
import io.argos.server.web.security.RateLimitBucket;
import io.argos.server.web.security.RateLimited;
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
 * AWS account connections of the EC2 and MSK collection: {@code /api/v1/admin/aws-accounts}
 * (docs/27 sections 3.1 and 4, ADR-0011 C-334, SEC-141). Administrators only: a connection is a
 * global object, its secret access key is write-only, and a test calls AWS. Every change and every
 * test is audited.
 */
@RestController
@RequestMapping("/api/v1/admin/aws-accounts")
@RequiresRole(Role.ADMIN)
public class AwsAccountsController {

  private final AwsAccountService service;

  public AwsAccountsController(AwsAccountService service) {
    this.service = service;
  }

  /** The connections by name, with the runner's status per region and the cost estimate. */
  @GetMapping
  @ArgosLimits(rowsMax = AwsAccountService.MAX_ACCOUNTS)
  public Envelope<List<AwsAccountDtos.AccountView>> list() {
    List<AwsAccountService.View> all = service.list();
    boolean truncated = all.size() > AwsAccountService.MAX_ACCOUNTS;
    return Envelope.of(
        (truncated ? all.subList(0, AwsAccountService.MAX_ACCOUNTS) : all)
            .stream().map(AwsAccountDtos.AccountView::of).toList(),
        truncated);
  }

  /**
   * The extra metric presets of the screen (ADR-0011 C-347: ALB, NLB, NAT Gateway, EBS, SQS,
   * Lambda): entries to add to {@code extra_metrics}.
   */
  @GetMapping("/presets")
  public Envelope<List<AwsAccountDtos.PresetView>> presets() {
    return Envelope.of(
        AwsExtraMetrics.PRESETS.stream().map(AwsAccountDtos.PresetView::of).toList());
  }

  /** One connection. */
  @GetMapping("/{id}")
  public Envelope<AwsAccountDtos.AccountView> get(@PathVariable("id") String id) {
    return Envelope.of(AwsAccountDtos.AccountView.of(service.get(accountId(id))));
  }

  /**
   * Registers a connection (at most 50). 409 {@code secret_unavailable} without a master key for an
   * access key; 422 {@code cost_limit} when the estimate of what the save's discovery found (the
   * calls of the test) exceeds the cap. A failed discovery saves the connection with nothing
   * billable requested until the runner has checked the cap (docs/27 section 3.1.5).
   */
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(AuditEvent.AWS_ACCOUNT_CREATED)
  public Envelope<AwsAccountDtos.AccountView> create(
      @RequestBody(required = false) AwsAccountDtos.AccountRequest body,
      HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "required");
    }
    ArgosPrincipal principal = principal();
    return Envelope.of(
        AwsAccountDtos.AccountView.of(
            service.create(body.command(), Actor.user(principal, request), principal.userId())));
  }

  /**
   * Replaces a connection's fields; the secret access key only when given (required again when the
   * key id changes). 422 {@code cost_limit} when the estimate of the runner's inventory (or of a
   * discovery when the runner does not know the new regions, services or filter) at the new
   * interval exceeds the new cap, unless the save neither raises the estimate nor lowers the cap.
   */
  @PutMapping("/{id}")
  @ArgosAudit(AuditEvent.AWS_ACCOUNT_UPDATED)
  public Envelope<AwsAccountDtos.AccountView> update(
      @PathVariable("id") String id,
      @RequestBody(required = false) AwsAccountDtos.AccountRequest body,
      HttpServletRequest request) {
    UUID accountId = accountId(id);
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "required");
    }
    ArgosPrincipal principal = principal();
    return Envelope.of(
        AwsAccountDtos.AccountView.of(
            service.update(
                accountId, body.command(), Actor.user(principal, request), principal.userId())));
  }

  /** Deletes a connection and its encrypted secret (its entities age out like other sources). */
  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(AuditEvent.AWS_ACCOUNT_DELETED)
  public void delete(@PathVariable("id") String id, HttpServletRequest request) {
    service.delete(accountId(id), Actor.user(principal(), request));
  }

  /**
   * Tests a connection with values that are not saved (two tests at a time at most): the caller
   * identity, then per region the EC2 instances of the tag filter and the MSK clusters with their
   * brokers and consumer lag pairs, and the monthly estimate of what was found. AWS errors are
   * reason codes, scrubbed AWS error codes and the IAM action that failed; no secret is returned or
   * logged.
   */
  @PostMapping("/test")
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(AuditEvent.AWS_ACCOUNT_TESTED)
  public Envelope<AwsAccountDtos.TestResultView> test(
      @RequestBody(required = false) AwsAccountDtos.TestRequest body, HttpServletRequest request) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("name", "required");
    }
    UUID saved =
        body.accountId() == null || body.accountId().isBlank()
            ? null
            : ObjectAccessPolicy.requireUuidV4(body.accountId(), "account_id");
    return Envelope.of(
        AwsAccountDtos.TestResultView.of(
            service.test(body.command(), saved, Actor.user(principal(), request))));
  }

  /** Tests a saved connection as stored. */
  @PostMapping("/{id}/test")
  @RateLimited(RateLimitBucket.HEAVY)
  @ArgosAudit(AuditEvent.AWS_ACCOUNT_TESTED)
  public Envelope<AwsAccountDtos.TestResultView> testSaved(
      @PathVariable("id") String id, HttpServletRequest request) {
    UUID accountId = accountId(id);
    return Envelope.of(
        AwsAccountDtos.TestResultView.of(
            service.testSaved(accountId, Actor.user(principal(), request))));
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  private static UUID accountId(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "id");
  }
}
