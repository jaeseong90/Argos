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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.alert.api.AlertTransition;
import io.argos.server.api.error.ApiException;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditService;
import io.argos.server.auth.AppAccess;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.config.ArgosProperties;
import io.argos.server.storage.postgres.incident.IncidentRepository;
import io.argos.server.storage.postgres.incident.IncidentRepository.AlertLink;
import io.argos.server.storage.postgres.incident.IncidentRepository.AttachResult;
import io.argos.server.storage.postgres.incident.IncidentRepository.Filter;
import io.argos.server.storage.postgres.incident.IncidentRepository.IncidentRow;
import io.argos.server.storage.postgres.incident.IncidentRepository.NewIncident;
import io.argos.server.storage.postgres.incident.IncidentRepository.TimelineInsert;
import io.argos.server.storage.postgres.incident.IncidentSourceRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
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
 * Incidents of alerts without an application (ADR-0011 C-337, docs/27 section 3.4) on mocked
 * storage: declaration with the notified channels and teams and the affected entities, attachment
 * of another group of the same rule, Argos self rules, held firings, the title, and the visibility
 * through the incident's teams (SEC-144).
 */
@Tag("req:C-337")
@Tag("req:SEC-144")
class ApplessIncidentServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");

  private IncidentRepository repo;
  private TeamDirectory teams;
  private AuditService audit;
  private IncidentNotifier notifier;
  private IncidentService service;
  private final UUID rule = UUID.randomUUID();
  private final UUID team = UUID.randomUUID();
  private final UUID channel = UUID.randomUUID();

  @BeforeEach
  void setUp() {
    repo = mock(IncidentRepository.class);
    teams = mock(TeamDirectory.class);
    audit = mock(AuditService.class);
    notifier = mock(IncidentNotifier.class);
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
            mock(ArgosProperties.class));
    when(repo.liveChannels(any())).thenReturn(Map.of(channel, "ops-webhook"));
    when(repo.openWithRule(any())).thenReturn(List.of());
    when(repo.openWithEvent(any())).thenReturn(List.of());
  }

  private AlertTransition firing(
      String from,
      String severity,
      boolean declare,
      boolean self,
      Map<String, String> group,
      UUID heldBy,
      UUID maintenance) {
    return new AlertTransition(
        UUID.randomUUID(),
        NOW.minusSeconds(20),
        rule,
        "EC2 status check failed",
        null,
        "prod",
        "metric",
        null,
        "host=web-1",
        from,
        "FIRING",
        severity,
        declare,
        self,
        List.of(channel, UUID.randomUUID()),
        List.of(team),
        group,
        List.of(),
        heldBy,
        maintenance);
  }

  private static Map<String, String> group(String host) {
    Map<String, String> g = new LinkedHashMap<>();
    g.put("host", host);
    return g;
  }

  @Test
  @DisplayName(
      "T-SV-600 a critical firing of a declaring rule without an application declares one incident"
          + " (auto, SEV2, '<rule>: <group>', no application) with the notified live channels and"
          + " teams; the declaration is audited as system and notified")
  void declares() {
    when(repo.insert(any(), anyInt())).thenReturn(Optional.of(41L));
    service.onAlertTransition(firing("OK", "critical", true, false, group("web-1"), null, null));
    ArgumentCaptor<NewIncident> n = ArgumentCaptor.forClass(NewIncident.class);
    verify(repo).insert(n.capture(), eq(IncidentRules.MAX_OPEN));
    NewIncident in = n.getValue();
    assertThat(in.title()).isEqualTo("EC2 status check failed: host=web-1");
    assertThat(in.source()).isEqualTo("auto");
    assertThat(in.severity()).isEqualTo("SEV2");
    assertThat(in.appIds()).isEmpty();
    assertThat(in.channelIds()).as("only channels that still exist").containsExactly(channel);
    assertThat(in.teamIds()).containsExactly(team);
    assertThat(in.alert()).isNotNull();
    assertThat(in.alert().appId()).isNull();
    assertThat(in.declaredRow().detailJson()).contains("\"group\":\"host=web-1\"");
    verify(audit)
        .record(
            eq(AuditEvent.INCIDENT_DECLARED), eq(Actor.system()), any(), any(), isNull(), any());
    verify(notifier).submit(any(), eq(IncidentNotifier.Reason.DECLARED), isNull());
  }

  @Test
  @DisplayName(
      "T-SV-601 a new firing of another group of the same rule attaches to the open incident of"
          + " that rule and adds its teams; no second incident")
  void attachesSameRule() {
    UUID open = UUID.randomUUID();
    when(repo.openWithRule(rule)).thenReturn(List.of(open));
    when(repo.attach(any(), any(), any(), anyInt(), anyInt())).thenReturn(AttachResult.ATTACHED);
    service.onAlertTransition(
        firing("PENDING", "critical", true, false, group("web-2"), null, null));
    ArgumentCaptor<AlertLink> link = ArgumentCaptor.forClass(AlertLink.class);
    ArgumentCaptor<TimelineInsert> row = ArgumentCaptor.forClass(TimelineInsert.class);
    verify(repo).attach(eq(open), link.capture(), row.capture(), anyInt(), anyInt());
    assertThat(link.getValue().auto()).isTrue();
    assertThat(link.getValue().appId()).isNull();
    assertThat(row.getValue().kind()).isEqualTo("alert_attached");
    assertThat(row.getValue().detailJson()).contains("host=web-2");
    verify(repo).addAffected(eq(open), eq(List.of(team)), anyList());
    verify(repo, never()).insert(any(), anyInt());
  }

  @Test
  @DisplayName(
      "T-SV-602 Argos self rules, a warn firing without an open incident, a firing held by a"
          + " maintenance window and other states never declare; an escalation with an open"
          + " incident does not attach again")
  void ignored() {
    service.onAlertTransition(firing("OK", "critical", true, true, Map.of(), null, null));
    service.onAlertTransition(firing("OK", "warn", true, false, group("a"), null, null));
    service.onAlertTransition(
        firing("OK", "critical", true, false, group("a"), null, UUID.randomUUID()));
    AlertTransition resolved =
        new AlertTransition(
            UUID.randomUUID(),
            NOW,
            rule,
            "r",
            null,
            null,
            "metric",
            null,
            null,
            "FIRING",
            "RESOLVED",
            "critical",
            true);
    service.onAlertTransition(resolved);
    verify(repo, never()).insert(any(), anyInt());
    when(repo.openWithRule(rule)).thenReturn(List.of(UUID.randomUUID()));
    service.onAlertTransition(firing("FIRING", "critical", true, false, group("a"), null, null));
    verify(repo, never()).attach(any(), any(), any(), anyInt(), anyInt());
  }

  @Test
  @DisplayName(
      "T-SV-608 a firing an inhibition held joins the open incident that links the inhibiting"
          + " firing and declares nothing")
  void inhibitedJoinsSource() {
    UUID source = UUID.randomUUID();
    UUID open = UUID.randomUUID();
    when(repo.openWithEvent(source)).thenReturn(List.of(open));
    when(repo.attach(any(), any(), any(), anyInt(), anyInt())).thenReturn(AttachResult.ATTACHED);
    service.onAlertTransition(firing("OK", "critical", true, false, group("b"), source, null));
    verify(repo).attach(eq(open), any(), any(), anyInt(), anyInt());
    when(repo.openWithEvent(source)).thenReturn(List.of());
    service.onAlertTransition(firing("OK", "critical", true, false, group("c"), source, null));
    verify(repo, never()).insert(any(), anyInt());
  }

  @Test
  @DisplayName(
      "T-SV-609 the title is '<rule name>: k=v, k=v', the rule's name alone without a group, at"
          + " most 128 characters without control characters")
  void title() {
    Map<String, String> g = new LinkedHashMap<>();
    g.put("kafka_cluster", "orders-msk");
    g.put("kafka_broker", "2");
    assertThat(IncidentService.applessTitle("Kafka broker down", g, null))
        .isEqualTo("Kafka broker down: kafka_cluster=orders-msk, kafka_broker=2");
    assertThat(IncidentService.applessTitle("Disk full", Map.of(), null)).isEqualTo("Disk full");
    assertThat(IncidentService.applessTitle("Disk full", Map.of(), "server"))
        .isEqualTo("Disk full: server");
    String longName = "x".repeat(200);
    assertThat(IncidentService.applessTitle(longName, group("h\u0007ost"), null))
        .hasSize(IncidentService.MAX_APPLESS_TITLE);
    assertThat(IncidentService.applessTitle("a\nb", Map.of(), null)).isEqualTo("ab");
  }

  private static IncidentRow appless(UUID id, List<UUID> teamIds) {
    return new IncidentRow(
        id,
        7,
        "EC2 status check failed: host=web-1",
        "SEV2",
        "active",
        null,
        null,
        null,
        null,
        "auto",
        null,
        NOW.minus(Duration.ofMinutes(5)),
        null,
        null,
        null,
        null,
        null,
        NOW,
        NOW,
        null,
        List.of(),
        List.of(),
        1,
        0,
        null,
        null,
        null,
        teamIds);
  }

  @Test
  @DisplayName(
      "T-SV-603 an incident without an application: a member of one of its teams sees it, a user"
          + " of listed applications outside the team gets 404, a user of every application sees"
          + " it; the list filter adds the caller's teams")
  void visibility() {
    UUID id = UUID.randomUUID();
    when(repo.find(id)).thenReturn(Optional.of(appless(id, List.of(team))));
    when(repo.apps(any())).thenReturn(Map.of());
    when(repo.teamNames(any())).thenReturn(Map.of(team, "platform"));
    when(repo.entities(id)).thenReturn(List.of());
    ArgosPrincipal member =
        new ArgosPrincipal(
            UUID.randomUUID(),
            "member",
            UUID.randomUUID(),
            Role.OPERATOR,
            Set.of(),
            false,
            AppAccess.listed(List.of(), List.of()));
    ArgosPrincipal outsider =
        new ArgosPrincipal(
            UUID.randomUUID(),
            "outsider",
            UUID.randomUUID(),
            Role.OPERATOR,
            Set.of(),
            false,
            AppAccess.listed(List.of(3), List.of()));
    ArgosPrincipal all =
        new ArgosPrincipal(
            UUID.randomUUID(), "all", UUID.randomUUID(), Role.VIEWER, Set.of(), false);
    when(teams.teamsOf(member.userId())).thenReturn(List.of(team));
    when(teams.teamsOf(outsider.userId())).thenReturn(List.of(UUID.randomUUID()));
    when(teams.visibility(any(ArgosPrincipal.class), isNull()))
        .thenAnswer(inv -> new AppAccessPolicy().visibility((ArgosPrincipal) inv.getArgument(0)));

    IncidentService.View v = service.get(member, id);
    assertThat(v.teams()).containsEntry(team, "platform");
    assertThat(service.get(all, id).row().id()).isEqualTo(id);
    assertThatThrownBy(() -> service.get(outsider, id))
        .isInstanceOfSatisfying(
            ApiException.class, e -> assertThat(e.errorCode().status()).isEqualTo(404));

    when(repo.list(any(), any(), anyInt())).thenReturn(List.of());
    service.list(
        member,
        new IncidentService.ListQuery(Set.of(), null, null, null, null, null, null, null, 10));
    ArgumentCaptor<Filter> f = ArgumentCaptor.forClass(Filter.class);
    verify(repo).list(f.capture(), any(), anyInt());
    assertThat(f.getValue().applessTeams()).containsExactly(team);
    assertThat(f.getValue().includeAppless()).isFalse();
  }
}
