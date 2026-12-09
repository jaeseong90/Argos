/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.alert.AlertRuleService;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.alert.templates.NetworkTemplates;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.api.Envelope;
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
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Apply recommended rules" of network device monitoring (docs/24 section 10, ADR-0011 C-307 (8)):
 * the 17 {@code ndm_*} templates are server rules created only when chosen. After the first device
 * is registered the UI offers them ({@code show_hint}); applying creates the server rules of the
 * recommended templates (every one but the selected-trap template, which stays opt-in), skipping
 * templates whose rules exist or existed. Each new rule is audited as {@code RULE_CREATED}.
 */
@RestController
@RequestMapping("/api/v1/admin/network/recommended-rules")
@RequiresRole(Role.ADMIN)
public class NetworkRecommendedRulesController {

  /** The network templates. */
  static final Predicate<DefaultTemplates.Template> NETWORK = t -> t.key().startsWith("ndm_");

  private final AlertRuleService rules;
  private final NdmDeviceRepository devices;
  private final AuditService audit;

  public NetworkRecommendedRulesController(
      AlertRuleService rules, NdmDeviceRepository devices, AuditService audit) {
    this.rules = rules;
    this.devices = devices;
    this.audit = audit;
  }

  /** Whether a template is part of "apply all". */
  static boolean recommended(String key) {
    return !NetworkTemplates.TRAP.equals(key);
  }

  /** The network templates and whether their rules exist. */
  @GetMapping
  @Operation(
      operationId = "network_admin_recommended_rules_get",
      summary = "Recommended network alert rules",
      description =
          "The 17 network alert templates (server rules, created only when chosen) and whether"
              + " their rules exist; show_hint is true when devices are registered and a"
              + " recommended template has no rule yet.")
  public Envelope<NetworkDtos.RecommendedRules> get() {
    List<NetworkDtos.RecommendedRule> out = new ArrayList<>();
    int missing = 0;
    for (TemplateService.ServerTemplateState s : rules.serverTemplateStates(NETWORK)) {
      boolean rec = recommended(s.key());
      if (rec && !s.created()) {
        missing++;
      }
      out.add(new NetworkDtos.RecommendedRule(s.key(), s.name(), s.created(), rec));
    }
    int n = devices.list().size();
    return Envelope.of(new NetworkDtos.RecommendedRules(n, missing, n > 0 && missing > 0, out));
  }

  /** Creates the rules of the chosen (default: recommended) network templates. */
  @PostMapping("/apply")
  @ArgosAudit(AuditEvent.RULE_CREATED)
  @Operation(
      operationId = "network_admin_recommended_rules_apply",
      summary = "Apply recommended network alert rules",
      description =
          "Creates the server alert rules of the given ndm_* templates (absent: every recommended"
              + " one, not the selected-trap template). A template whose rules exist or existed is"
              + " skipped (exists); a key that is not a network template is skipped"
              + " (unknown_template).")
  public Envelope<NetworkDtos.RecommendedApplied> apply(
      @RequestBody(required = false) NetworkDtos.@Nullable RecommendedApplyRequest body,
      HttpServletRequest request) {
    List<String> keys = body == null ? null : body.keys();
    if (keys != null) {
      QueryLimits.array("keys", keys, QueryLimits.MAX_ARRAY_VALUES);
    }
    ArgosPrincipal p = NetworkController.principal();
    Predicate<DefaultTemplates.Template> eligible =
        keys == null ? NETWORK.and(t -> recommended(t.key())) : NETWORK;
    TemplateService.ApplyResult r = rules.applyServerTemplates(keys, eligible, p.userId());
    Actor actor = Actor.user(p, request);
    for (UUID created : r.created()) {
      audit.record(
          AuditEvent.RULE_CREATED,
          actor,
          new Target("rule", created.toString(), null),
          AuditResult.success("template"),
          null,
          Map.of("source", "network_recommended"));
    }
    return Envelope.of(
        new NetworkDtos.RecommendedApplied(
            r.created().stream().map(UUID::toString).toList(),
            r.skipped().stream()
                .map(s -> new NetworkDtos.RecommendedSkipped(s.key(), s.reason()))
                .toList()));
  }
}
