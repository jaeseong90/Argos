/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import io.argos.server.alert.AlertRuleService;
import io.argos.server.alert.AlertRuleService.RuleView;
import io.argos.server.alert.metric.AlertMetric;
import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.TargetType;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.VisibleApps;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.slo.SloRequests.Draft;
import io.argos.server.storage.postgres.slo.SloRepository;
import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import io.argos.server.storage.postgres.slo.SloRepository.SloValues;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.node.ObjectNode;

/**
 * Service level objectives (ADR-0010 C-285 (9), 12 §5.10, 14 §4.21): the list with the team filter,
 * one SLO with its linked alert rules, the window charts, create, change, delete and the two
 * burn-rate alert rules.
 *
 * <ul>
 *   <li><b>Access</b> (16 §7.11, C-276): an SLO belongs to its application; an application the user
 *       may not see answers 404 {@code not_found} for every SLO of it, lists leave them out.
 *       Viewers read; operators create, change and delete (the role is the controller's).
 *   <li><b>Limits</b>: at most {@value #MAX_SLOS} SLOs and {@value #MAX_PER_APP} per application
 *       ({@code 400 limit_exceeded}, detail {@code slos: too_many} or {@code too_many_for_app}),
 *       checked under a PostgreSQL advisory lock; names unique per application ignoring case
 *       ({@code 409 already_exists}).
 *   <li><b>Audit</b> (16 §11.1): {@code SLO_CREATED}, {@code SLO_CHANGED} (changed fields, before
 *       and after), {@code SLO_DELETED}; the alert rules made or deleted here write {@code
 *       RULE_CREATED} and {@code RULE_DELETED} as the rules API does.
 *   <li><b>Alert rules</b>: the fast (14.4 over 1 h and 5 min, critical) and slow (6 over 6 h and
 *       30 min, warn) burn-rate rules are made through {@link AlertRuleService} (validation,
 *       history, engine reload); a rule whose threshold exceeds the SLO's maximum burn rate 1 / (1
 *       − target) is skipped. Deleting an SLO deletes its alert rules (soft, as the rules API).
 * </ul>
 */
public class SloService {

  /** SLOs at most. */
  public static final int MAX_SLOS = 500;

  /** SLOs per application at most. */
  public static final int MAX_PER_APP = 50;

  /** The threshold of the fast burn-rate rule (1 h and 5 min, critical). */
  public static final double FAST_BURN = 14.4;

  /** The threshold of the slow burn-rate rule (6 h and 30 min, warn). */
  public static final double SLOW_BURN = 6.0;

  /** Hourly points of the charts at most (30 days and the current hour). */
  public static final int MAX_SERIES_POINTS = 30 * 24 + 1;

  private final SloRepository repository;
  private final SloEvaluator evaluator;
  private final AppAccessPolicy access;
  private final TeamDirectory teams;
  private final DictionaryNames names;
  private final AlertRuleService rules;
  private final AuditService audit;
  private final QueryExecutor executor;
  private final Clock clock;

  public SloService(
      SloRepository repository,
      SloEvaluator evaluator,
      AppAccessPolicy access,
      TeamDirectory teams,
      DictionaryNames names,
      AlertRuleService rules,
      AuditService audit,
      QueryExecutor executor,
      Clock clock) {
    this.repository = repository;
    this.evaluator = evaluator;
    this.access = access;
    this.teams = teams;
    this.names = names;
    this.rules = rules;
    this.audit = audit;
    this.executor = executor;
    this.clock = clock;
  }

  /**
   * An SLO as the API shows it.
   *
   * @param row the stored SLO with its application and team names
   * @param serviceName the service's name (collected text), or null for an application SLO
   * @param status the computed status, or null when it could not be computed
   */
  public record View(SloRow row, @Nullable String serviceName, @Nullable SloStatus status) {

    /** The status, {@code no_data} without one. */
    public SloMath.State state() {
      return status == null ? SloMath.State.NO_DATA : status.state();
    }
  }

  /**
   * One SLO with what its detail screen shows.
   *
   * @param view the SLO
   * @param rules its alert rules (target type {@code slo} naming it), newest first
   * @param maxBurnRate the largest burn rate, 1 / (1 − target)
   * @param apdexTMs the Apdex T now in force for a latency SLO (the service's override or the
   *     application's T; for an application SLO the application's), else null
   */
  public record Detail(
      View view, List<RuleView> rules, double maxBurnRate, @Nullable Integer apdexTMs) {}

  /** A list of SLOs and whether it was cut at the limit. */
  public record Listing(List<View> rows, boolean truncated) {}

