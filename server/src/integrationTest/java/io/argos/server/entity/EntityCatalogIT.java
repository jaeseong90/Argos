/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.DictionaryEntry;
import io.argos.proto.v1.DictionaryKind;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.ingest.hash.Xxh3;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.AuditLog;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.auth.TestUsers.TestUser;
import io.argos.server.testing.fakeagent.AgentChannels;
import io.argos.server.testing.fakeagent.AgentClock;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.server.testing.fakeagent.FakeAgent;
import io.argos.server.testing.fakeagent.HelloResult;
import io.argos.server.testing.fakeagent.Records;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The entity catalog on the real server with real PostgreSQL 16 and ClickHouse (ADR-0011 C-288,
 * C-289, C-295 (1), C-301): protocol-level fake agents register services, instances and hosts
 * through their Hello and databases through their db_target dictionary entries; the API answers by
 * the visibility of real login sessions; the administration writes audit rows; the reconcile
 * backfills rows that existed before V028 and the clean-up removes what was not seen for 90 days.
 *
 * <ul>
 *   <li>T-SV-116: Hello and db_target to entities, relations and V028 rows; an instance that moves
 *       hosts; a loopback database resolved to the agent's machine.
 *   <li>T-SV-117: C-289 visibility of a listed viewer (lists, 404, relations) and the database
 *       assignment of a team (audit TEAM_ENTITIES_CHANGED, refusals, administrators only).
 *   <li>T-SV-118: the same database reached through two host names merged by an alias, its removal,
 *       and operator tags (audit ENTITY_ALIAS_ADDED/REMOVED, ENTITY_TAGS_CHANGED).
 *   <li>T-SV-119: the backfill of rows written before the catalog and the 90-day clean-up.
 * </ul>
 */
@Tag("integration")
@Tag("req:F-S05")
@Tag("req:SEC-50")
@Tag("req:SEC-80")
class EntityCatalogIT {

  private static final String ENTITIES = "/api/v1/entities";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static TestUsers users;
  private static ApiTestClient admin;
  private static String suffix;

  @BeforeAll
  static void start() {
    env = ServerTestEnvironment.start();
    server =
        ArgosTestServer.start(
            env,
            Map.of(
                "argos.ratelimit.login-per-ip-per-minute", "10000",
                "argos.ratelimit.api-per-user-per-second", "10000",
                "argos.ratelimit.api-burst-per-user", "10000"));
    users = new TestUsers(env);
    admin = login(users.create(Role.ADMIN));
    suffix = UUID.randomUUID().toString().substring(0, 8);
  }

  @AfterAll
  static void stop() {
    try {
      if (server != null) {
        server.close();
      }
    } finally {
      if (env != null) {
        env.close();
      }
    }
  }

  // --- helpers ---------------------------------------------------------------------------------

  private static ApiTestClient login(TestUser user) {
    ApiTestClient client = server.client();
    assertThat(client.login(user.username(), user.password()).status()).isEqualTo(200);
    return client;
  }

  private static AgentTokens.IssuedToken token(String app) throws Exception {
    try (Connection c = env.connect(PgAccount.APP)) {
      return AgentTokens.issue(c, AgentTokens.ensureApp(c, app, "prod"));
    }
  }

  private static FakeAgent agent(
      AgentTokens.IssuedToken token, String app, String instance, String host) {
    FakeAgent agent =
        FakeAgent.builder(
                AgentChannels.tls(
                    "localhost", server.collectorPort(), env.collectorCaCertificate()))
            .ownsChannel(true)
            .token(token.token())
            .appName(app)
            .instanceName(instance)
            .records(new Records(AgentClock.system(), 1, 1))
            .agentEpoch(System.nanoTime())
            .callDeadline(Duration.ofSeconds(30))
            .hello(h -> h.setHost(host))
            .build();
    HelloResult hello = agent.connect();
    assertThat(hello.accepted()).as(hello.toString()).isTrue();
    return agent;
  }

  private static void dbTargets(FakeAgent agent, String... texts) {
    List<DictionaryEntry> entries = new ArrayList<>();
    for (String t : texts) {
      entries.add(
          DictionaryEntry.newBuilder()
              .setKind(DictionaryKind.DB_TARGET)
              .setHash(Xxh3.hash64(t))
              .setText(t)
              .build());
    }
    agent.sendDictionaryEntries(entries);
  }

