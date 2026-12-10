/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.entity.EntitySync;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.integrations.spi.TargetInfo;
import io.argos.server.integrations.spi.dbm.ActivitySnapshot;
import io.argos.server.integrations.spi.dbm.DbmSink;
import io.argos.server.integrations.spi.dbm.QueryStatPoll;
import io.argos.server.integrations.spi.dbm.QueryStatRow;
import io.argos.server.integrations.spi.dbm.SessionSample;
import io.argos.server.integrations.spi.dbm.SessionState;
import io.argos.server.integrations.spi.dbm.WaitGroup;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.storage.postgres.dbm.DbmRecommendationStore;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

/**
 * T-SEC-134, server part: the reads of the Database Monitoring area over several databases (docs/26
 * section 2.5 and SEC-134, ADR-0011 C-326) follow the database list's visibility (C-289) with real
 * login sessions on a real server: the status and change band, the load of the most loaded
 * databases, the live sessions (databases, root blockers, long running, idle in transaction), the
 * queries (flat, by database and grouped, with the totals and the other-queries row), the samples
 * view (rows, facets, totals) and the overview columns of the summary; one database's plan changes
 * and alert intervals answer 404 for a database the caller may not see, like an unknown id. A
 * hidden database is in no row, count, ranking, total or facet; naming it as a filter answers as
 * for an unknown id (nothing).
 *
 * <p>The seed is shared with the analysis reads of the same requirement (lane DB-ANALYSIS adds its
 * methods here: changes and events, comparison, recommendations): three monitored databases, {@link
 * #a1} and {@link #a2} assigned to the member's team, {@link #b} assigned to no team and carrying
 * the {@link #HIDDEN} sentinel in its name, statements, users and sessions. {@link #principals()}
 * and {@link #sees(String)} say who sees what; {@link #assertHidden(String, ApiResponse)} checks
 * one answer.
 */