  /**
   * One hour of the charts.
   *
   * @param ts the start of the hour
   * @param total requests
   * @param bad bad requests
   * @param sli the SLI of the hour, null without a request
   * @param budgetRemaining the budget left after this hour, cumulated from the window start over
   *     the bad requests the whole window allows; null without a request in the window
   */
  public record Point(
      Instant ts, long total, long bad, @Nullable Double sli, @Nullable Double budgetRemaining) {}

  /**
   * The window charts of an SLO.
   *
   * @param from the window start
   * @param to the window end
   * @param points one point per hour, oldest first
   */
  public record Series(Instant from, Instant to, List<Point> points) {}

  /**
   * One burn-rate rule made by {@link #createAlertRules}.
   *
   * @param kind {@code fast} or {@code slow}
   * @param rule the rule
   */
  public record CreatedRule(String kind, RuleView rule) {}

  /**
   * A burn-rate rule not made.
   *
   * @param kind {@code fast} or {@code slow}
   * @param reason {@code exists} (the SLO has a burn-rate rule of that window) or {@code
   *     threshold_above_max_burn_rate} (the target is too low for the threshold)
   */
  public record SkippedRule(String kind, String reason) {}

  /** What {@link #createAlertRules} did. */
  public record RuleCreation(List<CreatedRule> created, List<SkippedRule> skipped) {}

  // --- reads ------------------------------------------------------------------------------------

  /**
   * The SLOs the user may see, worst status first.
   *
   * @param appId only this application's (404 when hidden), or null
   * @param team the team filter ({@code <id>} or {@code mine}): SLOs owned by the team(s) or of
   *     their services; null or blank for none
   * @param state only this status, or null
   */
  public Listing list(
      ArgosPrincipal principal,
      @Nullable Integer appId,
      @Nullable String team,
      SloMath.@Nullable State state) {
    if (appId != null) {
      access.check(principal, appId);
    }
    VisibleApps visible = access.visibility(principal);
    VisibleApps teamApps = null;
    Set<UUID> teamIds = Set.of();
    if (team != null && !team.isBlank()) {
      teamApps = teams.visibility(principal, team);
      UUID id = TeamDirectory.parse(team);
      teamIds = id == null ? Set.copyOf(teams.teamsOf(principal.userId())) : Set.of(id);
    }
    List<SloRow> rows = new ArrayList<>();
    for (SloRow r : repository.list(appId, MAX_SLOS + 1)) {
      if (!visible.contains(r.appId())) {
        continue;
      }
      if (teamApps != null
          && !(r.teamId() != null && teamIds.contains(r.teamId()))
          && !teamApps.contains(r.appId())) {
        continue;
      }
      rows.add(r);
    }
    boolean truncated = rows.size() > MAX_SLOS;
    if (truncated) {
      rows = rows.subList(0, MAX_SLOS);
    }
    List<View> views = views(rows);
    if (state != null) {
      views = views.stream().filter(v -> v.state() == state).toList();
    }
    List<View> sorted = new ArrayList<>(views);
    sorted.sort(
        Comparator.comparingInt((View v) -> severity(v.state()))
            .thenComparing(v -> v.row().appName())
            .thenComparing(v -> v.row().name(), String.CASE_INSENSITIVE_ORDER));
    return new Listing(sorted, truncated);
  }

  /** One SLO with its rules (404 when it does not exist or its application is hidden). */
  public Detail get(ArgosPrincipal principal, long id) {
    SloRow row = visibleRow(principal, id);
    View view = views(List.of(row)).get(0);
    Integer apdexT =
        row.latencyThreshold() == null
            ? null
            : repository.apdexT(row.appId(), row.serviceId()).orElse(null);
    return new Detail(view, linkedRules(row), SloMath.maxBurnRate(row.targetPercent()), apdexT);
  }

