/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.transactions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditService;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.DictionaryNames.Kind;
import io.argos.server.storage.query.lookup.AppDirectory;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.StringNode;

/**
 * The view of an {@code active_profile} result (T-API-366, T-SV-377c, ADR-0011 C-319, 12 §5.14.4):
 * names resolved by the transaction detail's kinds, running steps, approximate, and the bind values
 * by the transaction detail's {@code pii.view} rule (full values only for an administrator with
 * {@code pii.view}, audited {@code SENSITIVE_VIEW} type {@code active_binds}).
 */
@Tag("req:C-319")
@Tag("req:SEC-128")
class ActiveProfileViewsTest {

  private static final long SQL_ID = 0x8000_0000_0000_0001L;
  private static final long DB_ID = 77L;
  private static final long HOST_ID = 55L;
  private static final UUID COMMAND = UUID.randomUUID();

  private static final String JSON =
      "{\"tx_id\":\"123456789\",\"captured_at_ms\":1765000000000,\"elapsed_ms\":5000,"
          + "\"approximate\":true,\"total_steps\":4,\"summarized\":false,\"truncated\":false,"
          + "\"steps\":["
          + "{\"seq\":1,\"parent_seq\":0,\"type\":\"HTTP\",\"start_offset_us\":1000,"
          + "\"elapsed_us\":40000,\"fetch_us\":0,\"running\":false,\"name_id\":\""
          + HOST_ID
          + "\",\"target_id\":\""
          + HOST_ID
          + "\",\"rows\":0,\"status\":200,\"failure\":0,\"error\":false,"
          + "\"detail\":\"GET pay.example/v1/x\",\"batch_size\":0,\"repeat_count\":1},"
          + "{\"seq\":2,\"parent_seq\":0,\"type\":\"SQL\",\"start_offset_us\":100000,"
          + "\"elapsed_us\":4900000,\"fetch_us\":0,\"running\":true,\"name_id\":\""
          + Long.toUnsignedString(SQL_ID)
          + "\",\"target_id\":\""
          + DB_ID
          + "\",\"rows\":0,\"status\":0,\"failure\":0,\"error\":false,"
          + "\"detail\":\"1='ARGOS_SEED_kim', 2=42\",\"batch_size\":0,\"repeat_count\":1},"
          + "{\"seq\":3,\"parent_seq\":0,\"type\":\"HTTP\",\"start_offset_us\":0,"
          + "\"elapsed_us\":10,\"fetch_us\":0,\"running\":false,\"name_id\":\""
          + HOST_ID
          + "\",\"target_id\":\"0\",\"rows\":0,\"status\":0,\"failure\":1,\"error\":true,"
          + "\"detail\":null,\"batch_size\":0,\"repeat_count\":1},"
          + "{\"seq\":4,\"parent_seq\":2,\"type\":\"NOT_A_TYPE\",\"name_id\":\"x\"}"
          + "]}";

  private final DictionaryNames names = mock(DictionaryNames.class);
  private final AppDirectory directory = mock(AppDirectory.class);
  private final AuditService audit = mock(AuditService.class);
  private final ActiveProfileViews views = new ActiveProfileViews(names, directory, audit);

  ActiveProfileViewsTest() {
    when(names.names(anyLong(), any(Kind.class), any()))
        .thenAnswer(
            call -> {
              Kind kind = call.getArgument(1);
              Collection<Long> ids = call.getArgument(2);
              Map<Long, String> out = new HashMap<>();
              for (Long id : ids) {
                out.put(id, kind.name().toLowerCase(java.util.Locale.ROOT) + ":" + id);
              }
              return out;
            });
  }

  private void mode(String sqlParamMode) {
    when(directory.instances(List.of(9)))
        .thenReturn(
            Map.of(9, new AppDirectory.InstanceInfo(9, 3, "i-9", "masked", "off", sqlParamMode)));
  }

  private static ArgosPrincipal principal(Role role, boolean piiView) {
    return new ArgosPrincipal(
        UUID.randomUUID(),
        "u",
        UUID.randomUUID(),
        role,
        piiView ? Set.of(ArgosPrincipal.PII_VIEW) : Set.of(),
        false);
  }

