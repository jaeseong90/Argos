/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.audience;

import io.argos.server.alert.channel.PersonalMail;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.Contact;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository.SubscriptionRow;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Personal alert subscriptions, "My notifications" (ADR-0010 C-284 (6); 14 §4.14 {@code GET|PUT
 * /account/notifications}, every signed-in user for itself): at most {@value #MAX_SUBSCRIPTIONS}
 * entries of an application, an application group or "my teams' services", each with a minimum
 * severity and resolved notices. Only applications the user may see can be subscribed (an
 * application it may not see answers 400 {@code not_found}, as one that does not exist; an entry
 * the user already had may stay after its access went, it sends nothing); the send checks access
 * again. Every change records {@code USER_SUBSCRIPTIONS_CHANGED} with before and after (never an
 * address) and reloads the engine's routing.
 */
@Service
public class SubscriptionService {

  /** Subscriptions of a user at most. */
  public static final int MAX_SUBSCRIPTIONS = 50;

  private static final Logger LOG = LoggerFactory.getLogger(SubscriptionService.class);

  private final AudienceRepository people;
  private final AppAccessPolicy access;
  private final AlertEngine engine;
  private final PersonalMail mail;
  private final AuditService audit;
  private final Clock clock;

  public SubscriptionService(
      AudienceRepository people,
      AppAccessPolicy access,
      AlertEngine engine,
      PersonalMail mail,
      AuditService audit,
      Clock clock) {
    this.people = people;
    this.access = access;
    this.engine = engine;
    this.mail = mail;
    this.audit = audit;
    this.clock = clock;
  }

  /**
   * One subscription as the API returns it.
   *
   * @param kind {@code app}, {@code group} or {@code my_teams}
   * @param appId the application of {@code app}
   * @param appGroup the group of {@code group}
   * @param minSeverity {@code warn} or {@code critical}
   * @param includeResolved whether RESOLVED notices are sent
   * @param accessible whether the user may see the application (for a group: one of its
   *     applications) now; an inaccessible entry sends nothing
   */
  public record Entry(
      String kind,
      Integer appId,
      String appGroup,
      String minSeverity,
      boolean includeResolved,
      boolean accessible) {}

  /**
   * "My notifications".
   *
   * @param subscriptions the subscriptions in order
   * @param smtpConfigured whether the server can send mail
   * @param hasEmail whether the user has an address
   * @param teamIds the user's teams (for "my teams' services")
   */
  public record View(
      List<Entry> subscriptions, boolean smtpConfigured, boolean hasEmail, List<UUID> teamIds) {}

  /**
   * One requested subscription.
   *
   * @param kind {@code app}, {@code group} or {@code my_teams}
   * @param appId the application of {@code app}
   * @param appGroup the group of {@code group}
   * @param minSeverity {@code warn} (default) or {@code critical}
   * @param includeResolved resolved notices (default on)
   */
  public record Command(
      String kind, Integer appId, String appGroup, String minSeverity, Boolean includeResolved) {}

  /** The caller's subscriptions. */
  public View get(ArgosPrincipal principal) {
    UUID user = user(principal);
    return view(user, people.subscriptions(user));
  }

  /** Replaces the caller's subscriptions; 400 for an invalid entry. */
  public View replace(ArgosPrincipal principal, List<Command> commands, Actor actor) {
    UUID user = user(principal);
    List<Command> list = commands == null ? List.of() : commands;
    ApiException errors = null;
    if (list.size() > MAX_SUBSCRIPTIONS) {
      throw new ApiException(
              ErrorCode.LIMIT_EXCEEDED, "At most " + MAX_SUBSCRIPTIONS + " alert subscriptions")
          .detail("subscriptions", "max_" + MAX_SUBSCRIPTIONS);
    }
    boolean seesAll = seesAll(user);
    List<SubscriptionRow> before = people.subscriptions(user);
    // An entry the user already had may stay although its application is no longer visible (it
    // sends nothing); only new targets must be visible.
    Set<String> kept = new HashSet<>();
    before.forEach(r -> kept.add(key(r.kind(), r.appId(), r.appGroup())));
    List<SubscriptionRow> rows = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < list.size(); i++) {
      Command c = list.get(i);
      String at = "subscriptions[" + i + "]";
      if (c == null || c.kind() == null) {
        errors = invalid(errors).detail(at + ".kind", "required");
        continue;
      }
      String severity = c.minSeverity() == null ? "warn" : c.minSeverity();
      if (!"warn".equals(severity) && !"critical".equals(severity)) {
        errors = invalid(errors).detail(at + ".min_severity", "invalid");
        continue;
      }
      boolean resolved = c.includeResolved() == null || c.includeResolved();
      String key;
      SubscriptionRow row;
      switch (c.kind()) {
        case "app" -> {
          if (c.appId() == null || c.appGroup() != null) {
            errors = invalid(errors).detail(at + ".app_id", "required");
            continue;
          }
          if (!kept.contains(key("app", c.appId(), null))
              && (!people.appExists(c.appId()) || !access.canUserSeeApp(user, c.appId()))) {
            errors = invalid(errors).detail(at + ".app_id", "not_found");
            continue;
          }
          key = key("app", c.appId(), null);
          row =
              new SubscriptionRow(
                  UUID.randomUUID(), user, "app", c.appId(), null, severity, resolved);
        }
        case "group" -> {
          String g = c.appGroup() == null ? null : c.appGroup().strip();
          if (g == null || g.isEmpty() || g.length() > 64 || c.appId() != null) {
            errors = invalid(errors).detail(at + ".app_group", g == null ? "required" : "invalid");
            continue;
          }
          if (!seesAll && !kept.contains(key("group", null, g)) && !groupVisible(user, g)) {
            errors = invalid(errors).detail(at + ".app_group", "not_found");
            continue;
          }
          key = key("group", null, g);
          row = new SubscriptionRow(UUID.randomUUID(), user, "group", null, g, severity, resolved);
        }
        case "my_teams" -> {
          if (c.appId() != null || c.appGroup() != null) {
            errors = invalid(errors).detail(at + ".kind", "invalid");
            continue;
          }
          key = "my_teams";
          row =
              new SubscriptionRow(
                  UUID.randomUUID(), user, "my_teams", null, null, severity, resolved);
        }
        default -> {
          errors = invalid(errors).detail(at + ".kind", "invalid");
          continue;
        }
      }
      if (!seen.add(key)) {
        errors = invalid(errors).detail(at, "duplicate");
        continue;
      }
      rows.add(row);
    }
    if (errors != null) {
      throw errors;
    }
    people.replaceSubscriptions(user, rows, clock.instant());
    List<SubscriptionRow> after = people.subscriptions(user);
    List<Map<String, Object>> b = auditList(before);
    List<Map<String, Object>> a = auditList(after);
    if (!b.equals(a)) {
      audit.record(
          AuditEvent.USER_SUBSCRIPTIONS_CHANGED,
          actor,
          Target.user(user, principal.username()),
          AuditResult.success(),
          Map.of("subscriptions", b),
          Map.of("subscriptions", a));
    }
    reload();
    return view(user, after);
  }

  /**
   * Deletes the subscriptions of a deleted user (C-284 (7): user deletion removes them); no audit
   * event of its own ({@code USER_DELETED} records the deletion).
   */
  public void userDeleted(UUID userId) {
    if (userId != null && people.deleteSubscriptions(userId) > 0) {
      reload();
    }
  }

  private View view(UUID user, List<SubscriptionRow> rows) {
    boolean seesAll = seesAll(user);
    List<Entry> entries = new ArrayList<>(rows.size());
    for (SubscriptionRow r : rows) {
      boolean accessible =
          switch (r.kind()) {
            case "app" -> r.appId() != null && access.canUserSeeApp(user, r.appId());
            case "group" -> seesAll || groupVisible(user, r.appGroup());
            default -> true;
          };
      entries.add(
          new Entry(
              r.kind(), r.appId(), r.appGroup(), r.minSeverity(), r.includeResolved(), accessible));
    }
    Contact c = people.contacts(List.of(user)).get(user);
    return new View(
        entries, mail.smtpConfigured(), c != null && c.hasEmail(), people.teamsOf(user));
  }

  /** The target key of a subscription (one subscription per target). */
  private static String key(String kind, Integer appId, String appGroup) {
    return switch (kind) {
      case "app" -> "app:" + appId;
      case "group" -> "group:" + appGroup;
      default -> kind;
    };
  }

  private boolean seesAll(UUID user) {
    Contact c = people.contacts(List.of(user)).get(user);
    return c != null && c.active() && c.seesAll();
  }

  /** Whether the user may see one application of the group now. */
  private boolean groupVisible(UUID user, String group) {
    if (group == null) {
      return false;
    }
    for (Integer app : people.appsOfGroup(group)) {
      if (access.canUserSeeApp(user, app)) {
        return true;
      }
    }
    return false;
  }

  private void reload() {
    try {
      engine.reloadAudience();
    } catch (IllegalStateException e) {
      LOG.debug("The alert audience was not reloaded: {}", e.getMessage());
    }
  }

  /** The audited form of subscriptions (ids, names of groups and flags only). */
  private static List<Map<String, Object>> auditList(List<SubscriptionRow> rows) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (SubscriptionRow r : rows) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("kind", r.kind());
      if (r.appId() != null) {
        m.put("app_id", r.appId());
      }
      if (r.appGroup() != null) {
        m.put("app_group", r.appGroup());
      }
      m.put("min_severity", r.minSeverity());
      m.put("include_resolved", r.includeResolved());
      out.add(m);
    }
    return out;
  }

  private static UUID user(ArgosPrincipal principal) {
    if (principal == null) {
      throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
    return principal.userId();
  }

  private static ApiException invalid(ApiException e) {
    return e != null
        ? e
        : new ApiException(ErrorCode.INVALID_REQUEST, "The alert subscriptions are invalid");
  }
}