  /** The hourly charts of the SLO window. */
  public Series series(ArgosPrincipal principal, long id) {
    SloRow row = visibleRow(principal, id);
    Slo slo = Slo.of(row);
    Instant now = clock.instant();
    Instant from = SloMath.windowStart(now, row.windowDays());
    Instant hourNow = SloMath.currentHour(now);
    Instant to = SloMath.windowEnd(now);
    QueryParams p =
        QueryParams.create()
            .uint32("app", row.appId())
            .dateTime("from", from)
            .dateTime("hour_now", hourNow)
            .dateTime("to", to);
    String template = "slos/series_app";
    if (row.serviceId() != null) {
      p.uint64("service", row.serviceId());
      template = "slos/series_service";
    }
    Map<Instant, SloCounts> byHour = new HashMap<>();
    for (QueryRow r :
        executor.query(
            template,
            p,
            QueryOptions.defaults().withTimeoutSeconds(SloEvaluator.TIMEOUT_SECONDS))) {
      byHour.put(
          r.getInstant("b"),
          new SloCounts(r.getLong("c"), r.getLong("e"), r.getLong("s"), r.getLong("t")));
    }
    long windowTotal = 0;
    for (SloCounts c : byHour.values()) {
      windowTotal += c.total();
    }
    double allowed = SloMath.allowedBad(windowTotal, row.targetPercent());
    List<Point> points = new ArrayList<>();
    long cumulativeBad = 0;
    for (Instant h = from;
        !h.isAfter(hourNow) && points.size() < MAX_SERIES_POINTS;
        h = h.plus(Duration.ofHours(1))) {
      SloCounts c = byHour.getOrDefault(h, SloCounts.ZERO);
      long bad = slo.bad(c);
      cumulativeBad += bad;
      Double remaining = windowTotal <= 0 ? null : 1.0 - cumulativeBad / allowed;
      points.add(new Point(h, c.total(), bad, SloMath.sli(slo.good(c), c.total()), remaining));
    }
    return new Series(from, to, points);
  }

  // --- writes -----------------------------------------------------------------------------------

  /** Creates an SLO (operator; the application must be visible). */
  public View create(ArgosPrincipal principal, Draft d, HttpServletRequest request) {
    access.check(principal, d.appId());
    String env = checkReferences(d);
    SloValues values = values(d, env);
    long id;
    try {
      id =
          repository.inTransaction(
              () -> {
                repository.lockCreation();
                if (repository.count() >= MAX_SLOS) {
                  throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 500 SLOs")
                      .detail("slos", "too_many");
                }
                if (repository.countForApp(d.appId()) >= MAX_PER_APP) {
                  throw new ApiException(
                          ErrorCode.LIMIT_EXCEEDED, "At most 50 SLOs per application")
                      .detail("slos", "too_many_for_app");
                }
                if (repository.nameTaken(d.appId(), d.name(), null)) {
                  throw nameTaken();
                }
                return repository.insert(values, principal.userId());
              });
    } catch (DuplicateKeyException e) {
      throw nameTaken();
    }
    SloRow row = repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    audit.record(
        AuditEvent.SLO_CREATED,
        Actor.user(principal, request),
        target(row),
        AuditResult.success(),
        null,
        auditFields(row));
    return new View(row, serviceName(row), evaluator.refresh(row));
  }