  private static EntityCatalog catalog() {
    return server.bean(EntityCatalog.class);
  }

  private static void flush() {
    server.bean(EntityWriter.class).flushNow();
  }

  private static String id(EntityKind kind, String key) {
    return EntityIds.format(EntityIds.of(kind, key));
  }

  private static String serviceId(int appId) {
    return EntityIds.format(EntityDiscovery.serviceId(appId));
  }

  private static void awaitEntity(String id) {
    Awaitility.await()
        .atMost(15, TimeUnit.SECONDS)
        .until(() -> catalog().find(EntityIds.parse(id)).isPresent());
  }

  private static List<String> ids(ApiResponse list) {
    assertThat(list.status()).as(list.toString()).isEqualTo(200);
    List<String> out = new ArrayList<>();
    for (JsonNode n : list.json().path("data")) {
      out.add(n.path("id").asString());
    }
    return out;
  }

  private static List<String> relations(ApiTestClient client, String id) {
    ApiResponse r = client.get(ENTITIES + "/" + id + "/relations");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    List<String> out = new ArrayList<>();
    for (JsonNode n : r.json().path("data")) {
      out.add(
          n.path("relation").asString()
              + ":"
              + n.path("direction").asString()
              + ":"
              + n.path("entity").path("id").asString());
    }
    return out;
  }

