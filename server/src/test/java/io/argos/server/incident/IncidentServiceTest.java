/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorBody;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditService;
import io.argos.server.auth.AppAccess;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.auth.VisibleApps;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.postgres.incident.IncidentRepository;
import io.argos.server.storage.postgres.incident.IncidentRepository.AlertEventRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.AlertLink;
import io.argos.server.storage.postgres.incident.IncidentRepository.AppRef;
import io.argos.server.storage.postgres.incident.IncidentRepository.ApplyResult;
import io.argos.server.storage.postgres.incident.IncidentRepository.AttachResult;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.NewIncident;
import io.argos.server.storage.postgres.incident.IncidentRepository.NoteResult;
import io.argos.server.storage.postgres.incident.IncidentRepository.TimelineInsert;
import io.argos.server.storage.postgres.incident.IncidentRepository.UserRef;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link IncidentService} on mocked storage (T-SV-095a..f, ADR-0010 C-285 (8)): automatic
 * attachment and declaration from alert transitions with the dedupe onto the newest open incident
 * of the application, declaration defaults and access rules, status transitions with the reopening
 * window and concurrent changes, and the limits.
 */
@Tag("req:SEC-50")
@Tag("req:SEC-80")
class IncidentServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
  private static final int APP = 3;

  private IncidentRepository repo;
  private TeamDirectory teams;
  private AuditService audit;
  private IncidentNotifier notifier;
  private IncidentService service;
  private ArgosPrincipal operator;
  private ArgosPrincipal listed;

  @BeforeEach
  void setUp() {
    repo = mock(IncidentRepository.class);
    teams = mock(TeamDirectory.class);
    audit = mock(AuditService.class);
    notifier = mock(IncidentNotifier.class);
    ArgosProperties properties = mock(ArgosProperties.class);
    service =
        new IncidentService(
            repo,
            mock(IncidentSourceRepository.class),
            new AppAccessPolicy(),
            teams,
            audit,
            notifier,
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            properties);
    operator =
        new ArgosPrincipal(
            UUID.randomUUID(), "op", UUID.randomUUID(), Role.OPERATOR, Set.of(), false);
    listed =
        new ArgosPrincipal(
            UUID.randomUUID(),
            "listed",
            UUID.randomUUID(),
            Role.OPERATOR,
            Set.of(),
            false,
            AppAccess.listed(List.of(APP), List.of()));
    when(repo.apps(any())).thenReturn(Map.of(APP, new AppRef(APP, "shop", "prod", null, false)));
    when(repo.liveChannels(any())).thenReturn(Map.of());
  }

  private static IncidentRow row(UUID id, String status, Instant resolvedAt, List<Integer> apps) {
    return new IncidentRow(
        id,
        5,
        "Checkout down",
        "SEV2",
        status,
        null,
        null,
        null,
        null,
        "manual",
        null,
        NOW.minus(Duration.ofHours(1)),
        null,
        resolvedAt,
        null,
        null,
        null,
        NOW,
        NOW,
        null,
        apps,
        List.of(),
        0,
        0,
        null,
        null,
        null);
  }

  // --- alert transitions
  // --------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-095a a critical firing of a declaring rule attaches to the newest open incident of the"
          + " application instead of declaring a second one")
  void autoDeclareDedupe() {
    UUID newest = UUID.randomUUID();
    when(repo.openWithApp(APP)).thenReturn(List.of(newest, UUID.randomUUID()));
    when(repo.attach(any(), any(), any(), anyInt(), anyInt())).thenReturn(AttachResult.ATTACHED);
    UUID event = UUID.randomUUID();
    service.onAlertTransition(
        event, NOW, UUID.randomUUID(), "Pool usage", APP, "PENDING", "FIRING", "critical", true);
    ArgumentCaptor<AlertLink> link = ArgumentCaptor.forClass(AlertLink.class);
    verify(repo, times(1)).attach(eq(newest), link.capture(), any(), anyInt(), anyInt());
    assertThat(link.getValue().auto()).isTrue();
    assertThat(link.getValue().eventId()).isEqualTo(event);
    verify(repo, never()).insert(any(), anyInt());
  }

  @Test
  @DisplayName(
      "T-SV-095a without an open incident a critical firing of a declaring rule declares one"
          + " (auto, SEV2, rule name, no commander) audited as system and notified")
  void autoDeclare() {
    when(repo.openWithApp(APP)).thenReturn(List.of());
    when(repo.insert(any(), anyInt())).thenReturn(Optional.of(17L));
    UUID event = UUID.randomUUID();
    Instant fired = NOW.minusSeconds(30);
    service.onAlertTransition(
        event, fired, UUID.randomUUID(), "Pool usage", APP, "OK", "FIRING", "critical", true);
    ArgumentCaptor<NewIncident> n = ArgumentCaptor.forClass(NewIncident.class);
    verify(repo).insert(n.capture(), eq(IncidentRules.MAX_OPEN));
    assertThat(n.getValue().source()).isEqualTo("auto");
    assertThat(n.getValue().severity()).isEqualTo("SEV2");
    assertThat(n.getValue().title()).isEqualTo("Pool usage");
    assertThat(n.getValue().commanderId()).isNull();
    assertThat(n.getValue().declaredBy()).isNull();
    assertThat(n.getValue().appIds()).containsExactly(APP);
    assertThat(n.getValue().startedAt()).isEqualTo(fired);
    assertThat(n.getValue().alert()).isNotNull();
    assertThat(n.getValue().alert().auto()).isTrue();
    verify(audit)
        .record(
            eq(AuditEvent.INCIDENT_DECLARED), eq(Actor.system()), any(), any(), isNull(), any());
    verify(notifier).submit(any(), eq(IncidentNotifier.Reason.DECLARED), isNull());
  }

  @Test
  @DisplayName(
      "T-SV-095b new firings attach to every open incident of the application; escalations,"
          + " server alerts, other states and a warn firing without an open incident do nothing")
  void autoAttach() {
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    when(repo.openWithApp(APP)).thenReturn(List.of(a, b));
    when(repo.attach(any(), any(), any(), anyInt(), anyInt())).thenReturn(AttachResult.ATTACHED);
    service.onAlertTransition(
        UUID.randomUUID(), NOW, UUID.randomUUID(), "r", APP, "PENDING", "FIRING", "warn", false);
    verify(repo).attach(eq(a), any(), any(), anyInt(), anyInt());
    verify(repo).attach(eq(b), any(), any(), anyInt(), anyInt());
    service.onAlertTransition(
        UUID.randomUUID(), NOW, UUID.randomUUID(), "r", APP, "FIRING", "FIRING", "critical", true);
    service.onAlertTransition(
        UUID.randomUUID(), NOW, UUID.randomUUID(), "r", null, "OK", "FIRING", "critical", true);
    service.onAlertTransition(
        UUID.randomUUID(), NOW, UUID.randomUUID(), "r", APP, "FIRING", "RESOLVED", "warn", false);
    verify(repo, times(2)).attach(any(), any(), any(), anyInt(), anyInt());
    when(repo.openWithApp(APP)).thenReturn(List.of());
    service.onAlertTransition(
        UUID.randomUUID(), NOW, UUID.randomUUID(), "r", APP, "OK", "FIRING", "warn", true);
    verify(repo, never()).insert(any(), anyInt());
  }

  @Test
  @DisplayName("T-SV-095b at 100 open incidents an automatic declaration is skipped, not audited")
  void autoDeclareAtLimit() {
    when(repo.openWithApp(APP)).thenReturn(List.of());
    when(repo.insert(any(), anyInt())).thenReturn(Optional.empty());
    service.onAlertTransition(
        UUID.randomUUID(), NOW, UUID.randomUUID(), "r", APP, "OK", "FIRING", "critical", true);
    verify(audit, never()).record(any(), any(), any(), any(), any(), any());
    verify(notifier, never()).submit(any(), any(), any());
  }

  // --- declaration
  // --------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-095c declared from an alert: title, severity (critical SEV2), application and start"
          + " default from the alert, which is linked")
  void declareFromAlert() {
    UUID event = UUID.randomUUID();
    Instant fired = NOW.minus(Duration.ofMinutes(10));
    when(repo.alertEvent(event))
        .thenReturn(
            Optional.of(
                new AlertEventRef(
                    event, fired, UUID.randomUUID(), "Error rate", APP, "critical", "FIRING")));
    when(repo.user(operator.userId()))
        .thenReturn(Optional.of(new UserRef(operator.userId(), "op", "OPERATOR", true, true)));
    when(repo.insert(any(), anyInt())).thenReturn(Optional.of(3L));
    when(repo.find(any()))
        .thenAnswer(inv -> Optional.of(row(inv.getArgument(0), "active", null, List.of(APP))));
    service.declare(
        operator,
        Actor.system(),
        new IncidentService.Declaration(
            null, null, null, null, null, null, null, null, null, event));
    ArgumentCaptor<NewIncident> n = ArgumentCaptor.forClass(NewIncident.class);
    verify(repo).insert(n.capture(), eq(IncidentRules.MAX_OPEN));
    assertThat(n.getValue().title()).isEqualTo("Error rate");
    assertThat(n.getValue().severity()).isEqualTo("SEV2");
    assertThat(n.getValue().appIds()).containsExactly(APP);
    assertThat(n.getValue().startedAt()).isEqualTo(fired);
    assertThat(n.getValue().source()).isEqualTo("alert");
    assertThat(n.getValue().commanderId()).isEqualTo(operator.userId());
    assertThat(n.getValue().alert().auto()).isFalse();
    verify(audit).record(eq(AuditEvent.INCIDENT_DECLARED), any(), any(), any(), isNull(), any());
  }

  @Test
  @DisplayName(
      "T-SV-095c access: a listed user declaring for a hidden application gets 404, without any"
          + " application 403 all_required; at 100 open incidents 400 limit_exceeded")
  void declareAccessAndLimit() {
    assertCode(
        () ->
            service.declare(
                listed,
                Actor.system(),
                new IncidentService.Declaration(
                    "t", "SEV3", List.of(99), null, null, null, null, null, null, null)),
        ErrorCode.NOT_FOUND);
    assertCode(
        () ->
            service.declare(
                listed,
                Actor.system(),
                new IncidentService.Declaration(
                    "t", "SEV3", List.of(), null, null, null, null, null, null, null)),
        ErrorCode.FORBIDDEN);
    when(repo.user(operator.userId()))
        .thenReturn(Optional.of(new UserRef(operator.userId(), "op", "OPERATOR", true, true)));
    when(repo.insert(any(), anyInt())).thenReturn(Optional.empty());
    assertThatThrownBy(
            () ->
                service.declare(
                    operator,
                    Actor.system(),
                    new IncidentService.Declaration(
                        "t", "SEV3", List.of(APP), null, null, null, null, null, null, null)))
        .isInstanceOf(ApiException.class)
        .satisfies(
            e -> {
              assertThat(((ApiException) e).errorCode()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
              assertThat(((ApiException) e).details())
                  .contains(new ErrorBody.Detail("incidents", "too_many_open"));
            });
    assertCode(
        () ->
            service.declare(
                operator,
                Actor.system(),
                new IncidentService.Declaration(
                    "t", null, List.of(APP), null, null, null, null, null, null, null)),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  @DisplayName(
      "T-SV-095c a commander must be an active operator or administrator who sees the incident")
  void commander() {
    UUID viewer = UUID.randomUUID();
    when(repo.user(viewer)).thenReturn(Optional.of(new UserRef(viewer, "v", "VIEWER", true, true)));
    UUID inactive = UUID.randomUUID();
    when(repo.user(inactive))
        .thenReturn(Optional.of(new UserRef(inactive, "i", "OPERATOR", false, true)));
    UUID blind = UUID.randomUUID();
    when(repo.user(blind))
        .thenReturn(Optional.of(new UserRef(blind, "b", "OPERATOR", true, false)));
    for (UUID u : List.of(viewer, inactive, blind, UUID.randomUUID())) {
      assertCode(
          () ->
              service.declare(
                  operator,
                  Actor.system(),
                  new IncidentService.Declaration(
                      "t", "SEV3", List.of(APP), u, null, null, null, null, null, null)),
          ErrorCode.INVALID_REQUEST);
    }
  }

  // --- changes
  // ------------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-095d status: reopening after 7 days is 409, resolved to stable 409, a concurrent"
          + " change 409; a status change is audited and notified")
  void statusChanges() {
    UUID id = UUID.randomUUID();
    when(repo.find(id))
        .thenReturn(Optional.of(row(id, "resolved", NOW.minus(Duration.ofDays(8)), List.of(APP))));
    assertCode(
        () -> service.update(operator, Actor.system(), id, update("active")),
        ErrorCode.INVALID_STATE);
    when(repo.find(id))
        .thenReturn(Optional.of(row(id, "resolved", NOW.minus(Duration.ofDays(1)), List.of(APP))));
    assertCode(
        () -> service.update(operator, Actor.system(), id, update("stable")),
        ErrorCode.INVALID_STATE);
    when(repo.apply(eq(id), eq("resolved"), any(), any(), any(), anyList(), anyInt(), anyInt()))
        .thenReturn(ApplyResult.CONFLICT);
    assertCode(
        () -> service.update(operator, Actor.system(), id, update("active")),
        ErrorCode.INVALID_STATE);
    when(repo.apply(eq(id), eq("resolved"), any(), any(), any(), anyList(), anyInt(), anyInt()))
        .thenReturn(ApplyResult.APPLIED);
    service.update(operator, Actor.system(), id, update("active"));
    ArgumentCaptor<IncidentRepository.Patch> patch =
        ArgumentCaptor.forClass(IncidentRepository.Patch.class);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<List<TimelineInsert>> rows = ArgumentCaptor.forClass(List.class);
    verify(repo, times(2))
        .apply(
            eq(id),
            eq("resolved"),
            patch.capture(),
            any(),
            any(),
            rows.capture(),
            anyInt(),
            anyInt());
    assertThat(patch.getValue().status()).isEqualTo("active");
    assertThat(patch.getValue().clearResolvedAt()).isTrue();
    assertThat(rows.getValue()).extracting(TimelineInsert::kind).containsExactly("status");
    verify(audit).record(eq(AuditEvent.INCIDENT_UPDATED), any(), any(), any(), any(), any());
    verify(notifier).submit(id, IncidentNotifier.Reason.STATUS, "resolved");
  }

  @Test
  @DisplayName("T-SV-095e a hidden incident is 404 for a listed user; the 1,000th note is refused")
  void hiddenAndNoteLimit() {
    UUID hidden = UUID.randomUUID();
    when(repo.find(hidden)).thenReturn(Optional.of(row(hidden, "active", null, List.of(99))));
    assertCode(() -> service.get(listed, hidden), ErrorCode.NOT_FOUND);
    UUID global = UUID.randomUUID();
    when(repo.find(global)).thenReturn(Optional.of(row(global, "active", null, List.of())));
    assertCode(() -> service.get(listed, global), ErrorCode.NOT_FOUND);
    assertThat(service.get(operator, global).restrictedApps()).isZero();
    UUID id = UUID.randomUUID();
    when(repo.find(id)).thenReturn(Optional.of(row(id, "active", null, List.of(APP, 99))));
    IncidentService.View v = service.get(listed, id);
    assertThat(v.apps()).extracting(AppRef::id).containsExactly(APP);
    assertThat(v.restrictedApps()).isEqualTo(1);
    when(repo.addNote(eq(id), any(), anyInt())).thenReturn(NoteResult.LIMIT);
    assertCode(
        () -> service.addNote(listed, Actor.system(), id, "note", null), ErrorCode.LIMIT_EXCEEDED);
  }

  @Test
  @DisplayName(
      "T-SV-095f list filter: a listed user sees its applications, a team filter drops app-less incidents")
  void listFilter() {
    when(teams.visibility(listed, null)).thenReturn(VisibleApps.only(Set.of(APP)));
    when(teams.visibility(operator, null)).thenReturn(VisibleApps.ALL);
    when(teams.visibility(operator, "mine")).thenReturn(VisibleApps.only(Set.of(APP)));
    ArgumentCaptor<IncidentRepository.Filter> f =
        ArgumentCaptor.forClass(IncidentRepository.Filter.class);
    when(repo.list(f.capture(), any(), anyInt())).thenReturn(List.of());
    service.list(
        listed,
        new IncidentService.ListQuery(
            Set.of("open"), null, null, null, null, null, null, null, 10));
    service.list(
        operator,
        new IncidentService.ListQuery(Set.of(), null, null, null, null, null, null, null, 10));
    service.list(
        operator,
        new IncidentService.ListQuery(Set.of(), null, null, "mine", null, null, null, null, 10));
    List<IncidentRepository.Filter> filters = f.getAllValues();
    assertThat(filters.get(0).onlyApps()).containsExactly(APP);
    assertThat(filters.get(0).includeAppless()).isFalse();
    assertThat(filters.get(0).statuses()).containsExactlyInAnyOrder("active", "stable");
    assertThat(filters.get(1).onlyApps()).isNull();
    assertThat(filters.get(1).includeAppless()).isTrue();
    assertThat(filters.get(2).onlyApps()).containsExactly(APP);
    assertThat(filters.get(2).includeAppless()).isFalse();
    String cursor =
        IncidentService.encodeCursor(new IncidentRepository.Key(NOW, UUID.randomUUID()));
    assertThat(IncidentService.decodeCursor(cursor).startedAt()).isEqualTo(NOW);
    assertCode(() -> IncidentService.decodeCursor("not-a-cursor"), ErrorCode.INVALID_REQUEST);
  }

  private static IncidentService.Update update(String status) {
    return new IncidentService.Update(
        null, null, status, null, null, null, null, false, null, false, null, null, null, null,
        null);
  }

  private static void assertCode(Runnable call, ErrorCode code) {
    assertThatThrownBy(call::run)
        .isInstanceOf(ApiException.class)
        .satisfies(e -> assertThat(((ApiException) e).errorCode()).isEqualTo(code));
  }
}