  @Test
  @DisplayName(
      "T-API-366 the steps with names of the instance's application, ms times, running steps"
          + " with the time so far, approximate, the HTTP failure name and the call path")
  void steps() {
    mode("partial");
    ActiveProfileView v =
        views.view(COMMAND, 9, JSON, principal(Role.OPERATOR, false), Actor.system());
    assertThat(v).isNotNull();
    assertThat(v.approximate()).isTrue();
    assertThat(v.txId()).isEqualTo("123456789");
    assertThat(v.elapsedMs()).isEqualTo(5000);
    assertThat(v.totalSteps()).isEqualTo(4);
    assertThat(v.steps()).hasSize(4);
    ActiveProfileView.Step http = v.steps().get(0);
    assertThat(http.type()).isEqualTo("HTTP");
    assertThat(http.running()).isFalse();
    assertThat(http.elapsedMs()).isEqualTo(40);
    assertThat(http.name()).isEqualTo("host:" + HOST_ID);
    assertThat(http.status()).isEqualTo(200);
    assertThat(http.url()).isEqualTo("GET pay.example/v1/x");
    ActiveProfileView.Step sql = v.steps().get(1);
    assertThat(sql.running()).isTrue();
    assertThat(sql.elapsedMs()).isEqualTo(4900);
    assertThat(sql.startOffsetMs()).isEqualTo(100);
    assertThat(sql.sqlId()).isEqualTo(Long.toUnsignedString(SQL_ID));
    assertThat(sql.sql()).isEqualTo("sql:" + SQL_ID);
    assertThat(sql.target()).isEqualTo("db_target:" + DB_ID);
    assertThat(sql.paramsMode()).isEqualTo("partial");
    assertThat(sql.params()).isEqualTo("1='ARGOS_SEED_kim', 2=42");
    ActiveProfileView.Step failed = v.steps().get(2);
    assertThat(failed.failure()).isEqualTo("timeout");
    assertThat(failed.error()).isTrue();
    assertThat(v.steps().get(3).type()).as("an unknown type is not trusted").isEqualTo("UNKNOWN");
    verify(audit, never()).record(eq(AuditEvent.SENSITIVE_VIEW), any(), any(), any(), any(), any());
  }

  @Test
  @DisplayName(
      "T-SEC-127c full-mode bind values: masked_by_role (type and length) without pii.view, as sent"
          + " for an administrator with pii.view and audited SENSITIVE_VIEW active_binds")
  void fullMode() {
    mode("full");
    ActiveProfileView operator =
        views.view(COMMAND, 9, JSON, principal(Role.OPERATOR, false), Actor.system());
    assertThat(operator.paramsMode()).isEqualTo("masked_by_role");
    ActiveProfileView.Step sql = operator.steps().get(1);
    assertThat(sql.paramsMode()).isEqualTo("masked_by_role");
    assertThat(sql.params())
        .isEqualTo("1=[String(14)], 2=[Number(2)]")
        .doesNotContain("ARGOS_SEED");
    ActiveProfileView adminNoPii =
        views.view(COMMAND, 9, JSON, principal(Role.ADMIN, false), Actor.system());
    assertThat(adminNoPii.steps().get(1).params()).doesNotContain("ARGOS_SEED");
    verify(audit, never()).record(eq(AuditEvent.SENSITIVE_VIEW), any(), any(), any(), any(), any());

    ActiveProfileView admin =
        views.view(COMMAND, 9, JSON, principal(Role.ADMIN, true), Actor.system());
    assertThat(admin.steps().get(1).params()).contains("ARGOS_SEED_kim");
    assertThat(admin.steps().get(1).paramsMode()).isEqualTo("full");
    verify(audit)
        .record(
            eq(AuditEvent.SENSITIVE_VIEW),
            any(),
            any(),
            any(),
            any(),
            eq(
                Map.of(
                    "type",
                    "active_binds",
                    "command_id",
                    COMMAND.toString(),
                    "tx_id",
                    "123456789",
                    "instance_id",
                    9)));
  }

  @Test
  @DisplayName("T-API-366 an unreadable result is no view (never shown as raw text)")
  void unreadable() {
    mode("masked");
    for (String bad : new String[] {null, "", "not json", "[1,2]", "\"x\""}) {
      assertThat(views.view(COMMAND, 9, bad, null, null)).as(String.valueOf(bad)).isNull();
    }
    ActiveProfileView empty = views.view(COMMAND, 9, "{}", null, null);
    assertThat(empty).isNotNull();
    assertThat(empty.steps()).isEmpty();
    assertThat(empty.approximate()).isTrue();
  }

  @Test
  @DisplayName("ids come as unsigned decimal strings; malformed ones read as 0")
  void ids() {
    assertThat(ActiveProfileViews.id(null)).isZero();
    assertThat(ActiveProfileViews.id(StringNode.valueOf("18446744073709551615"))).isEqualTo(-1L);
    assertThat(ActiveProfileViews.id(StringNode.valueOf("x"))).isZero();
    assertThat(ActiveProfileViews.id(StringNode.valueOf("123456789012345678901"))).isZero();
  }
}
