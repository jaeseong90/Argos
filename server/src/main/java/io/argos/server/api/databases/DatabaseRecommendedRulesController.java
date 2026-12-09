/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.alert.AlertRuleService;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.integrations.embedded.IntegrationTargetService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Apply recommended rules" of Database Monitoring (docs/21 section 7, ADR-0011 C-323): the {@code
 * db_*} templates are server rules created only when chosen. Once a database target is registered
 * the UI offers them ({@code show_hint}); applying creates the server rules of the recommended
 * templates (all but the plan cost change and the new recommendation templates, which stay opt-in),
 * skipping templates whose rules exist or existed. A template with several parts creates one rule
 * per part. Each new rule is audited as {@code RULE_CREATED}.
 */
@RestController
@RequestMapping("/api/v1/admin/databases/recommended-rules")
@RequiresRole(Role.ADMIN)
public class DatabaseRecommendedRulesController {

  /** The database templates. */
  static final Predicate<DefaultTemplates.Template> DATABASE = t -> t.key().startsWith("db_");

  /** Database templates outside "apply all": informational, chosen one by one. */
  static final Set<String> OPT_IN =
      Set.of(DefaultTemplates.DB_PLAN_REGRESSION, DefaultTemplates.DB_RECOMMENDATIONS);

  private final AlertRuleService rules;
  private final ObjectProvider<IntegrationTargetService> targets;
  private final AuditService audit;

  public DatabaseRecommendedRulesController(
      AlertRuleService rules,
      ObjectProvider<IntegrationTargetService> targets,
      AuditService audit) {
    this.rules = rules;
    this.targets = targets;
    this.audit = audit;
  }

  /** Whether a template is part of "apply all". */
  static boolean recommended(String key) {
    return !OPT_IN.contains(key);
  }

  /** One database template and whether its rules exist. */
  @Schema(name = "DatabaseRecommendedRule")
  public record RecommendedRule(
      @Schema(description = "Template key (db_*); the UI translates by key") String key,
      @Schema(description = "English name") String name,
      @Schema(
              description =
                  "Its rules exist (or existed: a deleted rule counts, it is not created again)")
          boolean created,
      @Schema(
              description =
                  "Part of 'apply all' (the plan cost change and new recommendation templates are"
                      + " not)")
          boolean recommended) {}

  /** {@code GET /admin/databases/recommended-rules}. */
  @Schema(name = "DatabaseRecommendedRules")
  public record RecommendedRules(
      @Schema(description = "Registered database targets") int targets,
      @Schema(description = "Recommended templates whose rules were never created") int missing,
      @Schema(description = "targets > 0 and missing > 0: offer 'apply recommended rules'")
          @JsonProperty("show_hint")
          boolean showHint,
      List<RecommendedRule> templates) {}

  /** {@code POST /admin/databases/recommended-rules/apply}. */
  @Schema(name = "DatabaseRecommendedApplyRequest")
  public record RecommendedApplyRequest(
      @Schema(description = "Template keys (db_*); absent: every recommended template")
          @Nullable List<String> keys) {}

  /** A template not created by an apply. */
  @Schema(name = "DatabaseRecommendedRuleSkipped")
  public record RecommendedSkipped(
      String key,
      @Schema(
              description = "Why it was not created",
              allowableValues = {"exists", "unknown_template", "app_scope"})
          String reason) {}

  /** The result of an apply. */
  @Schema(name = "DatabaseRecommendedRulesApplied")
  public record RecommendedApplied(
      @Schema(description = "The new server alert rules") List<String> created,
      List<RecommendedSkipped> skipped) {}

  /** The database templates and whether their rules exist. */
  @GetMapping
  @Operation(
      operationId = "databases_admin_recommended_rules_get",
      summary = "Recommended database alert rules",
      description =
          "The database alert templates (server rules, created only when chosen) and whether"
              + " their rules exist; show_hint is true when database targets are registered and a"
              + " recommended template has no rule yet.")
  public Envelope<RecommendedRules> get() {
    List<RecommendedRule> out = new ArrayList<>();
    int missing = 0;
    for (TemplateService.ServerTemplateState s : rules.serverTemplateStates(DATABASE)) {
      boolean rec = recommended(s.key());
      if (rec && !s.created()) {
        missing++;
      }
      out.add(new RecommendedRule(s.key(), s.name(), s.created(), rec));
    }
    IntegrationTargetService service = targets.getIfAvailable();
    int n = service == null ? 0 : service.list().size();
    return Envelope.of(new RecommendedRules(n, missing, n > 0 && missing > 0, out));
  }

  /** Creates the rules of the chosen (default: recommended) database templates. */
  @PostMapping("/apply")
  @ArgosAudit(AuditEvent.RULE_CREATED)
  @Operation(
      operationId = "databases_admin_recommended_rules_apply",
      summary = "Apply recommended database alert rules",
      description =
          "Creates the server alert rules of the given db_* templates (absent: every recommended"
              + " one, not the plan cost change and new recommendation templates), one rule per"
              + " template part. A template whose rules exist or existed is skipped (exists); a key"
              + " that is not a database template is skipped (unknown_template).")
  public Envelope<RecommendedApplied> apply(
      @RequestBody(required = false) @Nullable RecommendedApplyRequest body,
      HttpServletRequest request) {
    List<String> keys = body == null ? null : body.keys();
    if (keys != null) {
      QueryLimits.array("keys", keys, QueryLimits.MAX_ARRAY_VALUES);
    }
    ArgosPrincipal p =
        ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    Predicate<DefaultTemplates.Template> eligible =
        keys == null ? DATABASE.and(t -> recommended(t.key())) : DATABASE;
    TemplateService.ApplyResult r = rules.applyServerTemplates(keys, eligible, p.userId());
    Actor actor = Actor.user(p, request);
    for (UUID created : r.created()) {
      audit.record(
          AuditEvent.RULE_CREATED,
          actor,
          new Target("rule", created.toString(), null),
          AuditResult.success("template"),
          null,
          Map.of("source", "database_recommended"));
    }
    return Envelope.of(
        new RecommendedApplied(
            r.created().stream().map(UUID::toString).toList(),
            r.skipped().stream().map(s -> new RecommendedSkipped(s.key(), s.reason())).toList()));
  }
}
