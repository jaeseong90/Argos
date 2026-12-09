/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.auth.AppAccess;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityStore.AppInfo;
import io.argos.server.entity.EntityStore.Context;
import io.argos.server.entity.EntityStore.DbTargetEntry;
import io.argos.server.entity.EntityStore.InstanceInfo;
import io.argos.server.entity.EntityStore.TeamInfo;
import io.argos.server.entity.EntityStore.TeamMember;
import io.argos.server.entity.EntityStore.TeamService;
import io.argos.server.entity.EntityStore.Writes;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-111a to T-SV-115a (ADR-0011 C-288, C-289, C-295 (1), C-301): the entity catalog in memory
 * with an in-memory store: registration from Hellos and db_target texts, computed tags, an instance
 * moving hosts, deleted and re-registered applications, visibility of a restricted user, aliases
 * and Aurora cluster endpoints, limits, the write-behind and the 90-day clean-up.
 */
@Tag("req:F-S05")
@Tag("req:SEC-50")
class EntityCatalogTest {

  private static final Instant T0 = Instant.parse("2026-12-07T00:00:00Z");
  private static final UUID TEAM_PAY = UUID.fromString("00000000-0000-4000-8000-000000000001");
  private static final UUID TEAM_DBA = UUID.fromString("00000000-0000-4000-8000-000000000002");
  private static final UUID USER = UUID.fromString("00000000-0000-4000-8000-0000000000aa");

  /** A clock the test moves. */
  static final class TestClock extends Clock {
    private Instant now;

    TestClock(Instant now) {
      this.now = now;
    }

