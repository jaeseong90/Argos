/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.entity.EntityStore.AppInfo;
import io.argos.server.entity.EntityStore.Context;
import io.argos.server.entity.EntityStore.InstanceInfo;
import io.argos.server.entity.EntityStore.TeamInfo;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.hostagent.HostEntityResolver;
import io.argos.server.session.api.SessionStartListener;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Host aliases between the host agent, the EC2 integration and the Java agent's Hello (ADR-0011
 * C-336, docs/27 section 3.3 item 6, C-339 (2)): the host agent's host name entity takes the alias
 * {@code ec2:<instance id>} only while it is free; when the EC2 integration (or another host) holds
 * it, the reports stay on the host name entity with the tag {@code ec2_instance_id} and nothing is
 * merged (a host token cannot move its reports onto an entity it does not own).
 */
class HostAliasTest {

  private static final Instant T0 = Instant.parse("2026-12-13T00:00:00Z");
  private static final String INSTANCE_ID = "i-0abc1234def567890";

  private EntityCatalog catalog;
  private EntityDiscovery discovery;
  private EntityAliasService aliases;
  private HostEntityResolver resolver;

  @BeforeEach
  void setUp() {
    Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
    FakeEntityStore store = new FakeEntityStore();
    EntityMetrics metrics = new EntityMetrics(null);
    catalog = new EntityCatalog(new AppAccessPolicy(), metrics, clock);
    discovery = new EntityDiscovery(catalog, metrics, clock);
    EntityWriter writer = new EntityWriter(catalog, store, metrics);
    aliases = new EntityAliasService(catalog, store, writer, clock);
    resolver = new HostEntityResolver(catalog, aliases);
    store.context =
        new Context(
            List.of(new AppInfo(7, "orders", "prod", null, false, T0)),
            List.of(new InstanceInfo(70, 7, "inst-70", "orders-api-01", "1.0", T0, T0, false)),
            List.of(new TeamInfo(UUID.randomUUID(), "payments")),
            List.of(),
            List.of());
    catalog.context(store.context);
  }

  private void hello(String host) {
    discovery.onSessionStart(
        new SessionStartListener.Started(7, "orders", "prod", 70, "inst-70", host, "1.0"));
  }

  /** The EC2 integration's host: identity = private DNS name, alias ec2:<instance id>. */
  private long ec2Host() {
    long id =
        catalog.upsertSeen(
            new EntityUpsert(
                EntityKind.HOST,
                "ip-10-0-0-5.ap-northeast-2.compute.internal",
                "orders-api (Name tag)",
                null,
                Map.of("aws_instance_id", INSTANCE_ID),
                EntitySources.INTEGRATION),
            T0);
    aliases.addAlias(EntityKind.HOST, "ec2:" + INSTANCE_ID, id, EntitySources.INTEGRATION);
    return id;
  }

  @Test
  @DisplayName(
      "T-SV-678a: the EC2 integration first: the host agent's report with a custom host name"
          + " stays on its host name entity with the tag ec2_instance_id, no alias, no merge"
          + " (ADR-0011 C-339 (2)); the EC2 entity keeps its name and alias")
  void ec2First() {
    long ec2 = ec2Host();
    long reported =
        resolver.resolve("orders-api-01", "prod", Map.of("os", "Rocky Linux 9"), INSTANCE_ID, T0);
    assertThat(reported)
        .isNotEqualTo(ec2)
        .isEqualTo(EntityIds.of(EntityKind.HOST, "orders-api-01"));
    assertThat(catalog.find(reported).orElseThrow().tags())
        .containsEntry(HostEntityResolver.EC2_INSTANCE_TAG, INSTANCE_ID)
        .doesNotContainKey(HostEntityResolver.AWS_INSTANCE_TAG);
    assertThat(catalog.aliasesOf(reported)).isEmpty();
    assertThat(catalog.find(ec2).orElseThrow().name()).isEqualTo("orders-api (Name tag)");
    assertThat(catalog.resolveId(EntityKind.HOST, "ec2:" + INSTANCE_ID)).isEqualTo(ec2);
    hello("orders-api-01");
    assertThat(catalog.targets(EntityDiscovery.instanceId(70), RelationKind.RUNS_ON))
        .containsExactly(reported);
  }

  @Test
  @DisplayName(
      "T-SV-708: a second host agent host claiming an instance id another host holds is not"
          + " merged: its own entity, tag ec2_instance_id; the first host keeps the alias")
  void instanceIdHeldByAnotherHost() {
    long first = resolver.resolve("orders-api-01", "prod", Map.of(), INSTANCE_ID, T0);
    long second = resolver.resolve("intruder-01", "prod", Map.of(), INSTANCE_ID, T0);
    assertThat(second).isNotEqualTo(first);
    assertThat(catalog.resolveId(EntityKind.HOST, "ec2:" + INSTANCE_ID)).isEqualTo(first);
    assertThat(catalog.find(second).orElseThrow().tags())
        .containsEntry(HostEntityResolver.EC2_INSTANCE_TAG, INSTANCE_ID);
    assertThat(catalog.find(first).orElseThrow().tags())
        .containsEntry(HostEntityResolver.AWS_INSTANCE_TAG, INSTANCE_ID);
    // the first host reporting again keeps its alias and tag
    assertThat(resolver.resolve("orders-api-01", "prod", Map.of(), INSTANCE_ID, T0))
        .isEqualTo(first);
  }

  @Test
  @DisplayName(
      "T-SV-678b: the host agent first: its host name entity gets the ec2:<instance id> alias, the"
          + " EC2 integration resolves to it and a Hello with the same name runs on it")
  void hostAgentFirst() {
    long host = resolver.resolve("orders-api-01", "prod", Map.of(), INSTANCE_ID, T0);
    assertThat(host).isEqualTo(EntityIds.of(EntityKind.HOST, "orders-api-01"));
    assertThat(aliases.resolve(EntityKind.HOST, "ec2:" + INSTANCE_ID)).isEqualTo(host);
    assertThat(catalog.existing(EntityKind.HOST, "ec2:" + INSTANCE_ID)).contains(host);
    hello("orders-api-01");
    assertThat(catalog.targets(EntityDiscovery.instanceId(70), RelationKind.RUNS_ON))
        .containsExactly(host);
    assertThat(catalog.find(host).orElseThrow().env()).isEqualTo("prod");
  }

  @Test
  @DisplayName(
      "T-SV-678c: the Java agent first: the host agent's report with the same host name refreshes"
          + " the Hello's host entity; a report without an EC2 id adds no alias")
  void javaAgentFirst() {
    hello("orders-api-01");
    long helloHost = EntityIds.of(EntityKind.HOST, "orders-api-01");
    assertThat(catalog.find(helloHost)).isPresent();
    long reported = resolver.resolve("orders-api-01", null, Map.of("os", "Linux"), null, T0);
    assertThat(reported).isEqualTo(helloHost);
    assertThat(catalog.find(helloHost).orElseThrow().tags()).containsEntry("os", "Linux");
    assertThat(catalog.aliasesOf(helloHost)).isEmpty();
  }
}