@Tag("req:SEC-134")
@Tag("req:C-326")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DbmFleetVisibilitySecurityTest {

  static final String FLEET = "/api/v1/databases/dbm/fleet";
  static final String TEAMS = "/api/v1/admin/teams";
  private static final SecureRandom RANDOM = new SecureRandom();
  static final String SUFFIX = HexFormat.of().toHexDigits(RANDOM.nextInt());

  /** The sentinel of the hidden database: in its name, statements, users and session ids. */
  static final String HIDDEN = "ARGOSHIDDENDB" + SUFFIX;

  static ServerTestEnvironment env;
  static ArgosTestServer server;
  static ApiTestClient admin;

  /** A viewer of every application (sees every database). */
  static ApiTestClient all;

  /** A viewer of listed applications, member of the team of a1 and a2. */
  static ApiTestClient member;

  /** A viewer of listed applications, member of a team without databases. */
  static ApiTestClient outsider;

  static Db a1;
  static Db a2;
  static Db b;
  static Instant seededAt;
  private static final List<String> TEAM_IDS = new ArrayList<>();

  /** One monitored database: its entity id (unsigned decimal), name and target. */
  record Db(String id, String name, TargetInfo target) {}

  @BeforeAll
  static void start() throws Exception {
    env = SecuritySuiteAccess.environment();
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser adminUser = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    TestUsers.TestUser allUser = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    TestUsers.TestUser memberUser = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    TestUsers.TestUser outsiderUser = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    for (TestUsers.TestUser u : List.of(memberUser, outsiderUser)) {
      assertThat(pg("UPDATE argos.users SET app_scope = 'listed' WHERE id = ?", u.id()))
          .isEqualTo(1);
    }
    admin = session(adminUser);
    String team = team("dbm-134-t-" + SUFFIX, memberUser);
    team("dbm-134-u-" + SUFFIX, outsiderUser);

    a1 = database("dbm134-a1-" + SUFFIX);
    a2 = database("dbm134-a2-" + SUFFIX);
    b = database("dbm134-b-" + HIDDEN);
    ApiResponse assigned =
        admin.put(
            TEAMS + "/" + team + "/entities", Map.of("entity_ids", List.of(a1.id(), a2.id())));
    assertThat(assigned.status()).as(assigned.toString()).isEqualTo(200);
    server.bean(EntitySync.class).refreshContext();
    all = session(allUser);
    member = session(memberUser);
    outsider = session(outsiderUser);
    seed();
  }

  @AfterAll
  static void stop() throws Exception {
    if (admin != null) {
      for (String id : TEAM_IDS) {
        admin.delete(TEAMS + "/" + id);
      }
    }
    if (server != null) {
      server.close();
    }
  }

  // --- seed ----------------------------------------------------------------------------------

  static int pg(String sql, Object... args) throws Exception {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  static ApiTestClient session(TestUsers.TestUser user) {
    ApiTestClient client = server.client().newBrowser();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static String team(String name, TestUsers.TestUser memberUser) {
    ApiResponse created = admin.post(TEAMS, Map.of("name", name));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    String id = created.json().path("data").path("team").path("id").asString();
    TEAM_IDS.add(id);
    ApiResponse members =
        admin.put(
            TEAMS + "/" + id + "/members", Map.of("user_ids", List.of(memberUser.id().toString())));
    assertThat(members.status()).as(members.toString()).isEqualTo(200);
    return id;
  }

  /** A monitored PostgreSQL database entity (source integration). */
  private static Db database(String host) {
    DatabaseIdentity.Vendor vendor = DatabaseIdentity.Vendor.POSTGRESQL;
    String key = DatabaseIdentity.key(vendor, host, vendor.defaultPort(), null);
    long id =
        server
            .bean(EntityRegistry.class)
            .upsert(
                new EntityUpsert(EntityKind.DATABASE, key, host, "prod", Map.of(), "integration"));
    return new Db(
        Long.toUnsignedString(id),
        host,
        new TargetInfo(UUID.randomUUID(), host, vendor, id, key, "shop"));
  }

  private static SessionSample session(
      Db db, String id, Instant at, long statementSeconds, List<String> blockedBy, String text) {
    boolean hidden = b.equals(db);
    return new SessionSample(
        hidden ? id + "-" + HIDDEN : id,
        "shop",
        hidden ? "user-" + HIDDEN : "app",
        hidden ? "app-" + HIDDEN : "shop-api",
        hidden ? "client-" + HIDDEN : "10.0.0.1",
        SessionState.ACTIVE,
        false,
        blockedBy.isEmpty() ? WaitGroup.CPU : WaitGroup.LOCK,
        blockedBy.isEmpty() ? null : "Lock:transactionid",
        at.minusSeconds(statementSeconds + 30),
        at.minusSeconds(statementSeconds),
        at.minusSeconds(statementSeconds),
        "src-" + id,
        text,
        false,
        blockedBy);
  }

  /**
   * Each database: one snapshot with a blocker (2 waits on 1) and a 45 s statement; query stats.
   */
  private static void seed() {
    DbmSink sink = server.bean(DbmSink.class);
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    seededAt = now.minusSeconds(20);
    for (Db db : List.of(a1, a2, b)) {
      String tag = b.equals(db) ? HIDDEN : db.name();
      String update = "UPDATE accounts SET v = 1 WHERE note = '" + tag + "'";
      String select = "SELECT * FROM orders_" + (b.equals(db) ? "hidden" : "seen") + " WHERE k = 2";
      String blocker = b.equals(db) ? "1-" + HIDDEN : "1";
      sink.activity(
          db.target(),
          new ActivitySnapshot(
              seededAt,
              List.of(
                  session(db, "1", seededAt, 45, List.of(), update),
                  session(db, "2", seededAt, 12, List.of(blocker), update),
                  session(db, "3", seededAt, 2, List.of(), select)),
              false));
      Instant t1 = now.minusSeconds(240);
      sink.queryStats(
          db.target(),
          new QueryStatPoll(
              t1,
              null,
              List.of(
                  new QueryStatRow(
                      "q1", "shop", "app", update, false, null, 0, 0, 0, 0L, Map.of(), null),
                  new QueryStatRow(
                      "q2", "shop", "app", select, false, null, 0, 0, 0, 0L, Map.of(), null)),
              false));
      sink.queryStats(
          db.target(),
          new QueryStatPoll(
              t1.plusSeconds(60),
              null,
              List.of(
                  new QueryStatRow(
                      "q1", "shop", "app", null, false, null, 10, 900, 10, 0L, Map.of(), null),
                  new QueryStatRow(
                      "q2", "shop", "app", null, false, null, 5, 50, 5, 0L, Map.of(), null)),
              false));
    }
    // Wait until the stored data answers for the hidden database too (admin sees all).
    Awaitility.await()
        .atMost(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .until(
            () -> {
              JsonNode live =
                  admin.get(FLEET + "/live?" + liveAt() + "&db=" + scopeIds()).json().path("data");
              JsonNode q =
                  admin
                      .get(FLEET + "/queries?split=db&db=" + scopeIds() + "&" + range())
                      .json()
                      .path("data");
              return live.path("databases").size() == 3
                  && live.path("root_blockers").size() == 3
                  && q.path("rows").toString().contains(HIDDEN);
            });
  }

  // --- who sees what -------------------------------------------------------------------------

  /** The three seeded databases as a db filter. */
  static String scopeIds() {
    return a1.id() + "," + a2.id() + "," + b.id();
  }

  /** The live reads at the seeded snapshots (a fixed time, so the test does not race the clock). */
  static String liveAt() {
    return "at=" + seededAt.plusSeconds(5);
  }

  /** Two minutes around the seeded snapshots. */
  static String sampleRange() {
    return "from=" + seededAt.minusSeconds(60) + "&to=" + seededAt.plusSeconds(60);
  }

  static String range() {
    Instant now = Instant.now();
    return "from=" + now.minus(Duration.ofHours(1)) + "&to=" + now.plusSeconds(60);
  }

  /** The principals of the matrix: administrator, all applications, team member, outsider. */
  static Map<String, ApiTestClient> principals() {
    Map<String, ApiTestClient> m = new LinkedHashMap<>();
    m.put("administrator", admin);
    m.put("all applications", all);
    m.put("assigned team", member);
    m.put("team without databases", outsider);
    return m;
  }

  /** The seeded databases a principal sees. */
  static Set<String> sees(String principal) {
    return switch (principal) {
      case "administrator", "all applications" -> Set.of(a1.id(), a2.id(), b.id());
      case "assigned team" -> Set.of(a1.id(), a2.id());
      default -> Set.of();
    };
  }

  /** The answer leaks nothing of the hidden database (name, statements, users, sessions, id). */
  static void assertHidden(String what, ApiResponse r) {
    assertThat(r.status()).as(what + " " + r).isEqualTo(200);
    assertThat(r.body()).as(what).doesNotContain(HIDDEN).doesNotContain("\"" + b.id() + "\"");
  }

  private static Set<String> ids(JsonNode list, String field) {
    Set<String> out = new LinkedHashSet<>();
    for (JsonNode n : list) {
      JsonNode v = n.path(field);
      if (v.isString() && !v.asString().isEmpty()) {
        out.add(v.asString());
      }
    }
    return out;
  }

  // --- tests ---------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SEC-134a status, live sessions, queries and samples of several databases: each principal"
          + " sees exactly the seeded databases it may see; a hidden database is in no row, count,"
          + " blocker list, total, facet or other-queries row (real login sessions)")
  void fleetReadsFollowVisibility() {
    for (Map.Entry<String, ApiTestClient> e : principals().entrySet()) {
      String who = e.getKey();
      ApiTestClient c = e.getValue();
      Set<String> expected = sees(who);
      boolean hides = !expected.contains(b.id());
      String scope = "db=" + scopeIds();

      ApiResponse status = c.get(FLEET + "/status?" + scope);
      assertThat(status.status()).as(who + " status " + status).isEqualTo(200);
      assertThat(status.json().path("data").path("monitored").asInt())
          .as(who + " monitored")
          .isEqualTo(expected.size());

      ApiResponse live = c.get(FLEET + "/live?" + liveAt() + "&" + scope);
      assertThat(live.status()).as(who + " live " + live).isEqualTo(200);
      JsonNode ld = live.json().path("data");
      assertThat(ids(ld.path("databases"), "entity_id")).as(who + " live").isEqualTo(expected);
      assertThat(ids(ld.path("root_blockers"), "entity_id"))
          .as(who + " blockers")
          .isEqualTo(expected);
      assertThat(ids(ld.path("long_running"), "entity_id"))
          .as(who + " long running")
          .isSubsetOf(expected);

      ApiResponse split = c.get(FLEET + "/queries?split=db&" + scope + "&" + range());
      assertThat(split.status()).as(who + " queries " + split).isEqualTo(200);
      JsonNode qd = split.json().path("data");
      assertThat(ids(qd.path("rows"), "entity_id")).as(who + " query rows").isEqualTo(expected);
      // Totals: 950 ms per database seen, nothing of the hidden one.
      assertThat(qd.path("total_time_ms").asDouble())
          .as(who + " total time")
          .isEqualTo(950.0 * expected.size());
      assertThat(qd.path("databases").asInt()).as(who + " databases").isEqualTo(expected.size());

      ApiResponse grouped = c.get(FLEET + "/queries?group=db&" + scope + "&" + range());
      assertThat(grouped.status()).as(who + " grouped " + grouped).isEqualTo(200);
      assertThat(grouped.json().path("data").path("groups").size())
          .as(who + " groups")
          .isEqualTo(expected.size());

      ApiResponse samples = c.get(FLEET + "/samples?" + scope + "&" + sampleRange());
      assertThat(samples.status()).as(who + " samples " + samples).isEqualTo(200);
      JsonNode sd = samples.json().path("data");
      assertThat(sd.path("total").asLong())
          .as(who + " sample total")
          .isEqualTo(3L * expected.size());
      assertThat(ids(sd.path("facets").path("db"), "value"))
          .as(who + " db facet")
          .isEqualTo(expected);
      assertThat(ids(sd.path("samples"), "entity_id")).as(who + " sample rows").isEqualTo(expected);

      ApiResponse load = c.get(FLEET + "/load?" + scope + "&" + range());
      assertThat(load.status()).as(who + " load " + load).isEqualTo(200);
      assertThat(ids(load.json().path("data").path("databases"), "entity_id"))
          .as(who + " load")
          .isSubsetOf(expected);

      if (hides) {
        for (ApiResponse r : List.of(status, live, split, grouped, samples, load)) {
          assertHidden(who, r);
        }
      } else {
        assertThat(split.body()).as(who + " sees the hidden database").contains(HIDDEN);
      }
    }
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SEC-134b naming a hidden database answers like an unknown one: the fleet reads with"
          + " db=<hidden> are empty, its plan changes and alert intervals are 404 with the body of"
          + " an unknown id, the summary leaves it out")
  void hiddenDatabaseAsFilter() {
    String unknown = "9223372036854770001";
    for (Map.Entry<String, ApiTestClient> e : principals().entrySet()) {
      String who = e.getKey();
      if (sees(who).contains(b.id())) {
        continue;
      }
      ApiTestClient c = e.getValue();
      for (String path :
          List.of(
              FLEET + "/status?db=" + b.id(),
              FLEET + "/live?" + liveAt() + "&db=" + b.id(),
              FLEET + "/queries?db=" + b.id() + "&" + range(),
              FLEET + "/load?db=" + b.id() + "&" + range(),
              FLEET + "/samples?db=" + b.id() + "&" + sampleRange())) {
        ApiResponse hidden = c.get(path);
        ApiResponse none = c.get(path.replace(b.id(), unknown));
        assertHidden(who + " " + path, hidden);
        assertThat(hidden.status()).isEqualTo(none.status());
        assertThat(emptiness(hidden.json().path("data")))
            .as(who + " " + path + " like an unknown id")
            .isEqualTo(emptiness(none.json().path("data")))
            .isEqualTo("0/0/0/0/0/0");
      }
      for (String tail : List.of("/dbm/plan-changes?" + range(), "/dbm/alert-bands?" + range())) {
        ApiResponse hidden = c.get("/api/v1/databases/" + b.id() + tail);
        ApiResponse none = c.get("/api/v1/databases/" + unknown + tail);
        assertThat(hidden.status()).as(who + " " + tail).isEqualTo(404);
        assertThat(none.status()).isEqualTo(404);
        assertThat(hidden.json().path("error").path("code").asString())
            .isEqualTo(none.json().path("error").path("code").asString());
        assertThat(hidden.body()).doesNotContain(HIDDEN);
      }
      ApiResponse summary =
          c.get("/api/v1/databases/dbm/summary?entity_ids=" + scopeIds() + "&" + range());
      if (summary.status() == 200) {
        assertThat(ids(summary.json().path("data"), "entity_id")).doesNotContain(b.id());
        assertHidden(who + " summary", summary);
      } else {
        assertThat(summary.status()).as(who + " summary " + summary).isIn(400, 404);
        assertThat(summary.body()).doesNotContain(HIDDEN);
      }
    }
  }

  // --- lane DB-ANALYSIS: changes and events, analysis, recommendations, one database's additions

  private static boolean analysisSeeded;

  /**
   * Each database: a role change, a setting change (the hidden one's value carries the sentinel)
   * and a stored long-running recommendation (the hidden one's schema and statement carry it).
   */
  private static synchronized void seedAnalysis() throws Exception {
    if (analysisSeeded) {
      return;
    }
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    DbmRecommendationStore store = server.bean(DbmRecommendationStore.class);
    for (Db db : List.of(a1, a2, b)) {
      boolean hidden = b.equals(db);
      long id = Long.parseUnsignedLong(db.id());
      assertThat(
              pg(
                  "INSERT INTO argos.dbm_events (entity_id, ts, type, from_role, to_role)"
                      + " VALUES (?, ?, 'role_change', 'primary', 'replica')",
                  id,
                  Timestamp.from(now.minusSeconds(300))))
          .isEqualTo(1);
      assertThat(
              pg(
                  "INSERT INTO argos.dbm_settings_history (entity_id, name, old_value, new_value,"
                      + " changed_at) VALUES (?, 'work_mem', '4MB', ?, ?)",
                  id,
                  hidden ? "v-" + HIDDEN : "64MB",
                  Timestamp.from(now.minusSeconds(240))))
          .isEqualTo(1);
      store.apply(
          id,
          List.of(
              new DbmRecommendationStore.Current(
                  "long_running",
                  "critical",
                  "session:1:" + (hidden ? HIDDEN : db.name()),
                  "shop",
                  hidden ? "s-" + HIDDEN : "public",
                  null,
                  null,
                  null,
                  null,
                  Map.<String, Object>of(
                      "max_seconds", 45, "session_id", hidden ? "1-" + HIDDEN : "1"))),
          now.minusSeconds(60));
    }
    analysisSeeded = true;
  }

  @Test
  @Order(20)
  @DisplayName(
      "T-SEC-134c changes and events, recommendations, day summary, period comparison and plan"
          + " changes of several databases: each principal gets exactly the seeded databases it may"
          + " see in rows, counts and totals; the hidden database's name, setting values, schema and"
          + " sessions appear nowhere (real login sessions)")
  void analysisReadsFollowVisibility() throws Exception {
    seedAnalysis();
    Instant now = Instant.now();
    String scope = "db=" + scopeIds();
    String hour = "from=" + now.minus(Duration.ofHours(1)) + "&to=" + now.plusSeconds(60);
    for (Map.Entry<String, ApiTestClient> e : principals().entrySet()) {
      String who = e.getKey();
      ApiTestClient c = e.getValue();
      Set<String> expected = sees(who);
      boolean hides = !expected.contains(b.id());

      ApiResponse events = c.get(FLEET + "/events?" + scope + "&" + hour);
      assertThat(events.status()).as(who + " events " + events).isEqualTo(200);
      JsonNode ed = events.json().path("data");
      assertThat(ids(ed.path("items"), "entity_id")).as(who + " event rows").isEqualTo(expected);
      assertThat(ed.path("databases").asInt())
          .as(who + " event databases")
          .isEqualTo(expected.size());
      long roleChanges = 0;
      long settingChanges = 0;
      for (JsonNode item : ed.path("items")) {
        roleChanges += "role_change".equals(item.path("type").asString()) ? 1 : 0;
        settingChanges += "setting_change".equals(item.path("type").asString()) ? 1 : 0;
      }
      assertThat(roleChanges).as(who + " role changes").isEqualTo(expected.size());
      assertThat(settingChanges).as(who + " setting changes").isEqualTo(expected.size());
      long densityTotal = 0;
      for (JsonNode bucket : ed.path("density")) {
        densityTotal += bucket.path("total").asLong();
      }
      assertThat(densityTotal).as(who + " density").isEqualTo(ed.path("total").asLong());

      ApiResponse recs = c.get(FLEET + "/recommendations?state=all&" + scope);
      assertThat(recs.status()).as(who + " recommendations " + recs).isEqualTo(200);
      JsonNode rd = recs.json().path("data");
      assertThat(ids(rd.path("items"), "entity_id")).as(who + " rec rows").isEqualTo(expected);
      assertThat(rd.path("evaluated").asInt()).as(who + " evaluated").isEqualTo(expected.size());
      assertThat(rd.path("databases").asInt())
          .as(who + " rec databases")
          .isEqualTo(expected.size());

      ApiResponse day = c.get(FLEET + "/analysis/day?" + scope + "&" + hour);
      assertThat(day.status()).as(who + " day " + day).isEqualTo(200);
      assertThat(ids(day.json().path("data").path("databases"), "entity_id"))
          .as(who + " day databases")
          .isEqualTo(expected);
      assertThat(ids(day.json().path("data").path("series"), "entity_id"))
          .as(who + " day series")
          .isEqualTo(expected);

      String base =
          "&base_from="
              + now.minus(Duration.ofHours(2))
              + "&base_to="
              + now.minus(Duration.ofHours(1)).plusSeconds(60);
      ApiResponse compare = c.get(FLEET + "/analysis/compare?" + scope + "&" + hour + base);
      assertThat(compare.status()).as(who + " compare " + compare).isEqualTo(200);
      JsonNode cd = compare.json().path("data");
      assertThat(ids(cd.path("databases"), "entity_id")).as(who + " compare").isEqualTo(expected);
      assertThat(ids(cd.path("queries"), "entity_id"))
          .as(who + " compare queries")
          .isEqualTo(expected);
      assertThat(ids(cd.path("load"), "entity_id")).as(who + " compare load").isSubsetOf(expected);

      ApiResponse plans = c.get(FLEET + "/analysis/plan-changes?" + scope + "&" + hour);
      assertThat(plans.status()).as(who + " plan changes " + plans).isEqualTo(200);
      assertThat(ids(plans.json().path("data").path("items"), "entity_id"))
          .as(who + " plan changes")
          .isSubsetOf(expected);
      assertThat(plans.json().path("data").path("databases").asInt()).isEqualTo(expected.size());

      if (hides) {
        for (ApiResponse r : List.of(events, recs, day, compare, plans)) {
          assertHidden(who, r);
        }
      } else {
        assertThat(events.body()).as(who + " sees the hidden setting").contains(HIDDEN);
        assertThat(recs.body()).as(who + " sees the hidden schema").contains(HIDDEN);
      }
    }
  }

  @Test
  @Order(21)
  @DisplayName(
      "T-SEC-134d one database's analysis reads (stored recommendations, most blocked snapshot,"
          + " previous period, a query's blocking history, a session's neighbours, the calling"
          + " applications' JDBC pools) answer 404 for a hidden database exactly as for an unknown"
          + " id, and 200 for a database the caller may see; naming the hidden database in the"
          + " fleet analysis reads answers nothing")
  void analysisHiddenDatabase() throws Exception {
    seedAnalysis();
    String unknown = "9223372036854770001";
    Instant at = seededAt;
    String hour = "from=" + at.minusSeconds(1800) + "&to=" + at.plusSeconds(60);
    String sig = "0";
    List<String> tails =
        List.of(
            "/dbm/recommendations?state=all",
            "/dbm/activity/most-blocked?" + hour,
            "/dbm/queries/previous?" + hour,
            "/dbm/queries/" + sig + "/blocking?" + hour,
            "/dbm/sessions/1/around?at=" + at,
            "/dbm/services/jdbc?" + hour);
    for (Map.Entry<String, ApiTestClient> e : principals().entrySet()) {
      String who = e.getKey();
      ApiTestClient c = e.getValue();
      for (String tail : tails) {
        ApiResponse hidden = c.get("/api/v1/databases/" + b.id() + tail);
        ApiResponse none = c.get("/api/v1/databases/" + unknown + tail);
        assertThat(none.status()).as(who + " unknown " + tail + " " + none).isEqualTo(404);
        if (sees(who).contains(b.id())) {
          assertThat(hidden.status()).as(who + " " + tail + " " + hidden).isEqualTo(200);
        } else {
          assertThat(hidden.status()).as(who + " hidden " + tail + " " + hidden).isEqualTo(404);
          assertThat(hidden.json().path("error").path("code").asString())
              .isEqualTo(none.json().path("error").path("code").asString());
          assertThat(hidden.body()).doesNotContain(HIDDEN).doesNotContain(b.name());
        }
        if (sees(who).contains(a1.id())) {
          ApiResponse seen = c.get("/api/v1/databases/" + a1.id() + tail);
          assertThat(seen.status()).as(who + " a1 " + tail + " " + seen).isEqualTo(200);
          assertThat(seen.body()).doesNotContain(HIDDEN);
        }
      }
      if (sees(who).contains(b.id())) {
        continue;
      }
      Instant now = Instant.now();
      String range = "from=" + now.minus(Duration.ofHours(1)) + "&to=" + now.plusSeconds(60);
      for (String path :
          List.of(
              FLEET + "/events?db=" + b.id() + "&" + range,
              FLEET + "/recommendations?state=all&db=" + b.id(),
              FLEET + "/analysis/day?db=" + b.id() + "&" + range,
              FLEET + "/analysis/plan-changes?db=" + b.id() + "&" + range)) {
        ApiResponse r = c.get(path);
        assertHidden(who + " " + path, r);
        JsonNode d = r.json().path("data");
        // The day summary lists its databases; the other reads count them.
        JsonNode dbs = d.path("databases");
        int databases = dbs.isArray() ? dbs.size() : dbs.asInt();
        assertThat(d.path("items").size() + databases + d.path("series").size())
            .as(who + " " + path + " answers nothing")
            .isZero();
      }
    }
  }

  /**
   * What an answer counts, whichever read it is: monitored databases, live databases, query rows,
   * load series, sample total and query groups (the times of the answers differ per call).
   */
  private static String emptiness(JsonNode data) {
    return data.path("monitored").asInt()
        + "/"
        + data.path("databases").size()
        + "/"
        + data.path("rows").size()
        + "/"
        + data.path("root_blockers").size()
        + "/"
        + data.path("total").asLong()
        + "/"
        + data.path("groups").size();
  }
}