    void advance(Duration d) {
      now = now.plus(d);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private TestClock clock;
  private FakeEntityStore store;
  private EntityMetrics metrics;
  private EntityCatalog catalog;
  private EntityDiscovery discovery;
  private EntityWriter writer;
  private EntitySync sync;
  private EntityAliasService aliases;

  @BeforeEach
  void setUp() {
    clock = new TestClock(T0);
    store = new FakeEntityStore();
    metrics = new EntityMetrics(null);
    catalog = new EntityCatalog(new AppAccessPolicy(), metrics, clock);
    discovery = new EntityDiscovery(catalog, metrics, clock);
    writer = new EntityWriter(catalog, store, metrics);
    sync = new EntitySync(catalog, store, writer, discovery, clock);
    aliases = new EntityAliasService(catalog, store, writer, clock);
  }

  private static AppInfo app(int id, String name) {
    return new AppInfo(id, name, "prod", null, false, T0);
  }

  private static InstanceInfo instance(int id, int app, String host) {
    return new InstanceInfo(id, app, "inst-" + id, host, "1.0." + id, T0, T0, false);
  }

  private void context(List<AppInfo> apps, List<InstanceInfo> instances) {
    context(apps, instances, List.of(), List.of());
  }

  private void context(
      List<AppInfo> apps,
      List<InstanceInfo> instances,
      List<TeamService> services,
      List<TeamMember> members) {
    store.context =
        new Context(
            apps,
            instances,
            List.of(new TeamInfo(TEAM_PAY, "payments"), new TeamInfo(TEAM_DBA, "dba")),
            services,
            members);
    catalog.context(store.context);
  }

  private static long service(int app) {
    return EntityDiscovery.serviceId(app);
  }

  private static long inst(int id) {
    return EntityDiscovery.instanceId(id);
  }

  private static long host(String name) {
    return EntityIds.of(EntityKind.HOST, name);
  }

  private static long db(String key) {
    return EntityIds.of(EntityKind.DATABASE, key);
  }

  private static ArgosPrincipal listed(Integer... apps) {
    return new ArgosPrincipal(
        USER,
        "viewer",
        UUID.randomUUID(),
        Role.VIEWER,
        Set.of(),
        false,
        AppAccess.listed(List.of(apps), List.of()));
  }

  private static ArgosPrincipal admin() {
    return new ArgosPrincipal(
        UUID.randomUUID(), "admin", UUID.randomUUID(), Role.ADMIN, Set.of(), false);
  }

  private void hello(int app, String appName, int instance, String host) {
    discovery.onSessionStart(
        new io.argos.server.session.api.SessionStartListener.Started(
            app, appName, "prod", instance, "inst-" + instance, host, "1.0"));
  }

  // --- T-SV-111a ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-111a a Hello registers service, instance and host with instance_of and runs_on;"
          + " computed tags come from the current application, instance and team rows")
  void helloRegisters() {
    context(
        List.of(app(7, "orders")),
        List.of(instance(70, 7, "App01.Example")),
        List.of(new TeamService(TEAM_PAY, 7, null)),
        List.of());
    hello(7, "orders", 70, "App01.Example");

    EntityView s = catalog.find(service(7)).orElseThrow();
    assertThat(s.kind()).isEqualTo(EntityKind.SERVICE);
    assertThat(s.appId()).isEqualTo(7);
    assertThat(s.tags())
        .containsEntry("service", "orders")
        .containsEntry("env", "prod")
        .containsEntry("team", "payments");
    EntityView i = catalog.find(inst(70)).orElseThrow();
    assertThat(i.instanceId()).isEqualTo(70);
    assertThat(i.appId()).isEqualTo(7);
    assertThat(i.tags())
        .containsEntry("instance", "inst-70")
        .containsEntry("host", "app01.example")
        .containsEntry("version", "1.0.70")
        .containsEntry("team", "payments");
    EntityView h = catalog.find(host("app01.example")).orElseThrow();
    assertThat(h.env()).isEqualTo("prod");
    assertThat(h.tags()).containsEntry("host", "app01.example").containsEntry("team", "payments");
    assertThat(catalog.targets(inst(70), RelationKind.INSTANCE_OF)).containsExactly(service(7));
    assertThat(catalog.targets(inst(70), RelationKind.RUNS_ON))
        .containsExactly(host("app01.example"));
    assertThat(catalog.matching(EntityKind.INSTANCE, Map.of("team", List.of("payments"))))
        .containsExactly(inst(70));
    assertThat(catalog.matching(null, Map.of("host", List.of("app01.example"))))
        .containsExactlyInAnyOrder(inst(70), host("app01.example"));
    assertThat(catalog.matching(EntityKind.SERVICE, Map.of("team", List.of("dba")))).isEmpty();
    assertThat(catalog.matching(EntityKind.SERVICE, Map.of("tier", List.of()))).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-111a a repeated Hello with unchanged data writes nothing until the touch interval; a"
          + " producer's tags replace only its own; reserved producer tags are not kept")
  void repeatedUpsertIsCheap() {
    context(List.of(app(7, "orders")), List.of(instance(70, 7, "h1")));
    hello(7, "orders", 70, "h1");
    Writes first = catalog.drainWrites();
    assertThat(first.entities()).hasSize(3);
    assertThat(first.relations()).hasSize(2);

    clock.advance(Duration.ofMinutes(1));
    hello(7, "orders", 70, "h1");
    assertThat(catalog.drainWrites().isEmpty()).isTrue();

    clock.advance(Duration.ofMinutes(5));
    hello(7, "orders", 70, "h1");
    Writes touch = catalog.drainWrites();
    assertThat(touch.entities()).hasSize(3);
    assertThat(touch.entities().get(0).lastSeen()).isEqualTo(T0.plus(Duration.ofMinutes(6)));

    long id =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.HOST,
                "h1",
                null,
                null,
                Map.of("rack", "r1", "team", "spoofed"),
                EntitySources.INTEGRATION));
    catalog.upsert(
        new EntityUpsert(
            EntityKind.HOST, "h1", null, null, Map.of("os", "linux"), EntitySources.AGENT));
    EntityView h = catalog.find(id).orElseThrow();
    assertThat(h.tags()).containsEntry("rack", "r1").containsEntry("os", "linux");
    assertThat(h.tags()).doesNotContainKey("team");
    assertThatThrownBy(
            () ->
                catalog.upsert(
                    new EntityUpsert(EntityKind.HOST, "h2", null, null, Map.of(), "elsewhere")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                catalog.upsert(
                    new EntityUpsert(
                        EntityKind.HOST,
                        "x".repeat(513),
                        null,
                        null,
                        Map.of(),
                        EntitySources.AGENT)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // --- T-SV-111b ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-111b an instance that moves to another host runs on the new host only; the old host"
          + " stays until it ages out")
  void instanceMovesHosts() {
    context(List.of(app(7, "orders")), List.of(instance(70, 7, "h1")));
    hello(7, "orders", 70, "h1");
    context(List.of(app(7, "orders")), List.of(instance(70, 7, "h2")));
    hello(7, "orders", 70, "h2");
    assertThat(catalog.targets(inst(70), RelationKind.RUNS_ON)).containsExactly(host("h2"));
    assertThat(catalog.find(inst(70)).orElseThrow().tags()).containsEntry("host", "h2");
    assertThat(catalog.find(host("h1"))).isPresent();
    assertThat(catalog.find(host("h1")).orElseThrow().env()).isNull();
    Writes w = catalog.drainWrites();
    assertThat(w.relationDeletes())
        .anyMatch(k -> k.relation() == RelationKind.RUNS_ON && k.toId() == host("h1"));
  }

  @Test
  @DisplayName(
      "T-SV-111b backfill and reconcile: live applications and instances become entities with"
          + " the rows' last seen; a deleted application's service and instances go; the same"
          + " name registered again is a new service")
  void reconcileMirrorsRows() {
    store.context =
        new Context(
            List.of(app(7, "orders"), app(8, "idle")),
            List.of(new InstanceInfo(70, 7, "inst-70", "h1", null, T0, T0.plusSeconds(30), false)),
            List.of(),
            List.of(),
            List.of());
    store.dbTargets.add(new DbTargetEntry(7, "postgresql://pg1:5432/shop", T0.plusSeconds(10)));
    EntitySync.Result r = sync.reconcile(false).orElseThrow();
    assertThat(r.services()).isEqualTo(2);
    assertThat(r.instances()).isEqualTo(1);
    assertThat(r.databases()).isEqualTo(1);
    assertThat(catalog.find(service(8))).isPresent();
    assertThat(catalog.find(inst(70)).orElseThrow().lastSeen()).isEqualTo(T0.plusSeconds(30));
    assertThat(catalog.targets(service(7), RelationKind.USES))
        .containsExactly(db("postgresql://pg1:5432"));

    // The application is deleted (its name gets '#deleted-7') and registered again as id 9.
    store.context =
        new Context(
            List.of(
                new AppInfo(7, "orders#deleted-7", "prod", null, true, T0),
                app(8, "idle"),
                app(9, "orders")),
            List.of(new InstanceInfo(70, 7, "inst-70", "h1", null, T0, T0, true)),
            List.of(),
            List.of(),
            List.of());
    r = sync.reconcile(false).orElseThrow();
    assertThat(r.removed()).isEqualTo(2);
    assertThat(catalog.find(service(7))).isEmpty();
    assertThat(catalog.find(inst(70))).isEmpty();
    assertThat(catalog.find(service(9)).orElseThrow().name()).isEqualTo("orders");
    assertThat(catalog.find(db("postgresql://pg1:5432"))).as("the database stays").isPresent();
  }

  // --- T-SV-315a ------------------------------------------------------------------------------

  @Test
  @Tag("req:C-307")
  @DisplayName(
      "T-SV-315a a team user's visible entities are listed from the catalog itself: its one"
          + " network device and the device's 24 interfaces among 25,001 other entities (past the"
          + " former 20,000-id scan of the metric picker); administrators and all users see every"
          + " entity and need no filter")
  void visibleIdsAtNetworkScale() {
    context(
        List.of(app(7, "orders")), List.of(), List.of(), List.of(new TeamMember(TEAM_DBA, USER)));
    long core = networkDevice("default/192.0.2.1");
    for (int i = 0; i < 25_000; i++) {
      networkInterface(core, "default/192.0.2.1", "idx:" + i);
    }
    long mine = networkDevice("default/192.0.2.2");
    Set<Long> expected = new java.util.HashSet<>(Set.of(mine));
    for (int i = 1; i <= 24; i++) {
      expected.add(networkInterface(mine, "default/192.0.2.2", "Gi1/0/" + i));
    }
    catalog.teamEntitiesCommitted(TEAM_DBA, Set.of(mine));

    ArgosPrincipal team = listed();
    assertThat(catalog.seesAll(team)).isFalse();
    assertThat(catalog.visibleIds(team, 150_000)).containsExactlyInAnyOrderElementsOf(expected);
    assertThat(catalog.visibleIds(team, 5)).hasSize(5).isSubsetOf(expected);
    // a listed user of another team sees neither device nor their interfaces
    ArgosPrincipal other =
        new ArgosPrincipal(
            UUID.randomUUID(),
            "other",
            UUID.randomUUID(),
            Role.VIEWER,
            Set.of(),
            false,
            AppAccess.listed(List.of(7), List.of()));
    assertThat(catalog.visibleIds(other, 150_000)).doesNotContainAnyElementsOf(expected);
    assertThat(catalog.visibleIds(other, 150_000)).doesNotContain(core);
    ArgosPrincipal all =
        new ArgosPrincipal(
            UUID.randomUUID(), "all", UUID.randomUUID(), Role.VIEWER, Set.of(), false);
    assertThat(catalog.seesAll(all)).isTrue();
    assertThat(catalog.seesAll(admin())).isTrue();
    assertThat(catalog.seesAll(null)).isFalse();
    assertThat(catalog.visibleIds(admin(), 150_000))
        .contains(core, mine)
        .hasSizeGreaterThan(25_000);
    assertThat(catalog.visibleIds(null, 10)).isEmpty();
  }

  // --- T-SV-323f ------------------------------------------------------------------------------

  @Test
  @Tag("req:C-307")
  @DisplayName(
      "T-SV-323f the teams of a network device are set on the device and the team's database"
          + " set keeps them: replacing a team's databases removes only databases, a device's teams"
          + " replace only that device's rows, its interfaces follow, and the views carry the team"
          + " tag at once")
  void deviceTeamsSurviveTeamDatabaseChanges() {
    context(
        List.of(app(7, "orders")), List.of(), List.of(), List.of(new TeamMember(TEAM_DBA, USER)));
    long device = networkDevice("default/192.0.2.9");
    long port = networkInterface(device, "default/192.0.2.9", "Gi1/0/1");
    long dwh =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "mysql://dwh:3306",
                "dwh",
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    long olap =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "mysql://olap:3306",
                "olap",
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    catalog.teamEntitiesCommitted(TEAM_DBA, Set.of(dwh));
    catalog.entityTeamsCommitted(device, Set.of(TEAM_DBA, TEAM_PAY));

    ArgosPrincipal member = listed();
    assertThat(catalog.canSee(member, device)).isTrue();
    assertThat(catalog.canSee(member, port)).as("an interface follows its device").isTrue();
    assertThat(catalog.find(device).orElseThrow().tags()).containsEntry("team", "dba, payments");
    assertThat(catalog.assignedTeamInfos(device))
        .extracting(TeamInfo::name)
        .containsExactly("dba", "payments");

    // the team screen replaces the team's databases only
    catalog.teamEntitiesCommitted(TEAM_DBA, Set.of(olap));
    assertThat(catalog.teamEntities(TEAM_DBA, EntityKind.DATABASE))
        .extracting(EntityView::id)
        .containsExactly(olap);
    assertThat(catalog.teamEntities(TEAM_DBA))
        .extracting(EntityView::id)
        .containsExactlyInAnyOrder(olap, device);
    assertThat(catalog.assignedTeams(device)).containsExactlyInAnyOrder(TEAM_DBA, TEAM_PAY);
    assertThat(catalog.assignedTeams(dwh)).isEmpty();
    catalog.teamEntitiesCommitted(TEAM_DBA, Set.of());
    assertThat(catalog.canSee(member, device)).as("still assigned on the device").isTrue();

    // the device's own change replaces its teams only
    catalog.entityTeamsCommitted(device, Set.of(TEAM_PAY));
    assertThat(catalog.canSee(member, device)).isFalse();
    assertThat(catalog.canSee(member, port)).isFalse();
    assertThat(catalog.find(device).orElseThrow().tags()).containsEntry("team", "payments");
    assertThat(catalog.teamEntities(TEAM_PAY)).extracting(EntityView::id).containsExactly(device);
    catalog.entityTeamsCommitted(device, Set.of());
    assertThat(catalog.assignedTeams(device)).isEmpty();
    assertThat(catalog.find(device).orElseThrow().tags()).doesNotContainKey("team");
    assertThat(catalog.teamEntities(TEAM_PAY)).isEmpty();
    // an entity the catalog does not hold is not assigned
    catalog.entityTeamsCommitted(42L, Set.of(TEAM_PAY));
    assertThat(catalog.assignedTeams(42L)).isEmpty();
  }

  private long networkDevice(String identity) {
    return catalog.upsert(
        new EntityUpsert(
            EntityKind.NETWORK_DEVICE,
            identity,
            identity,
            null,
            Map.of(),
            EntitySources.INTEGRATION));
  }

  private long networkInterface(long device, String deviceIdentity, String basis) {
    long id =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.NETWORK_INTERFACE,
                deviceIdentity + "#" + basis,
                basis,
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    catalog.relate(id, RelationKind.INTERFACE_OF, device, EntitySources.INTEGRATION);
    return id;
  }

  // --- T-SV-112a ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-112a C-289 visibility of a listed user: services and instances of its applications,"
          + " hosts of its instances, databases its services use or assigned to its teams, and"
          + " cluster membership one hop; an all user and an administrator see everything")
  void visibility() {
    context(
        List.of(app(7, "orders"), app(8, "billing")),
        List.of(instance(70, 7, "h1"), instance(80, 8, "h2")),
        List.of(),
        List.of(new TeamMember(TEAM_DBA, USER)));
    hello(7, "orders", 70, "h1");
    hello(8, "billing", 80, "h2");
    discovery.discover(7, "postgresql://pg-orders:5432/o", () -> null, T0);
    discovery.discover(8, "postgresql://pg-billing:5432/b", () -> null, T0);
    long dbaDb =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "mysql://dwh:3306",
                "dwh",
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    long cluster =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "postgresql://orders-cluster.cluster-x.rds.example:5432",
                "orders cluster",
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    long member =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "postgresql://orders-1.x.rds.example:5432",
                null,
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    catalog.relate(member, RelationKind.MEMBER_OF, cluster, EntitySources.INTEGRATION);
    catalog.relate(service(7), RelationKind.USES, cluster, EntitySources.DISCOVERY);
    catalog.teamEntitiesCommitted(TEAM_DBA, Set.of(dbaDb));

    ArgosPrincipal viewer = listed(7);
    assertThat(catalog.canSee(viewer, service(7))).isTrue();
    assertThat(catalog.canSee(viewer, service(8))).isFalse();
    assertThat(catalog.canSee(viewer, inst(70))).isTrue();
    assertThat(catalog.canSee(viewer, inst(80))).isFalse();
    assertThat(catalog.canSee(viewer, host("h1"))).isTrue();
    assertThat(catalog.canSee(viewer, host("h2"))).isFalse();
    assertThat(catalog.canSee(viewer, db("postgresql://pg-orders:5432"))).isTrue();
    assertThat(catalog.canSee(viewer, db("postgresql://pg-billing:5432"))).isFalse();
    assertThat(catalog.canSee(viewer, dbaDb)).as("assigned to its team").isTrue();
    assertThat(catalog.canSee(viewer, cluster)).isTrue();
    assertThat(catalog.canSee(viewer, member)).as("member of a visible cluster").isTrue();
    assertThat(catalog.canSee(viewer, 12345L)).isFalse();
    assertThat(catalog.canSee(null, service(7))).isFalse();
    assertThat(catalog.canSee(listed(), service(7))).isFalse();
    assertThat(catalog.find(member).orElseThrow().tags()).doesNotContainKey("team");
    catalog.teamEntitiesCommitted(TEAM_DBA, Set.of(dbaDb, cluster));
    assertThat(catalog.find(member).orElseThrow().tags())
        .as("a member carries its cluster's teams")
        .containsEntry("team", "dba");

    ArgosPrincipal all =
        new ArgosPrincipal(
            UUID.randomUUID(), "all", UUID.randomUUID(), Role.VIEWER, Set.of(), false);
    assertThat(catalog.visible(all, catalog.idsOf(EntityKind.DATABASE))).hasSize(5);
    assertThat(catalog.visible(admin(), List.of(service(8), host("h2")))).hasSize(2);

    EntityCatalog.Page<EntityView> page =
        catalog.list(null, null, Map.of(), null, null, null, catalog.visibility(viewer), null, 200);
    assertThat(page.items())
        .extracting(EntityView::id)
        .contains(service(7), inst(70), host("h1"), dbaDb, cluster, member)
        .doesNotContain(service(8), inst(80), host("h2"));
    EntityCatalog.Page<EntityCatalog.RelationView> rels =
        catalog.relationViews(service(7), catalog.visibility(viewer), 100);
    assertThat(rels.items())
        .extracting(r -> r.relation().key() + ":" + r.other().id())
        .contains("uses:" + cluster, "instance_of:" + inst(70));
    assertThat(catalog.relationViews(host("h1"), catalog.visibility(listed()), 100).items())
        .isEmpty();

    // The services that use a database, as each caller sees them (list rows, at most 3).
    catalog.relate(service(8), RelationKind.USES, cluster, EntitySources.DISCOVERY);
    assertThat(catalog.usedBy(List.of(cluster), catalog.visibility(viewer), 3).get(cluster).count())
        .isEqualTo(1);
    EntityCatalog.UsedBy forAdmin =
        catalog.usedBy(List.of(cluster, service(7)), catalog.visibility(admin()), 1).get(cluster);
    assertThat(forAdmin.count()).isEqualTo(2);
    assertThat(forAdmin.services()).extracting(EntityView::name).containsExactly("billing");
    assertThat(catalog.usedBy(List.of(service(7)), catalog.visibility(admin()), 3)).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-112a several teams join in name order in the view and each matches; a team change"
          + " applies with the next context")
  void teams() {
    context(
        List.of(app(7, "orders")),
        List.of(instance(70, 7, "h1")),
        List.of(new TeamService(TEAM_PAY, 7, null), new TeamService(TEAM_DBA, 7, null)),
        List.of());
    hello(7, "orders", 70, "h1");
    assertThat(catalog.find(service(7)).orElseThrow().tags())
        .containsEntry("team", "dba, payments");
    assertThat(catalog.matching(EntityKind.SERVICE, Map.of("team", List.of("payments"))))
        .containsExactly(service(7));
    context(
        List.of(app(7, "orders")),
        List.of(instance(70, 7, "h1")),
        List.of(new TeamService(TEAM_DBA, 7, null)),
        List.of());
    assertThat(catalog.find(service(7)).orElseThrow().tags()).containsEntry("team", "dba");
    assertThat(catalog.matching(EntityKind.SERVICE, Map.of("team", List.of("payments")))).isEmpty();
  }

  // --- T-SV-113a ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-113a the same database through two host names is two entities until an alias merges"
          + " them: relations and team rows move, later db_target texts of the alias count as the"
          + " entity")
  void aliasMergesSecondHostName() {
    context(List.of(app(7, "orders"), app(8, "billing")), List.of());
    hello(7, "orders", 70, "h1");
    hello(8, "billing", 80, "h2");
    long a = discovery.discover(7, "postgresql://pg1:5432/shop", () -> null, T0).orElseThrow();
    long b =
        discovery.discover(8, "postgresql://pg1.example:5432/shop", () -> null, T0).orElseThrow();
    assertThat(a).isNotEqualTo(b);
    catalog.teamEntitiesCommitted(TEAM_DBA, Set.of(b));

    Long merged =
        aliases
            .add(EntityKind.DATABASE, "postgresql://PG1.example:5432", a, EntitySources.ADMIN, null)
            .orElseThrow();
    assertThat(merged).isEqualTo(b);
    assertThat(catalog.find(b)).isEmpty();
    assertThat(catalog.targets(service(8), RelationKind.USES)).containsExactly(a);
    assertThat(catalog.assignedTeams(a)).containsExactly(TEAM_DBA);
    assertThat(aliases.aliases(a)).containsExactly("postgresql://pg1.example:5432");
    assertThat(aliases.resolve(EntityKind.DATABASE, "postgresql://pg1.example:5432")).isEqualTo(a);
    assertThat(store.calls)
        .anyMatch(c -> c.startsWith("alias+ database postgresql://pg1.example:5432 -> " + a));

    hello(9, "shipping", 90, "h3");
    long c =
        discovery.discover(9, "postgresql://pg1.example:5432/ship", () -> null, T0).orElseThrow();
    assertThat(c).isEqualTo(a);
    assertThat(catalog.find(b)).as("no new entity under the alias key").isEmpty();

    aliases.removeAlias(EntityKind.DATABASE, "postgresql://pg1.example:5432", EntitySources.ADMIN);
    assertThat(aliases.aliases(a)).isEmpty();
    long d =
        discovery.discover(9, "postgresql://pg1.example:5432/ship", () -> null, T0).orElseThrow();
    assertThat(d).isEqualTo(b);
  }