  private static long pgCount(String sql, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static String encode(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  // --- T-SV-116 --------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-116 a Hello registers service, instance and host, db_target entries databases with"
          + " uses (loopback on the agent's machine), all written to V028; the instance moving"
          + " hosts runs on the new host only")
  void helloAndDiscovery() throws Exception {
    String app = "ent-a-" + suffix;
    AgentTokens.IssuedToken token = token(app);
    String pg = "postgresql://pg-a-" + suffix + ".example:5432";
    try (FakeAgent a = agent(token, app, "a-1", "App-A-" + suffix + ".Example.")) {
      String host = "app-a-" + suffix + ".example";
      dbTargets(a, pg + "/orders", "mysql://localhost:3306/cache", "h2:mem:test");
      String instance = EntityIds.format(EntityDiscovery.instanceId(a.instanceId()));
      String svc = serviceId(token.appId());
      String loopback = id(EntityKind.DATABASE, "mysql://" + host + ":3306");
      awaitEntity(id(EntityKind.DATABASE, pg));
      awaitEntity(loopback);

      assertThat(relations(admin, svc))
          .contains(
              "uses:out:" + id(EntityKind.DATABASE, pg),
              "uses:out:" + loopback,
              "instance_of:in:" + instance);
      assertThat(relations(admin, instance))
          .contains("runs_on:out:" + id(EntityKind.HOST, host), "instance_of:out:" + svc);
      JsonNode detail = admin.get(ENTITIES + "/" + instance).json().path("data");
      assertThat(detail.path("kind").asString()).isEqualTo("instance");
      assertThat(detail.path("tags").path("service").asString()).isEqualTo(app);
      assertThat(detail.path("tags").path("host").asString()).isEqualTo(host);
      assertThat(detail.path("app_id").asInt()).isEqualTo(token.appId());
      JsonNode db = admin.get(ENTITIES + "/" + id(EntityKind.DATABASE, pg)).json().path("data");
      assertThat(db.path("tags").path("db_vendor").asString()).isEqualTo("postgresql");
      assertThat(db.path("identity_key").asString()).isEqualTo(pg);
      assertThat(db.path("sources").toString()).contains("discovery");
      assertThat(db.path("monitored").asBoolean()).isFalse();

      flush();
      assertThat(
              pgCount(
                  "SELECT count(*) FROM argos.entities WHERE entity_id = ? AND kind = 'database'",
                  EntityIds.parse(id(EntityKind.DATABASE, pg))))
          .isEqualTo(1);
      assertThat(
              pgCount(
                  "SELECT count(*) FROM argos.entity_relations WHERE from_id = ? AND rel = 'uses'",
                  EntityDiscovery.serviceId(token.appId())))
          .isEqualTo(2);
      assertThat(
              pgCount(
                  "SELECT count(*) FROM argos.entity_sources WHERE entity_id = ? AND source = 'agent'",
                  EntityDiscovery.instanceId(a.instanceId())))
          .isEqualTo(1);

      a.cancelSession();
    }
    // The same instance (configured name) starts on another machine.
    String moved = "app-a2-" + suffix + ".example";
    try (FakeAgent again = agent(token, app, "a-1", moved)) {
      String instance = EntityIds.format(EntityDiscovery.instanceId(again.instanceId()));
      Awaitility.await()
          .atMost(15, TimeUnit.SECONDS)
          .until(
              () ->
                  relations(admin, instance).contains("runs_on:out:" + id(EntityKind.HOST, moved)));
      assertThat(relations(admin, instance))
          .filteredOn(r -> r.startsWith("runs_on"))
          .containsExactly("runs_on:out:" + id(EntityKind.HOST, moved));
      again.cancelSession();
    }
    ApiResponse page = admin.get(ENTITIES + "?kind=host&q=" + encode("app-a") + "&limit=1");
    assertThat(ids(page)).hasSize(1);
    String cursor = page.json().path("meta").path("next_cursor").asString();
    assertThat(cursor).isNotBlank();
    assertThat(
            ids(
                admin.get(
                    ENTITIES + "?kind=host&q=" + encode("app-a") + "&limit=1&cursor=" + cursor)))
        .hasSize(1)
        .doesNotContainAnyElementsOf(ids(page));
    assertThat(admin.get(ENTITIES + "?kind=server").status()).isEqualTo(400);
    assertThat(admin.get(ENTITIES + "?tag=" + encode("bad")).status()).isEqualTo(400);
    assertThat(admin.get(ENTITIES + "?limit=201").status()).isEqualTo(400);
    assertThat(admin.get(ENTITIES + "/not-a-number").status()).isEqualTo(400);
    assertThat(admin.get(ENTITIES + "/12345").status()).isEqualTo(404);
  }

  // --- T-SV-117 --------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-117 a listed viewer sees its application's entities and the databases they use or"
          + " that its team is assigned (audited), never the others (404, filtered lists and"
          + " relations); only administrators assign")
  void visibilityAndTeamAssignment() throws Exception {
    String appA = "vis-a-" + suffix;
    String appB = "vis-b-" + suffix;
    AgentTokens.IssuedToken ta = token(appA);
    AgentTokens.IssuedToken tb = token(appB);
    String dbA = "postgresql://vis-db-a-" + suffix + ":5432";
    String dbB = "postgresql://vis-db-b-" + suffix + ":5432";
    try (FakeAgent a = agent(ta, appA, "va-1", "vis-host-a-" + suffix);
        FakeAgent b = agent(tb, appB, "vb-1", "vis-host-b-" + suffix)) {
      dbTargets(a, dbA + "/x");
      dbTargets(b, dbB + "/y");
      awaitEntity(id(EntityKind.DATABASE, dbA));
      awaitEntity(id(EntityKind.DATABASE, dbB));

      TestUser viewerUser = users.create(Role.VIEWER);
      ApiResponse patched =
          admin.patch(
              "/api/v1/admin/users/" + viewerUser.id(),
              Map.of(
                  "app_access",
                  Map.of("scope", "listed", "apps", List.of(ta.appId()), "groups", List.of())));
      assertThat(patched.status()).as(patched.toString()).isEqualTo(200);
      ApiTestClient viewer = login(viewerUser);

      List<String> seen = ids(viewer.get(ENTITIES + "?q=" + encode(suffix) + "&limit=200"));
      assertThat(seen)
          .contains(serviceId(ta.appId()), id(EntityKind.DATABASE, dbA))
          .doesNotContain(serviceId(tb.appId()), id(EntityKind.DATABASE, dbB));
      ApiResponse hidden = viewer.get(ENTITIES + "/" + id(EntityKind.DATABASE, dbB));
      assertThat(hidden.status()).isEqualTo(404);
      assertThat(viewer.get(ENTITIES + "/" + serviceId(tb.appId()) + "/relations").status())
          .isEqualTo(404);
      assertThat(relations(viewer, id(EntityKind.DATABASE, dbA)))
          .containsExactly("uses:in:" + serviceId(ta.appId()));

      // The database of B is assigned to a team the viewer belongs to.
      ApiResponse team = admin.post("/api/v1/admin/teams", Map.of("name", "dba-" + suffix));
      assertThat(team.status()).as(team.toString()).isEqualTo(201);
      String teamId = team.json().path("data").path("team").path("id").asString();
      assertThat(
              admin
                  .put(
                      "/api/v1/admin/teams/" + teamId + "/members",
                      Map.of("user_ids", List.of(viewerUser.id().toString())))
                  .status())
          .isEqualTo(200);
      viewer = login(viewerUser);
      // Team membership reaches the catalog with its next context load (at most 15 s): now.
      server.bean(EntitySync.class).refreshContext();
      String path = "/api/v1/admin/teams/" + teamId + "/entities";
      ApiResponse notDb = admin.put(path, Map.of("entity_ids", List.of(serviceId(tb.appId()))));
      assertThat(notDb.status()).isEqualTo(400);
      assertThat(notDb.body()).contains("not_database");
      assertThat(admin.put(path, Map.of("entity_ids", List.of("999"))).status()).isEqualTo(400);
      assertThat(viewer.put(path, Map.of("entity_ids", List.of())).status()).isEqualTo(403);
      ApiResponse assigned =
          admin.put(path, Map.of("entity_ids", List.of(id(EntityKind.DATABASE, dbB))));
      assertThat(assigned.status()).as(assigned.toString()).isEqualTo(200);
      assertThat(ids(admin.get(path))).containsExactly(id(EntityKind.DATABASE, dbB));
      assertThat(
              AuditLog.rows(env, "TEAM_ENTITIES_CHANGED").stream()
                  .filter(r -> teamId.equals(r.targetId())))
          .singleElement()
          .satisfies(r -> assertThat(r.after()).contains(id(EntityKind.DATABASE, dbB)));
      assertThat(
              pgCount(
                  "SELECT count(*) FROM argos.team_entities WHERE team_id = ?",
                  UUID.fromString(teamId)))
          .isEqualTo(1);

      ApiResponse now = viewer.get(ENTITIES + "/" + id(EntityKind.DATABASE, dbB));
      assertThat(now.status()).as(now.toString()).isEqualTo(200);
      assertThat(now.json().path("data").path("tags").path("team").asString())
          .isEqualTo("dba-" + suffix);
      assertThat(now.json().path("data").path("assigned_teams").toString()).contains(teamId);
      assertThat(relations(viewer, id(EntityKind.DATABASE, dbB)))
          .as("the using service of B stays hidden")
          .isEmpty();
      assertThat(ids(viewer.get(ENTITIES + "?kind=database&tag=" + encode("team:dba-" + suffix))))
          .containsExactly(id(EntityKind.DATABASE, dbB));
      // Database rows carry the services that use them, as the viewer sees them.
      for (JsonNode row :
          viewer.get(ENTITIES + "?kind=database&q=" + encode(suffix)).json().path("data")) {
        if (row.path("id").asString().equals(id(EntityKind.DATABASE, dbA))) {
          assertThat(row.path("used_by_count").asInt()).isEqualTo(1);
          assertThat(row.path("used_by").path(0).path("app_id").asInt()).isEqualTo(ta.appId());
        } else if (row.path("id").asString().equals(id(EntityKind.DATABASE, dbB))) {
          assertThat(row.path("used_by_count").asInt()).as("service B is hidden").isZero();
        }
      }
      assertThat(ids(viewer.get(ENTITIES + "?kind=database&team=mine")))
          .containsExactly(id(EntityKind.DATABASE, dbB));
      assertThat(ids(admin.get(ENTITIES + "?kind=database&team=" + teamId)))
          .containsExactly(id(EntityKind.DATABASE, dbB));
      assertThat(admin.get(ENTITIES + "?team=nope").status()).isEqualTo(400);
      a.cancelSession();
      b.cancelSession();
    }
  }

