/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.routing;

import io.argos.server.alert.api.AlertNotification;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.CreateResult;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.HistoryRow;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.InhibitionRow;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository.PolicyRow;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.argos.server.storage.query.lookup.AppDirectory.AppInfo;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Notification policies, inhibition rules and the routing preview behind the REST API of 14 §4.13
 * {@code /alerts/routing/*} (ADR-0010 C-274). Every change validates the object ({@link
 * RoutingCodec}: {@code 400 invalid_request} with one detail per field), checks the limits ({@code
 * 400 limit_exceeded}: {@value #MAX_POLICIES} policies, {@value #MAX_INHIBITIONS} inhibition rules)
 * and that the channels, teams and users exist (C-284 (5)), writes {@code alert_policy_history} (no
 * audit event, C-274 (6)) and reloads the engine's routing.
 */
public class RoutingService {

  /** Policies at most. */
  public static final int MAX_POLICIES = 100;

  /** Inhibition rules at most. */
  public static final int MAX_INHIBITIONS = 50;

  private static final Logger LOG = LoggerFactory.getLogger(RoutingService.class);

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** Users a preview lists at most (the rest are counted). */
  public static final int MAX_PREVIEW_USERS = 100;

  private final RoutingRepository repository;
  private final AppDirectory apps;
  private final AlertEngine engine;
  private final AudienceRepository people;

  public RoutingService(RoutingRepository repository, AppDirectory apps, AlertEngine engine) {
    this(repository, apps, engine, null);
  }

  /**
   * The service.
   *
   * @param people the teams and subscriptions (C-284), or null: previews show no team or
   *     subscription and policy team and user targets are not checked
   */
  public RoutingService(
      RoutingRepository repository,
      AppDirectory apps,
      AlertEngine engine,
      AudienceRepository people) {
    this.repository = repository;
    this.apps = apps;
    this.engine = engine;
    this.people = people;
  }

  /**
   * A stored policy as the API returns it.
   *
   * @param policy the policy
   * @param version its version
   * @param createdAt creation time
   * @param updatedAt last change
   * @param updatedByName the name of the user of the last change, or null
   */
  public record PolicyView(
      NotificationPolicy policy,
      int version,
      Instant createdAt,
      Instant updatedAt,
      String updatedByName) {}

  /**
   * A stored inhibition rule as the API returns it.
   *
   * @param rule the rule
   * @param version its version
   * @param createdAt creation time
   * @param updatedAt last change
   * @param updatedByName the name of the user of the last change, or null
   */
  public record InhibitionView(
      InhibitionRule rule,
      int version,
      Instant createdAt,
      Instant updatedAt,
      String updatedByName) {}

  // --- policies -------------------------------------------------------------------------------

  /** Every policy in order. */
  public List<PolicyView> policies() {
    List<PolicyView> out = new ArrayList<>();
    for (PolicyRow row : repository.policies()) {
      view(row).ifPresent(out::add);
    }
    return out;
  }

  /** Creates a policy at the end of the list. */
  public PolicyView createPolicy(JsonNode body, UUID actor) {
    RoutingCodec.PolicySpec spec = RoutingCodec.parsePolicy(body);
    checkTargets(spec);
    UUID id = UUID.randomUUID();
    CreateResult r =
        repository.insertPolicy(
            id,
            spec.name(),
            spec.enabled(),
            JSON.writeValueAsString(RoutingCodec.toJson(spec)),
            MAX_POLICIES,
            actor);
    if (r == CreateResult.LIMIT_REACHED) {
      throw new ApiException(
              ErrorCode.LIMIT_EXCEEDED, "At most " + MAX_POLICIES + " notification policies")
          .detail("policies", "max_" + MAX_POLICIES);
    }
    reload();
    return repository.policy(id).flatMap(RoutingService::view).orElseThrow();
  }

  /** Replaces a policy (its position stays). */
  public PolicyView updatePolicy(UUID id, JsonNode body, UUID actor) {
    if (repository.policy(id).isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    RoutingCodec.PolicySpec spec = RoutingCodec.parsePolicy(body);
    checkTargets(spec);
    if (repository
        .updatePolicy(
            id,
            spec.name(),
            spec.enabled(),
            JSON.writeValueAsString(RoutingCodec.toJson(spec)),
            actor)
        .isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    reload();
    return repository.policy(id).flatMap(RoutingService::view).orElseThrow();
  }

  /** Deletes a policy; the ones after it move up. */
  public void deletePolicy(UUID id, UUID actor) {
    if (!repository.deletePolicy(id, actor)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    reload();
  }

  /**
   * Sets the order of the policies ({@code {"policy_ids": [...]}}, every policy once): {@code 409
   * invalid_state} when the ids are not exactly the stored policies (another change came first).
   */
  public List<PolicyView> reorder(JsonNode body, UUID actor) {
    List<UUID> ids = RoutingCodec.parseOrder(body, MAX_POLICIES);
    ArrayNode order = JSON.createArrayNode();
    ids.forEach(id -> order.add(id.toString()));
    ObjectNode spec = JSON.createObjectNode();
    spec.set("policy_ids", order);
    if (!repository.reorder(ids, JSON.writeValueAsString(spec), actor)) {
      throw new ApiException(
              ErrorCode.INVALID_STATE, "The ids are not the current notification policies")
          .detail("policy_ids", "not_current");
    }
    reload();
    return policies();
  }

  // --- inhibition rules -----------------------------------------------------------------------

  /** Every inhibition rule, oldest first. */
  public List<InhibitionView> inhibitions() {
    List<InhibitionView> out = new ArrayList<>();
    for (InhibitionRow row : repository.inhibitions()) {
      view(row).ifPresent(out::add);
    }
    return out;
  }

  /** Creates an inhibition rule. */
  public InhibitionView createInhibition(JsonNode body, UUID actor) {
    RoutingCodec.InhibitionSpec spec = RoutingCodec.parseInhibition(body);
    UUID id = UUID.randomUUID();
    CreateResult r =
        repository.insertInhibition(
            id,
            spec.name(),
            spec.enabled(),
            JSON.writeValueAsString(RoutingCodec.toJson(spec)),
            MAX_INHIBITIONS,
            actor);
    if (r == CreateResult.LIMIT_REACHED) {
      throw new ApiException(
              ErrorCode.LIMIT_EXCEEDED, "At most " + MAX_INHIBITIONS + " inhibition rules")
          .detail("inhibitions", "max_" + MAX_INHIBITIONS);
    }
    reload();
    return repository.inhibition(id).flatMap(RoutingService::view).orElseThrow();
  }

  /** Replaces an inhibition rule. */
  public InhibitionView updateInhibition(UUID id, JsonNode body, UUID actor) {
    if (repository.inhibition(id).isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    RoutingCodec.InhibitionSpec spec = RoutingCodec.parseInhibition(body);
    if (repository
        .updateInhibition(
            id,
            spec.name(),
            spec.enabled(),
            JSON.writeValueAsString(RoutingCodec.toJson(spec)),
            actor)
        .isEmpty()) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    reload();
    return repository.inhibition(id).flatMap(RoutingService::view).orElseThrow();
  }

  /** Deletes an inhibition rule. */
  public void deleteInhibition(UUID id, UUID actor) {
    if (!repository.deleteInhibition(id, actor)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    reload();
  }

  /** The newest changes of the routing objects. */
  public List<HistoryRow> history(int limit) {
    return repository.history(limit);
  }

  /** Users the recipient directory lists at most. */
  public static final int MAX_DIRECTORY_USERS = 2_000;

  /**
   * The teams and users a policy can name (ADR-0010 C-284 (5)): every team with its member count
   * and settings, and the enabled users with whether they have an address (never the address).
   *
   * @param teams the teams by name
   * @param users the users by name, at most {@value #MAX_DIRECTORY_USERS}
   * @param truncated whether more users exist
   */
  public record Directory(
      List<Audience.Team> teams, List<AudienceRepository.UserRef> users, boolean truncated) {}

  /** The recipient directory of the policy editor. */
  public Directory directory() {
    if (people == null) {
      return new Directory(List.of(), List.of(), false);
    }
    List<Audience.Team> teams = new ArrayList<>(Audiences.load(people).teams().values());
    List<AudienceRepository.UserRef> users = people.activeUsers(MAX_DIRECTORY_USERS + 1);
    boolean truncated = users.size() > MAX_DIRECTORY_USERS;
    return new Directory(
        teams, truncated ? users.subList(0, MAX_DIRECTORY_USERS) : users, truncated);
  }

  // --- preview --------------------------------------------------------------------------------

  /**
   * One severity of a preview.
   *
   * @param severity {@code warn} or {@code critical}, or null for a label set without one
   * @param labels the evaluated labels
   * @param matched the matched policies in order
   * @param targets the channels with their source (rule or policy)
   * @param inhibitionRules the enabled inhibition rules that have these labels as a target
   * @param inhibitedBy the active alert that would hold the notification now, if any
   * @param recipients every target with its first source (C-284 (5): rule and policy channels,
   *     teams' channels and members, policy users, subscriptions), at most {@value
   *     #MAX_PREVIEW_USERS} users
   * @param teams the teams that receive the notification, each once, with the policy that named it
   *     (null: it owns the application)
   * @param usersOmitted the users left out of {@code recipients}
   * @param teamNames the names of the teams of {@code recipients} and {@code teams}
   * @param userNames the names of the users of {@code recipients}
   */
  public record PreviewResult(
      String severity,
      Map<String, String> labels,
      List<NotificationPolicy> matched,
      List<RoutingConfig.Target> targets,
      List<InhibitionRule> inhibitionRules,
      Optional<AlertEngine.InhibitionView> inhibitedBy,
      List<RoutingConfig.Recipient> recipients,
      List<PreviewTeam> teams,
      int usersOmitted,
      Map<UUID, String> teamNames,
      Map<UUID, String> userNames) {}

  /**
   * A team of a preview.
   *
   * @param team the team with its settings
   * @param policyId the policy that named it, or null: it owns the application
   */
  public record PreviewTeam(Audience.Team team, UUID policyId) {}

  /**
   * The routing of a rule (need not be saved) or a label set ({@code POST /alerts/routing/preview},
   * C-274 (4)): for a rule one result per severity of its condition, with its built-in labels
   * (without {@code instance}, {@code service} and {@code host}, which depend on the unit) and its
   * own labels; {@code labels} add to or replace those. Nothing is stored or sent.
   */
  public List<PreviewResult> preview(JsonNode body) {
    if (body == null || !body.isObject()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail("body", "required");
    }
    for (String f : body.propertyNames()) {
      if (!Set.of("rule", "labels").contains(f)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "The preview request is invalid")
            .detail(f, "unknown_field");
      }
    }
    JsonNode ruleNode = body.get("rule");
    JsonNode labelNode = body.get("labels");
    boolean hasRule = ruleNode != null && !ruleNode.isNull();
    if (!hasRule && (labelNode == null || labelNode.isNull())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "A rule or a label set is required")
          .detail("rule", "required");
    }
    Map<String, String> extra = RoutingCodec.parseLabelSet(labelNode, "labels");
    RoutingConfig config = RoutingConfigs.load(repository);
    Audience audience = people == null ? Audience.EMPTY : Audiences.load(people);
    List<PreviewResult> out = new ArrayList<>();
    if (!hasRule) {
      out.add(
          result(
              config,
              audience,
              null,
              extra.get("severity"),
              AlertLabels.of(extra, extra),
              List.of()));
      return out;
    }
    RuleSpec spec = RuleCodec.parse(ruleNode);
    Map<String, String> builtin = new HashMap<>();
    Integer appId = spec.target().appId();
    AppInfo app = appId == null ? null : apps.app(appId).orElse(null);
    if (app != null) {
      builtin.put("app", app.name());
      builtin.put("app_group", app.appGroup());
    }
    builtin.put(
        "env", spec.target().env() != null ? spec.target().env() : app == null ? null : app.env());
    builtin.put("rule", spec.name());
    builtin.put("metric", spec.metric());
    builtin.put(
        "target_type",
        spec.evaluationUnit() == RuleSpec.EvaluationUnit.INSTANCE
            ? RuleSpec.TargetType.INSTANCE.wire()
            : spec.target().type().wire());
    Map<String, String> own = new TreeMap<>(spec.labels());
    for (Map.Entry<String, String> e : extra.entrySet()) {
      if (AlertLabels.RESERVED.contains(e.getKey())) {
        builtin.put(e.getKey(), e.getValue());
      } else {
        own.put(e.getKey(), e.getValue());
      }
    }
    List<String> severities = new ArrayList<>();
    if (spec.condition().warn() != null) {
      severities.add("warn");
    }
    if (spec.condition().critical() != null) {
      severities.add("critical");
    }
    for (String sev : severities) {
      Map<String, String> b = new HashMap<>(builtin);
      b.putIfAbsent("severity", sev);
      List<UUID> channels =
          sev.equals("critical") ? spec.channels().critical() : spec.channels().warn();
      out.add(result(config, audience, app, sev, AlertLabels.of(b, own), channels));
    }
    return out;
  }

  private PreviewResult result(
      RoutingConfig config,
      Audience audience,
      AppInfo app,
      String severity,
      Map<String, String> labels,
      List<UUID> channels) {
    RoutingConfig.Route route = config.route(labels, channels);
    AlertNotification.Severity sev =
        "critical".equals(severity)
            ? AlertNotification.Severity.CRITICAL
            : AlertNotification.Severity.WARN;
    RoutingConfig.PeopleRoute people =
        config.route(
            labels,
            channels,
            audience,
            app == null ? null : app.appId(),
            app == null ? null : app.appGroup(),
            sev,
            AlertNotification.Kind.FIRING);
    List<RoutingConfig.Recipient> recipients = new ArrayList<>();
    int users = 0;
    int omitted = 0;
    Set<UUID> teamIds = new LinkedHashSet<>();
    Set<UUID> userIds = new LinkedHashSet<>();
    for (RoutingConfig.Recipient r : people.recipients()) {
      if (r.user()) {
        if (users >= MAX_PREVIEW_USERS) {
          omitted++;
          continue;
        }
        users++;
        userIds.add(r.id());
      }
      if (r.teamId() != null) {
        teamIds.add(r.teamId());
      }
      recipients.add(r);
    }
    List<PreviewTeam> teams = previewTeams(audience, people, app, sev);
    teams.forEach(t -> teamIds.add(t.team().id()));
    Map<UUID, String> teamNames = new HashMap<>();
    for (UUID id : teamIds) {
      Audience.Team t = audience.team(id);
      if (t != null) {
        teamNames.put(id, t.name());
      }
    }
    Map<UUID, String> userNames = this.people == null ? Map.of() : this.people.userNames(userIds);
    List<InhibitionRule> targeting = config.inhibitionsTargeting(labels);
    Optional<AlertEngine.InhibitionView> by = Optional.empty();
    if (!targeting.isEmpty()) {
      try {
        by = engine.inhibitionPreview(labels);
      } catch (IllegalStateException e) {
        LOG.debug("The alert engine did not answer the preview: {}", e.getMessage());
      }
    }
    return new PreviewResult(
        severity,
        labels,
        route.matched(),
        route.targets(),
        targeting,
        by,
        recipients,
        teams,
        omitted,
        teamNames,
        userNames);
  }

  /**
   * The teams that receive a previewed FIRING notification: those named by its matched policies,
   * then those owning the application, each once, when its settings take the severity.
   */
  private static List<PreviewTeam> previewTeams(
      Audience audience,
      RoutingConfig.PeopleRoute route,
      AppInfo app,
      AlertNotification.Severity sev) {
    List<PreviewTeam> out = new ArrayList<>();
    Set<UUID> seen = new LinkedHashSet<>();
    for (NotificationPolicy p : route.matched()) {
      for (UUID id : p.teams()) {
        Audience.Team t = audience.team(id);
        if (t != null && t.receives(sev, AlertNotification.Kind.FIRING) && seen.add(id)) {
          out.add(new PreviewTeam(t, p.id()));
        }
      }
    }
    if (app != null) {
      for (Audience.Team t : audience.owners(app.appId(), app.appGroup())) {
        if (t.receives(sev, AlertNotification.Kind.FIRING) && seen.add(t.id())) {
          out.add(new PreviewTeam(t, null));
        }
      }
    }
    return out;
  }

  // --- helpers --------------------------------------------------------------------------------

  /** Checks that the channels, teams and users of a policy exist ({@code 400 invalid_request}). */
  private void checkTargets(RoutingCodec.PolicySpec spec) {
    ApiException e = null;
    if (!spec.channels().isEmpty()
        && repository.liveChannels(spec.channels()).size() != spec.channels().size()) {
      e = invalid(e).detail("channels", "channel_not_found");
    }
    if (!spec.teams().isEmpty()
        && repository.liveTeams(spec.teams()).size() != spec.teams().size()) {
      e = invalid(e).detail("teams", "team_not_found");
    }
    if (!spec.users().isEmpty()
        && repository.liveUsers(spec.users()).size() != spec.users().size()) {
      e = invalid(e).detail("users", "user_not_found");
    }
    for (int i = 0; i < spec.escalation().size(); i++) {
      EscalationStep step = spec.escalation().get(i);
      String at = "escalation[" + i + "]";
      if (!step.channels().isEmpty()
          && repository.liveChannels(step.channels()).size() != step.channels().size()) {
        e = invalid(e).detail(at + ".channels", "channel_not_found");
      }
      if (!step.teams().isEmpty()
          && repository.liveTeams(step.teams()).size() != step.teams().size()) {
        e = invalid(e).detail(at + ".teams", "team_not_found");
      }
      if (!step.users().isEmpty()
          && repository.liveUsers(step.users()).size() != step.users().size()) {
        e = invalid(e).detail(at + ".users", "user_not_found");
      }
    }
    if (e != null) {
      throw e;
    }
  }

  private static ApiException invalid(ApiException e) {
    return e != null
        ? e
        : new ApiException(ErrorCode.INVALID_REQUEST, "The notification policy is invalid");
  }

  private void reload() {
    try {
      engine.reloadRouting();
    } catch (IllegalStateException e) {
      // Not running (stopping): the next start loads the routing.
      LOG.debug("The alert routing was not reloaded: {}", e.getMessage());
    }
  }

  private static Optional<PolicyView> view(PolicyRow row) {
    NotificationPolicy p = RoutingConfigs.policy(row);
    return p == null
        ? Optional.empty()
        : Optional.of(
            new PolicyView(
                p, row.version(), row.createdAt(), row.updatedAt(), row.updatedByName()));
  }

  private static Optional<InhibitionView> view(InhibitionRow row) {
    InhibitionRule r = RoutingConfigs.inhibition(row);
    return r == null
        ? Optional.empty()
        : Optional.of(
            new InhibitionView(
                r, row.version(), row.createdAt(), row.updatedAt(), row.updatedByName()));
  }
}
