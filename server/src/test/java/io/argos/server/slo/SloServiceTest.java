/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.alert.AlertRuleService;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.AuditService;
import io.argos.server.auth.AppAccess;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.slo.Slo.SliType;
import io.argos.server.storage.postgres.slo.SloRepository;
import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryExecutor;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Limits and visibility of {@link SloService} (ADR-0010 C-285 (9)); the IT runs the rest. */
@Tag("req:C-285")
class SloServiceTest {

  private final SloRepository repository = mock(SloRepository.class);
  private final SloEvaluator evaluator = mock(SloEvaluator.class);
  private final AlertRuleService rules = mock(AlertRuleService.class);
  private final SloService service =
      new SloService(
          repository,
          evaluator,
          new AppAccessPolicy(),
          mock(TeamDirectory.class),
          mock(DictionaryNames.class),
          rules,
          mock(AuditService.class),
          mock(QueryExecutor.class),
          Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC));

  private static ArgosPrincipal principal(AppAccess access) {
    return new ArgosPrincipal(
        UUID.randomUUID(), "op", UUID.randomUUID(), Role.OPERATOR, Set.of(), false, access);
  }

  private static SloRequests.Draft draft(int appId) {
    return new SloRequests.Draft(
        "checkout",
        null,
        appId,
        null,
        null,
        SliType.AVAILABILITY,
        null,
        new BigDecimal("99.90"),
        7,
        null);
  }

  @SuppressWarnings("unchecked")
  private void transactions() {
    when(repository.inTransaction(any()))
        .thenAnswer(inv -> ((Supplier<Object>) inv.getArgument(0)).get());
  }

  @Test
  @DisplayName(
      "T-SV-105 at most 500 SLOs (limit_exceeded slos: too_many) and 50 per application"
          + " (too_many_for_app), checked under the creation lock; nothing is inserted")
  void limits() {
    transactions();
    when(repository.appEnv(7)).thenReturn(Optional.of("prod"));
    when(repository.count()).thenReturn(SloService.MAX_SLOS);
    ApiException all =
        (ApiException)
            catchThrowable(() -> service.create(principal(AppAccess.ALL), draft(7), null));
    assertThat(all.errorCode()).isEqualTo(ErrorCode.LIMIT_EXCEEDED);
    assertThat(all.details().get(0).reason()).isEqualTo("too_many");
    when(repository.count()).thenReturn(10);
    when(repository.countForApp(7)).thenReturn(SloService.MAX_PER_APP);
    ApiException app =
        (ApiException)
            catchThrowable(() -> service.create(principal(AppAccess.ALL), draft(7), null));
    assertThat(app.details().get(0).reason()).isEqualTo("too_many_for_app");
    verify(repository, never()).insert(any(), any());
    verify(repository, times(2)).lockCreation();
  }

  @Test
  @DisplayName(
      "T-SV-106 a listed user: creating, reading and listing an SLO of an application it may not"
          + " see is 404 / left out; the list keeps only visible applications")
  void visibility() {
    ArgosPrincipal listed = principal(AppAccess.listed(List.of(8), List.of()));
    ApiException create =
        (ApiException) catchThrowable(() -> service.create(listed, draft(7), null));
    assertThat(create.errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
    SloRow hidden = SloEvaluatorTest.row(1, null, "availability", null, "99.90", 7);
    when(repository.find(1)).thenReturn(Optional.of(hidden));
    assertThat(((ApiException) catchThrowable(() -> service.get(listed, 1))).errorCode())
        .isEqualTo(ErrorCode.NOT_FOUND);
    when(repository.list(eq(null), anyInt())).thenReturn(List.of(hidden));
    when(evaluator.statuses(any())).thenReturn(Map.of());
    assertThat(service.list(listed, null, null, null).rows()).isEmpty();
    assertThat(service.list(principal(AppAccess.ALL), null, null, null).rows())
        .singleElement()
        .satisfies(v -> assertThat(v.state()).isEqualTo(SloMath.State.NO_DATA));
    assertThat(
            ((ApiException) catchThrowable(() -> service.list(listed, 7, null, null))).errorCode())
        .isEqualTo(ErrorCode.NOT_FOUND);
  }
}