  // --- T-SV-118 --------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-118 one database reached through two host names is merged by an alias (relations"
          + " move, audit), the alias resolves later targets, removal restores separate"
          + " discovery; operator tags are validated and audited")
  void aliasesAndTags() throws Exception {
    String appC = "al-c-" + suffix;
    String appD = "al-d-" + suffix;
    AgentTokens.IssuedToken tc = token(appC);
    AgentTokens.IssuedToken td = token(appD);
    String first = "postgresql://al-db-" + suffix + ":5432";
    String second = "postgresql://al-db-" + suffix + ".corp.example:5432";
    String firstId = id(EntityKind.DATABASE, first);
    String secondId = id(EntityKind.DATABASE, second);
    try (FakeAgent c = agent(tc, appC, "c-1", "al-host-c-" + suffix);
        FakeAgent d = agent(td, appD, "d-1", "al-host-d-" + suffix)) {
      dbTargets(c, first + "/x");
      dbTargets(d, second + "/x");
      awaitEntity(firstId);
      awaitEntity(secondId);

      String aliases = "/api/v1/admin/entities/" + firstId + "/aliases";
      ApiResponse bad = admin.post(aliases, Map.of("alias", "postgresql://localhost:5432"));
      assertThat(bad.status()).isEqualTo(400);
      ApiResponse own = admin.post(aliases, Map.of("alias", first));
      assertThat(own.status()).isEqualTo(400);
      assertThat(own.body()).contains("same_as_identity");
      ApiResponse added =
          admin.post(
              aliases,
              Map.of(
                  "alias",
                  second.toUpperCase(java.util.Locale.ROOT).replace("POSTGRESQL", "postgresql")));
      assertThat(added.status()).as(added.toString()).isEqualTo(200);
      assertThat(added.json().path("data").path("aliases").toString()).contains(second);
      assertThat(admin.get(ENTITIES + "/" + secondId).status()).isEqualTo(404);
      assertThat(relations(admin, firstId))
          .contains("uses:in:" + serviceId(tc.appId()), "uses:in:" + serviceId(td.appId()));
      assertThat(
              AuditLog.rows(env, "ENTITY_ALIAS_ADDED").stream()
                  .filter(r -> firstId.equals(r.targetId())))
          .singleElement()
          .satisfies(r -> assertThat(r.after()).contains(second).contains(secondId));
      flush();
      assertThat(
              pgCount(
                  "SELECT count(*) FROM argos.entities WHERE entity_id = ?",
                  EntityIds.parse(secondId)))
          .isZero();
      assertThat(
              pgCount(
                  "SELECT count(*) FROM argos.entity_aliases WHERE alias_key = ? AND source ="
                      + " 'admin'",
                  second))
          .isEqualTo(1);

      // A later target of the alias counts as the first database.
      dbTargets(d, second + "/other");
      Thread.sleep(500);
      assertThat(catalog().find(EntityIds.parse(secondId))).isEmpty();

      ApiResponse removed = admin.delete(aliases + "?alias=" + encode(second));
      assertThat(removed.status()).as(removed.toString()).isEqualTo(200);
      assertThat(
              AuditLog.rows(env, "ENTITY_ALIAS_REMOVED").stream()
                  .filter(r -> firstId.equals(r.targetId())))
          .hasSize(1);
      assertThat(admin.delete(aliases + "?alias=" + encode(second)).status()).isEqualTo(404);

      // Operator tags.
      String tags = "/api/v1/admin/entities/" + firstId + "/tags";
      ApiResponse reserved = admin.put(tags, Map.of("tags", Map.of("team", "x")));
      assertThat(reserved.status()).isEqualTo(400);
      assertThat(reserved.body()).contains("reserved_key");
      assertThat(admin.put(tags, Map.of("tags", Map.of("Bad", "x"))).status()).isEqualTo(400);
      ApiResponse set = admin.put(tags, Map.of("tags", Map.of("tier", "gold")));
      assertThat(set.status()).as(set.toString()).isEqualTo(200);
      assertThat(set.json().path("data").path("operator_tags").path("tier").asString())
          .isEqualTo("gold");
      assertThat(set.json().path("data").path("tags").path("tier").asString()).isEqualTo("gold");
      assertThat(ids(admin.get(ENTITIES + "?tag=" + encode("tier:gold")))).contains(firstId);
      assertThat(
              AuditLog.rows(env, "ENTITY_TAGS_CHANGED").stream()
                  .filter(r -> firstId.equals(r.targetId())))
          .singleElement()
          .satisfies(r -> assertThat(r.after()).contains("gold"));
      c.cancelSession();
      d.cancelSession();
    }
  }

  // --- T-SV-119 --------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "T-SV-119 the reconcile backfills applications, instances and db_target rows written"
          + " before the catalog with their last seen; the clean-up removes a host unseen for 90"
          + " days from memory and PostgreSQL")
  void backfillAndCleanup() throws Exception {
    String app = "bf-" + suffix;
    int appId;
    int instanceId;
    Instant seen = Instant.now().minus(Duration.ofDays(3)).truncatedTo(ChronoUnit.MILLIS);
    String target = "sqlserver://bf-db-" + suffix + ":1433/inv";
    try (Connection c = env.connect(PgAccount.APP)) {
      appId = AgentTokens.ensureApp(c, app, "prod");
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO argos.instances (app_id, name, host, first_seen_at, last_seen_at)"
                  + " VALUES (?, ?, ?, ?, ?) RETURNING id")) {
        ps.setInt(1, appId);
        ps.setString(2, "bf-1");
        ps.setString(3, "bf-host-" + suffix);
        ps.setTimestamp(4, Timestamp.from(seen));
        ps.setTimestamp(5, Timestamp.from(seen));
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          instanceId = rs.getInt(1);
        }
      }
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO argos.dictionary (app_id, kind, hash64, text, first_seen, last_seen)"
                  + " VALUES (?, 'db_target', ?, ?, ?, ?)")) {
        ps.setInt(1, appId);
        ps.setLong(2, Xxh3.hash64(target));
        ps.setString(3, target);
        ps.setTimestamp(4, Timestamp.from(seen));
        ps.setTimestamp(5, Timestamp.from(seen));
        ps.executeUpdate();
      }
      // A host entity of an agent that was last seen 91 days ago.
      long old = EntityIds.of(EntityKind.HOST, "gone-" + suffix);
      Timestamp t = Timestamp.from(Instant.now().minus(Duration.ofDays(91)));
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO argos.entities (entity_id, kind, identity_key, name, first_seen,"
                  + " last_seen) VALUES (?, 'host', ?, ?, ?, ?)")) {
        ps.setLong(1, old);
        ps.setString(2, "gone-" + suffix);
        ps.setString(3, "gone-" + suffix);
        ps.setTimestamp(4, t);
        ps.setTimestamp(5, t);
        ps.executeUpdate();
      }
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO argos.entity_sources (entity_id, source, first_seen, last_seen)"
                  + " VALUES (?, 'agent', ?, ?)")) {
        ps.setLong(1, old);
        ps.setTimestamp(2, t);
        ps.setTimestamp(3, t);
        ps.executeUpdate();
      }
    }
    EntitySync sync = server.bean(EntitySync.class);
    // The scheduled reconcile may be running: one run at a time, so try again.
    EntitySync.Result r = null;
    for (int i = 0; i < 20 && r == null; i++) {
      r = sync.reconcile(true).orElse(null);
      if (r == null) {
        TimeUnit.MILLISECONDS.sleep(500);
      }
    }
    assertThat(r).as("a reconcile ran").isNotNull();
    assertThat(r.services()).isPositive();
    long instance = EntityDiscovery.instanceId(instanceId);
    assertThat(catalog().find(instance).orElseThrow().lastSeen()).isEqualTo(seen);
    long db = EntityIds.of(EntityKind.DATABASE, "sqlserver://bf-db-" + suffix + ":1433");
    assertThat(
            catalog()
                .targets(
                    EntityDiscovery.serviceId(appId), io.argos.server.entity.api.RelationKind.USES))
        .contains(db);
    long gone = EntityIds.of(EntityKind.HOST, "gone-" + suffix);
    assertThat(catalog().find(gone)).as("loaded from PostgreSQL").isPresent();
    sync.cleanupNow();
    assertThat(catalog().find(gone)).isEmpty();
    flush();
    assertThat(pgCount("SELECT count(*) FROM argos.entities WHERE entity_id = ?", gone)).isZero();
    assertThat(pgCount("SELECT count(*) FROM argos.entities WHERE entity_id = ?", instance))
        .isEqualTo(1);
  }
}