  /** Replaces an SLO (operator); the application cannot change. */
  public View update(ArgosPrincipal principal, long id, Draft d, HttpServletRequest request) {
    SloRow old = visibleRow(principal, id);
    if (d.appId() != old.appId()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The application of an SLO cannot change")
          .detail("app_id", "immutable");
    }
    String env = checkReferences(d);
    double max = SloMath.maxBurnRate(d.targetPercent());
    for (RuleView r : linkedRules(old)) {
      if (AlertMetric.SLO_BURN_RATE.wire().equals(r.spec().metric())
          && aboveMax(r.spec().condition(), max)) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST,
                "A burn-rate alert rule of the SLO has a threshold above the new maximum burn rate")
            .detail("target_percent", "rule_threshold_above_max_burn_rate");
      }
    }
    SloValues values = values(d, env);
    try {
      repository.inTransaction(
          () -> {
            if (repository.findForUpdate(id).isEmpty()) {
              throw new ApiException(ErrorCode.NOT_FOUND);
            }
            if (repository.nameTaken(d.appId(), d.name(), id)) {
              throw nameTaken();
            }
            repository.update(id, values, principal.userId());
            return null;
          });
    } catch (DuplicateKeyException e) {
      throw nameTaken();
    }
    SloRow now = repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    Map<String, Object> before = auditFields(old);
    Map<String, Object> after = auditFields(now);
    Map<String, Object> was = new LinkedHashMap<>();
    Map<String, Object> is = new LinkedHashMap<>();
    for (String key : after.keySet()) {
      if (!Objects.equals(before.get(key), after.get(key))) {
        was.put(key, before.get(key));
        is.put(key, after.get(key));
      }
    }
    if (!is.isEmpty()) {
      audit.record(
          AuditEvent.SLO_CHANGED,
          Actor.user(principal, request),
          target(now),
          AuditResult.success(),
          was,
          is);
    }
    return new View(now, serviceName(now), evaluator.refresh(now));
  }

  /** Deletes an SLO and its alert rules (operator). */
  public void delete(ArgosPrincipal principal, long id, HttpServletRequest request) {
    SloRow row = visibleRow(principal, id);
    Actor actor = Actor.user(principal, request);
    List<String> deletedRules = new ArrayList<>();
    for (RuleView r : linkedRules(row)) {
      try {
        rules.delete(r.id(), principal.userId());
      } catch (ApiException e) {
        if (e.errorCode() == ErrorCode.NOT_FOUND) {
          continue;
        }
        throw e;
      }
      deletedRules.add(r.id().toString());
      audit.record(
          AuditEvent.RULE_DELETED,
          actor,
          new Target("rule", r.id().toString(), r.spec().name()),
          AuditResult.success("slo_deleted"));
    }
    if (!repository.delete(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    evaluator.forget(id);
    Map<String, Object> before = auditFields(row);
    before.put("deleted_rule_ids", deletedRules);
    audit.record(AuditEvent.SLO_DELETED, actor, target(row), AuditResult.success(), before, null);
  }

  /**
   * Creates the fast and the slow burn-rate alert rules of an SLO (operator): a rule of a window
   * the SLO has already, or whose threshold exceeds the maximum burn rate, is skipped.
   */
  public RuleCreation createAlertRules(
      ArgosPrincipal principal, long id, HttpServletRequest request) {
    SloRow row = visibleRow(principal, id);
    List<RuleView> existing = linkedRules(row);
    double max = SloMath.maxBurnRate(row.targetPercent());
    List<CreatedRule> created = new ArrayList<>();
    List<SkippedRule> skipped = new ArrayList<>();
    Actor actor = Actor.user(principal, request);
    for (String kind : List.of("fast", "slow")) {
      boolean fast = kind.equals("fast");
      Duration window = fast ? BurnWindow.H1.length() : BurnWindow.H6.length();
      double threshold = fast ? FAST_BURN : SLOW_BURN;
      boolean exists =
          existing.stream()
              .anyMatch(
                  r ->
                      AlertMetric.SLO_BURN_RATE.wire().equals(r.spec().metric())
                          && r.spec().window().equals(window));
      if (exists) {
        skipped.add(new SkippedRule(kind, "exists"));
        continue;
      }
      if (threshold > max) {
        skipped.add(new SkippedRule(kind, "threshold_above_max_burn_rate"));
        continue;
      }
      ObjectNode json = RuleCodec.toJson(burnRateRule(row, fast));
      RuleView rule = rules.create(json, principal.userId());
      Map<String, Object> after = new LinkedHashMap<>();
      after.put("version", rule.version());
      after.put("metric", rule.spec().metric());
      after.put("app_id", row.appId());
      after.put("slo_id", Long.toString(row.id()));
      audit.record(
          AuditEvent.RULE_CREATED,
          actor,
          new Target("rule", rule.id().toString(), rule.spec().name()),
          AuditResult.success("slo"),
          null,
          after);
      created.add(new CreatedRule(kind, rule));
    }
    return new RuleCreation(created, skipped);
  }

  /** The burn-rate rule of an SLO: fast 14.4 over 1 h (critical), slow 6 over 6 h (warn). */
  static RuleSpec burnRateRule(SloRow row, boolean fast) {
    String suffix = fast ? " - fast burn" : " - slow burn";
    String name = row.name();
    if (name.length() + suffix.length() > RuleCodec.MAX_NAME_CHARS) {
      name = name.substring(0, RuleCodec.MAX_NAME_CHARS - suffix.length());
    }
    return new RuleSpec(
        name + suffix,
        true,
        null,
        null,
        new RuleSpec.Target(
            row.appId(), row.env(), TargetType.SLO, List.of(Long.toString(row.id()))),
        RuleSpec.Kind.HTTP,
        AlertMetric.SLO_BURN_RATE.wire(),
        fast ? BurnWindow.H1.length() : BurnWindow.H6.length(),
        Duration.ZERO,
        RuleSpec.EvaluationUnit.APP,
        fast
            ? new RuleSpec.Condition(RuleSpec.Operator.GT, null, FAST_BURN)
            : new RuleSpec.Condition(RuleSpec.Operator.GT, SLOW_BURN, null),
        null,
        RuleCodec.DEFAULT_MIN_SAMPLES,
        RuleSpec.NoData.IGNORE,
        RuleCodec.DEFAULT_WARMUP,
        List.of(),
        List.of(),
        RuleSpec.Channels.NONE,
        RuleCodec.DEFAULT_RENOTIFY,
        null,
        null,
        Map.of());
  }

  // --- helpers ----------------------------------------------------------------------------------

  /** The SLO when it exists and its application is visible, else 404. */
  private SloRow visibleRow(ArgosPrincipal principal, long id) {
    SloRow row = repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    access.check(principal, row.appId());
    return row;
  }

  /** The alert rules whose target is this SLO. */
  List<RuleView> linkedRules(SloRow row) {
    String id = Long.toString(row.id());
    return rules.list(row.appId(), null, null).stream()
        .filter(
            r -> r.spec().target().type() == TargetType.SLO && r.spec().target().ids().contains(id))
        .toList();
  }

  /**
   * Checks the application, environment, service and team of a draft; returns the environment to
   * store.
   */
  private String checkReferences(Draft d) {
    String appEnv =
        repository
            .appEnv(d.appId())
            .orElseThrow(
                () ->
                    new ApiException(ErrorCode.INVALID_REQUEST, "The SLO is invalid")
                        .detail("app_id", "not_found"));
    if (d.env() != null && !d.env().equals(appEnv)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The SLO is invalid")
          .detail("env", "not_the_app_env");
    }
    if (d.serviceId() != null
        && names
            .entries(d.appId(), DictionaryNames.Kind.SERVICE, List.of(d.serviceId()))
            .isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The SLO is invalid")
          .detail("service_id", "not_found");
    }
    if (d.teamId() != null && !repository.teamExists(d.teamId())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The SLO is invalid")
          .detail("team_id", "not_found");
    }
    return d.env();
  }

  private static SloValues values(Draft d, @Nullable String env) {
    return new SloValues(
        d.name(),
        d.description(),
        d.appId(),
        d.serviceId(),
        env,
        d.sliType().wire(),
        d.latencyThreshold() == null ? null : d.latencyThreshold().wire(),
        d.targetPercent(),
        d.windowDays(),
        d.teamId());
  }

  private List<View> views(List<SloRow> rows) {
    Map<Long, SloStatus> statuses = evaluator.statuses(rows);
    Map<Integer, Set<Long>> servicesByApp = new TreeMap<>();
    for (SloRow r : rows) {
      if (r.serviceId() != null) {
        servicesByApp.computeIfAbsent(r.appId(), k -> new TreeSet<>()).add(r.serviceId());
      }
    }
    Map<Integer, Map<Long, String>> serviceNames = new HashMap<>();
    servicesByApp.forEach(
        (app, ids) -> serviceNames.put(app, names.names(app, DictionaryNames.Kind.SERVICE, ids)));
    List<View> out = new ArrayList<>();
    for (SloRow r : rows) {
      String service =
          r.serviceId() == null
              ? null
              : serviceNames.getOrDefault(r.appId(), Map.of()).get(r.serviceId());
      out.add(new View(r, service, statuses.get(r.id())));
    }
    return out;
  }

  private @Nullable String serviceName(SloRow row) {
    return row.serviceId() == null
        ? null
        : names.name(row.appId(), DictionaryNames.Kind.SERVICE, row.serviceId());
  }

  private static boolean aboveMax(RuleSpec.Condition c, double max) {
    return (c.warn() != null && c.warn() > max) || (c.critical() != null && c.critical() > max);
  }

  private static int severity(SloMath.State s) {
    return switch (s) {
      case EXHAUSTED -> 0;
      case AT_RISK -> 1;
      case HEALTHY -> 2;
      case NO_DATA -> 3;
    };
  }

  private static Target target(SloRow row) {
    return new Target("slo", Long.toString(row.id()), row.name());
  }

  /** The audit form of an SLO (operator text and ids; no collected data). */
  private static Map<String, Object> auditFields(SloRow r) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("name", r.name());
    m.put("description", r.description());
    m.put("app_id", r.appId());
    m.put("service_id", r.serviceId() == null ? null : Long.toUnsignedString(r.serviceId()));
    m.put("env", r.env());
    m.put("sli_type", r.sliType());
    m.put("latency_threshold", r.latencyThreshold());
    m.put("target_percent", r.targetPercent().toPlainString());
    m.put("window_days", r.windowDays());
    m.put("team_id", r.teamId() == null ? null : r.teamId().toString());
    return m;
  }

  private static ApiException nameTaken() {
    return new ApiException(ErrorCode.ALREADY_EXISTS, "An SLO of the application has this name")
        .detail("name", "taken");
  }
}
