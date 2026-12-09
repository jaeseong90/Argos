/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.api.error.ApiException;
import io.argos.server.facility.FacilityRules.Status;
import io.argos.server.integrations.runner.TargetHealth;
import io.argos.server.integrations.spi.ItemStatus;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-416a~d: the status of a mounted entity (docs/25 section 3.2): network devices from their
 * state and active alerts, hosts from their agent instances, databases from their collection
 * targets, and the status grid filter.
 */
@Tag("req:C-322")
class EntityStatusRulesTest {

  private static TargetHealth health(TargetHealth.State state, ItemStatus overall) {
    return new TargetHealth(
        UUID.randomUUID(),
        state,
        overall,
        null,
        null,
        null,
        null,
        0,
        null,
        null,
        null,
        null,
        "supported",
        List.of());
  }

  @Test
  @DisplayName(
      "T-SV-416a network device: down is down, unresponsive is warning, up with an active alert is"
          + " warning, up is ok, anything else (disabled, unknown) is unknown")
  void device() {
    assertThat(EntityStatusService.deviceStatus("down", 0)).isEqualTo(Status.DOWN);
    assertThat(EntityStatusService.deviceStatus("unresponsive", 0)).isEqualTo(Status.WARNING);
    assertThat(EntityStatusService.deviceStatus("up", 2)).isEqualTo(Status.WARNING);
    assertThat(EntityStatusService.deviceStatus("up", 0)).isEqualTo(Status.OK);
    assertThat(EntityStatusService.deviceStatus("disabled", 0)).isEqualTo(Status.UNKNOWN);
    assertThat(EntityStatusService.deviceStatus("unknown", 3)).isEqualTo(Status.UNKNOWN);
  }

  @Test
  @DisplayName(
      "T-SV-416b host: no instance is unknown, every instance DOWN is down, any instance not UP"
          + " is warning, every instance UP is ok")
  void host() {
    assertThat(EntityStatusService.hostStatus(List.of())).isEqualTo(Status.UNKNOWN);
    assertThat(EntityStatusService.hostStatus(List.of("DOWN", "DOWN"))).isEqualTo(Status.DOWN);
    assertThat(EntityStatusService.hostStatus(List.of("UP", "DOWN"))).isEqualTo(Status.WARNING);
    assertThat(EntityStatusService.hostStatus(List.of("UP", "STALE"))).isEqualTo(Status.WARNING);
    assertThat(EntityStatusService.hostStatus(List.of("BUSY"))).isEqualTo(Status.WARNING);
    assertThat(EntityStatusService.hostStatus(List.of("UP", "UP"))).isEqualTo(Status.OK);
  }

  @Test
  @DisplayName(
      "T-SV-416c database: a target that cannot connect or is critical is down, a warning target"
          + " is warning, every target connected and ok is ok, otherwise unknown; no target is"
          + " unknown and not_monitored")
  void database() {
    TargetHealth ok = health(TargetHealth.State.CONNECTED, ItemStatus.OK);
    TargetHealth warn = health(TargetHealth.State.CONNECTED, ItemStatus.WARNING);
    TargetHealth backoff = health(TargetHealth.State.BACKOFF, ItemStatus.UNKNOWN);
    TargetHealth critical = health(TargetHealth.State.CONNECTED, ItemStatus.CRITICAL);
    TargetHealth pending = health(TargetHealth.State.PENDING, ItemStatus.UNKNOWN);
    assertThat(EntityStatusService.databaseStatus(List.of())).isEqualTo(Status.UNKNOWN);
    assertThat(EntityStatusService.databaseStatus(List.of(ok, backoff))).isEqualTo(Status.DOWN);
    assertThat(EntityStatusService.databaseStatus(List.of(critical))).isEqualTo(Status.DOWN);
    assertThat(EntityStatusService.databaseStatus(List.of(ok, warn))).isEqualTo(Status.WARNING);
    assertThat(EntityStatusService.databaseStatus(List.of(ok, ok))).isEqualTo(Status.OK);
    assertThat(EntityStatusService.databaseStatus(List.of(ok, pending))).isEqualTo(Status.UNKNOWN);
    assertThat(EntityStatusService.collectionStatus(List.of())).isEqualTo("not_monitored");
    assertThat(EntityStatusService.collectionStatus(List.of(ok, warn))).isEqualTo("warning");
    assertThat(EntityStatusService.collectionStatus(List.of(ok, pending))).isEqualTo("unknown");
    assertThat(EntityStatusService.collectionStatus(List.of(critical, warn))).isEqualTo("critical");
    assertThat(EntityStatusService.collectionStatus(List.of(ok))).isEqualTo("ok");
  }

  private static EntityStatusService.Info info(
      String kind, String name, String namespace, String type, List<String> teams) {
    return new EntityStatusService.Info(
        7L,
        kind,
        name,
        null,
        type,
        null,
        Status.OK,
        namespace,
        teams,
        Map.of("site", "seoul", "team", String.join(", ", teams)),
        0,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  @Test
  @DisplayName(
      "T-SV-416d status grid filter: AND across filters, OR within one, team names ignoring case,"
          + " tags as key or key:value; values are limited and control characters refused")
  void gridFilter() {
    EntityStatusService.Info sw =
        info("network_device", "sw-1", "default", "switch", List.of("Network Ops", "NOC"));
    assertThat(
            EntityStatusService.matches(
                sw, EntityStatusService.GridFilter.of("network_device", null, null, null, null)))
        .isTrue();
    assertThat(
            EntityStatusService.matches(
                sw,
                EntityStatusService.GridFilter.of(
                    "network_device", List.of("network ops", "dba"), null, null, null)))
        .isTrue();
    assertThat(
            EntityStatusService.matches(
                sw,
                EntityStatusService.GridFilter.of(
                    "network_device", List.of("dba"), null, null, null)))
        .isFalse();
    assertThat(
            EntityStatusService.matches(
                sw,
                EntityStatusService.GridFilter.of(
                    "network_device", null, List.of("default"), List.of("router"), null)))
        .as("AND across filters")
        .isFalse();
    assertThat(
            EntityStatusService.matches(
                sw,
                EntityStatusService.GridFilter.of(
                    "network_device", null, null, List.of("router", "switch"), List.of("site"))))
        .isTrue();
    assertThat(
            EntityStatusService.matches(
                sw,
                EntityStatusService.GridFilter.of(
                    "network_device", null, null, null, List.of("site:busan"))))
        .isFalse();
    assertThat(
            EntityStatusService.matches(
                sw,
                EntityStatusService.GridFilter.of(
                    "network_device", null, null, null, List.of("site:busan", "site:seoul"))))
        .isTrue();
    try {
      EntityStatusService.GridFilter.of("host", List.of("a\u0000b"), null, null, null);
      throw new AssertionError("a control character was accepted");
    } catch (ApiException e) {
      assertThat(e.details())
          .extracting(d -> d.field() + ":" + d.reason())
          .contains("filter:invalid_value");
    }
    try {
      EntityStatusService.GridFilter.of(
          "host", java.util.Collections.nCopies(51, "x"), null, null, null);
      throw new AssertionError("51 values were accepted");
    } catch (ApiException e) {
      assertThat(e.details())
          .extracting(d -> d.field() + ":" + d.reason())
          .contains("filter:too_many");
    }
  }
}
