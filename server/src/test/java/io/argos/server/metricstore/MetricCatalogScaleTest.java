/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.NameCount;
import io.argos.server.storage.postgres.metricstore.MetricSeriesRepository.NameRow;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.LongStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/**
 * The metric picker lists at network scale (ADR-0011 C-307 (13) PD-3: 100,000 interface entities
 * besides 50,000 others): a principal who sees every entity is not filtered, and another is
 * filtered by its own entities listed from the catalog, never by a slice of all entities with
 * series (the former 20,000-id scan and 5,000-id tag scan could miss a team's devices).
 */
@Tag("req:C-307")
class MetricCatalogScaleTest {

  private static final String NAME = "snmp_if_traffic_bps";

  /** An access stub: one principal sees all, the other sees {@code own}. */
  private static final class Access implements EntityAccess {
    final Set<Long> own;
    int listed;

    Access(Set<Long> own) {
      this.own = own;
    }

    @Override
    public boolean canSee(ArgosPrincipal principal, long entityId) {
      return seesAll(principal) || own.contains(entityId);
    }

    @Override
    public Set<Long> visible(ArgosPrincipal principal, Collection<Long> entityIds) {
      Set<Long> out = new LinkedHashSet<>();
      for (Long id : entityIds) {
        if (canSee(principal, id)) {
          out.add(id);
        }
      }
      return out;
    }

    @Override
    public boolean seesAll(ArgosPrincipal principal) {
      return principal.hasRole(Role.ADMIN);
    }

    @Override
    public Set<Long> visibleIds(ArgosPrincipal principal, int max) {
      listed = max;
      return own;
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> ObjectProvider<T> provider(@Nullable T value) {
    ObjectProvider<T> p = mock(ObjectProvider.class);
    when(p.getIfAvailable()).thenReturn(value);
    return p;
  }

  private static ArgosPrincipal principal(Role role) {
    return new ArgosPrincipal(
        UUID.randomUUID(),
        role.name().toLowerCase(Locale.ROOT),
        UUID.randomUUID(),
        role,
        Set.of(),
        false);
  }

  @Test
  @DisplayName(
      "T-SV-315b the picker considers every entity the catalog can hold: an administrator's name,"
          + " label key and label value lists are not filtered by entity, a team viewer's are"
          + " filtered by its own entities from the catalog, and a viewer's entity past the"
          + " 20,000th with series still counts")
  void listsAtNetworkScale() {
    assertThat(MetricCatalogService.MAX_ENTITIES)
        .isGreaterThanOrEqualTo(EntityCatalog.MAX_ENTITIES + EntityCatalog.MAX_INTERFACE_ENTITIES);
    MetricSeriesRepository repository = mock(MetricSeriesRepository.class);
    // 30,000 interface entities have series of the name; the viewer's interface is the last one.
    List<Long> withSeries = LongStream.rangeClosed(1, 30_000).boxed().toList();
    long viewersInterface = 30_000L;
    Access access = new Access(Set.of(viewersInterface, 900_000L));
    when(repository.nameCounts(anyString(), any(), any(), anyInt()))
        .thenReturn(List.of(new NameCount(NAME, "gauge", "bit/s", "network_interface", 2)));
    when(repository.name(NAME)).thenReturn(Optional.of(new NameRow(NAME, "gauge", "bit/s")));
    when(repository.entitiesOf(eq(NAME), anyInt()))
        .thenAnswer(inv -> withSeries.subList(0, Math.min(withSeries.size(), inv.getArgument(1))));
    when(repository.labelKeys(eq(NAME), any(), anyInt())).thenReturn(List.of("direction"));
    when(repository.labelValues(eq(NAME), eq("direction"), anyString(), any(), anyInt()))
        .thenReturn(List.of("in", "out"));
    MetricCatalogService catalog =
        new MetricCatalogService(
            provider((EntityRegistry) null),
            provider(access),
            repository,
            mock(ApmMetricCatalog.class));

    ArgosPrincipal admin = principal(Role.ADMIN);
    assertThat(catalog.names("snmp_if", EntityKind.NETWORK_INTERFACE, 100, admin))
        .extracting(n -> n.name())
        .containsExactly(NAME);
    verify(repository).nameCounts(eq("snmp_if"), eq("network_interface"), isNull(), anyInt());
    verify(repository, never()).entities(anyInt());
    assertThat(catalog.tagValues(NAME, "direction", "", 10, admin)).containsExactly("in", "out");
    verify(repository).labelValues(eq(NAME), eq("direction"), eq(""), isNull(), anyInt());

    ArgosPrincipal viewer = principal(Role.VIEWER);
    assertThat(catalog.names("snmp_if", EntityKind.NETWORK_INTERFACE, 100, viewer)).hasSize(1);
    assertThat(access.listed).isEqualTo(MetricCatalogService.MAX_ENTITIES);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Collection<Long>> names = ArgumentCaptor.forClass(Collection.class);
    verify(repository, org.mockito.Mockito.times(2))
        .nameCounts(eq("snmp_if"), eq("network_interface"), names.capture(), anyInt());
    assertThat(names.getAllValues().get(1)).containsExactlyInAnyOrder(viewersInterface, 900_000L);

    assertThat(catalog.tagKeys(NAME, viewer)).containsExactly("direction");
    assertThat(catalog.tagValues(NAME, "direction", "", 10, viewer)).containsExactly("in", "out");
    @SuppressWarnings("unchecked")
    ArgumentCaptor<Collection<Long>> values = ArgumentCaptor.forClass(Collection.class);
    verify(repository, org.mockito.Mockito.times(2))
        .labelValues(eq(NAME), eq("direction"), eq(""), values.capture(), anyInt());
    List<Collection<Long>> filters = new ArrayList<>(values.getAllValues());
    assertThat(filters.get(0)).isNull();
    assertThat(filters.get(1))
        .as("the viewer's interface past the 20,000th entity with series")
        .containsExactly(viewersInterface);
  }
}