  @Test
  @DisplayName(
      "T-SV-113a an Aurora cluster endpoint and reader endpoint added by the integrations runner"
          + " resolve to the cluster entity; a db_target of the endpoint registers no new entity;"
          + " member instances are member_of the cluster")
  void auroraCluster() {
    context(List.of(app(7, "orders")), List.of());
    hello(7, "orders", 70, "h1");
    String writer = "postgresql://orders.cluster-abc.eu-west-1.rds.amazonaws.com:5432";
    String reader = "postgresql://orders.cluster-ro-abc.eu-west-1.rds.amazonaws.com:5432";
    // An application already reached the reader endpoint before the cluster was registered.
    long discoveredReader = discovery.discover(7, reader + "/orders", () -> null, T0).orElseThrow();
    long cluster =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "postgresql://orders-cluster.aurora:5432",
                "orders (Aurora)",
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    long instance1 =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "postgresql://orders-1.abc.eu-west-1.rds.amazonaws.com:5432",
                null,
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    catalog.relate(instance1, RelationKind.MEMBER_OF, cluster, EntitySources.INTEGRATION);
    aliases.addAlias(EntityKind.DATABASE, writer, cluster, EntitySources.INTEGRATION);
    aliases.addAlias(EntityKind.DATABASE, reader, cluster, EntitySources.INTEGRATION);

    assertThat(catalog.find(discoveredReader)).as("merged into the cluster").isEmpty();
    assertThat(catalog.targets(service(7), RelationKind.USES)).containsExactly(cluster);
    long viaWriter = discovery.discover(7, writer + "/orders", () -> null, T0).orElseThrow();
    assertThat(viaWriter).isEqualTo(cluster);
    assertThat(catalog.idsOf(EntityKind.DATABASE)).containsExactlyInAnyOrder(cluster, instance1);
    assertThat(aliases.resolve(EntityKind.DATABASE, writer)).isEqualTo(cluster);
    assertThat(catalog.aliasesOf(cluster))
        .extracting(EntityCatalog.AliasView::source)
        .containsOnly(EntitySources.INTEGRATION);
    assertThat(catalog.relationViews(cluster, catalog.visibility(admin()), 10).items())
        .extracting(r -> r.relation().key() + (r.outgoing() ? ">" : "<") + r.other().id())
        .containsExactlyInAnyOrder("uses<" + service(7), "member_of<" + instance1);
    assertThat(catalog.curatedEntity(cluster)).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-113a alias refusals: unknown or other-kind target, invalid key, an entity of its own"
          + " under the key, more than 20 aliases; the own identity changes nothing")
  void aliasRefusals() {
    long target =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "mysql://db1:3306",
                null,
                null,
                Map.of(),
                EntitySources.ADMIN));
    long registered =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "mysql://db2:3306",
                null,
                null,
                Map.of(),
                EntitySources.INTEGRATION));
    assertThat(registered).isNotEqualTo(target);
    assertThatThrownBy(
            () -> aliases.add(EntityKind.DATABASE, "mysql://x:1", 99L, EntitySources.ADMIN, null))
        .isInstanceOf(EntityAliasService.AliasRefusedException.class)
        .extracting(e -> ((EntityAliasService.AliasRefusedException) e).refusal())
        .isEqualTo(EntityAliasService.Refusal.UNKNOWN_TARGET);
    assertThatThrownBy(
            () ->
                aliases.add(
                    EntityKind.DATABASE, "localhost:3306", target, EntitySources.ADMIN, null))
        .extracting(e -> ((EntityAliasService.AliasRefusedException) e).refusal())
        .isEqualTo(EntityAliasService.Refusal.INVALID_KEY);
    assertThatThrownBy(
            () ->
                aliases.add(
                    EntityKind.DATABASE, "mysql://db2:3306", target, EntitySources.ADMIN, null))
        .extracting(e -> ((EntityAliasService.AliasRefusedException) e).refusal())
        .isEqualTo(EntityAliasService.Refusal.CURATED_ENTITY);
    assertThatThrownBy(
            () -> aliases.add(EntityKind.DATABASE, "mysql://db9:3306", target, "agent", null))
        .extracting(e -> ((EntityAliasService.AliasRefusedException) e).refusal())
        .isEqualTo(EntityAliasService.Refusal.INVALID_SOURCE);
    assertThat(
            aliases.add(EntityKind.DATABASE, "mysql://DB1:3306", target, EntitySources.ADMIN, null))
        .isEmpty();
    assertThat(aliases.aliases(target)).isEmpty();
    for (int i = 0; i < EntityCatalog.MAX_ALIASES; i++) {
      aliases.addAlias(
          EntityKind.DATABASE, "mysql://alias" + i + ":3306", target, EntitySources.ADMIN);
    }
    assertThatThrownBy(
            () ->
                aliases.add(
                    EntityKind.DATABASE,
                    "mysql://one-more:3306",
                    target,
                    EntitySources.ADMIN,
                    null))
        .extracting(e -> ((EntityAliasService.AliasRefusedException) e).refusal())
        .isEqualTo(EntityAliasService.Refusal.TOO_MANY);
  }

  // --- T-SV-114a ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-114a limits: entities beyond 50,000 and databases of one application beyond 200 are"
          + " not kept and are counted; a relation to an unknown entity is dropped")
  void limits() {
    for (int i = 0; i < EntityCatalog.MAX_ENTITIES; i++) {
      catalog.upsert(
          new EntityUpsert(EntityKind.HOST, "h" + i, null, null, Map.of(), EntitySources.AGENT));
    }
    long extra =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.HOST, "one-more", null, null, Map.of(), EntitySources.AGENT));
    assertThat(catalog.find(extra)).isEmpty();
    assertThat(metrics.droppedCount("entity_limit")).isEqualTo(1);
    assertThat(catalog.counts().get(EntityKind.HOST)).isEqualTo(EntityCatalog.MAX_ENTITIES);
    catalog.relate(host("h1"), RelationKind.CALLS, 42L, EntitySources.AGENT);
    assertThat(metrics.droppedCount("relation_unknown_entity")).isEqualTo(1);

    setUp();
    context(List.of(app(7, "orders")), List.of());
    hello(7, "orders", 70, "h1");
    for (int i = 0; i < EntityDiscovery.MAX_DATABASES_PER_APP; i++) {
      assertThat(discovery.discover(7, "mysql://db" + i + ":3306/x", () -> null, T0)).isPresent();
    }
    assertThat(discovery.discover(7, "mysql://db-over:3306/x", () -> null, T0)).isEmpty();
    assertThat(discovery.discover(7, "mysql://db0:3306/y", () -> null, T0))
        .as("a known database is still refreshed")
        .isPresent();
    assertThat(metrics.droppedCount("app_database_limit")).isEqualTo(1);
  }

  @Test
  @DisplayName(
      "T-SV-114a write-behind: a refused batch is kept under newer changes and written by the next"
          + " flush; deletes after re-creation keep their order")
  void writeBehindFailure() {
    context(List.of(app(7, "orders")), List.of(instance(70, 7, "h1")));
    hello(7, "orders", 70, "h1");
    store.failWrites.set(1);
    assertThatThrownBy(writer::flushNow).isInstanceOf(IllegalStateException.class);
    assertThat(metrics.lastDrainedRows()).isPositive();
    assertThat(catalog.pendingSize()).isPositive();
    int written = writer.flushNow();
    assertThat(written).isPositive();
    assertThat(store.applied).hasSize(1);
    assertThat(store.applied.get(0).entities()).hasSize(3);
    assertThat(catalog.pendingSize()).isZero();

    catalog.remove(host("h1"));
    hello(7, "orders", 70, "h1");
    Writes w = catalog.drainWrites();
    assertThat(w.entityDeletes()).contains(host("h1"));
    assertThat(w.entities()).extracting(EntityStore.StoredEntity::id).contains(host("h1"));
  }

  // --- T-SV-115a ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-115a the 90-day clean-up removes unseen hosts, databases and aging relations, keeps"
          + " services, instances, recent and curated entities (integration, team, alias, admin)")
  void cleanup() {
    context(List.of(app(7, "orders")), List.of(instance(70, 7, "old-host")));
    hello(7, "orders", 70, "old-host");
    discovery.discover(7, "postgresql://old-db:5432/x", () -> null, T0);
    discovery.discover(7, "postgresql://kept-db:5432/x", () -> null, T0);
    catalog.teamEntitiesCommitted(TEAM_DBA, Set.of(db("postgresql://kept-db:5432")));
    long registered =
        catalog.upsert(
            new EntityUpsert(
                EntityKind.DATABASE,
                "postgresql://registered:5432",
                null,
                null,
                Map.of(),
                EntitySources.INTEGRATION));

    clock.advance(Duration.ofDays(90).minusSeconds(1));
    assertThat(sync.cleanupNow().entities()).isZero();
    clock.advance(Duration.ofSeconds(2));
    hello(7, "orders", 70, "new-host");
    EntityCatalog.Cleanup c = sync.cleanupNow();
    assertThat(catalog.find(host("old-host"))).isEmpty();
    assertThat(catalog.find(db("postgresql://old-db:5432"))).isEmpty();
    assertThat(catalog.find(db("postgresql://kept-db:5432"))).isPresent();
    assertThat(catalog.find(registered)).isPresent();
    assertThat(catalog.find(service(7))).isPresent();
    assertThat(catalog.find(inst(70))).isPresent();
    assertThat(catalog.find(host("new-host"))).isPresent();
    assertThat(catalog.targets(service(7), RelationKind.USES))
        .as("the aging uses relation of the kept database goes too")
        .isEmpty();
    assertThat(c.entities()).isEqualTo(2);
    List<Long> deleted = new ArrayList<>(catalog.drainWrites().entityDeletes());
    assertThat(deleted).containsExactlyInAnyOrder(host("old-host"), db("postgresql://old-db:5432"));
  }
}
