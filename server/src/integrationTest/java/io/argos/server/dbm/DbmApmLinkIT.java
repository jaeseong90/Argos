/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.DbTargets;
import io.argos.server.entity.HostNames;
import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.AgentTokens;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * The APM link of Database Monitoring with the real agent (ADR-0011 C-306, docs/21 §4): a
 * PostgreSQL 17 target registered through the API with its install SQL run by a superuser, two
 * shop-boot3 applications with the agent jar on that database ({@code SAMPLE_DB=postgres}), an
 * operator alias for the address the agents see (their loopback is their machine), the request
 * workload of both, then the link job ({@link DbmJobs#link()}).
 *
 * <ul>
 *   <li>T-SV-169: of the agents' statements whose db_target is the database (the statistics of
 *       {@code sql_stat_raw} of the run), at least 90 % link to a query signature of it. The {@code
 *       [c306-link-rate]} line (result XML system-out) gives the rate and the causes of the rest by
 *       name only, never a text.
 *   <li>T-SV-440 (T-SV-166 with two applications): a statement both applications run is one query
 *       whose detail, calling services list and each application's statement links name both.
 * </ul>
 *
 * Containers: the target PostgreSQL besides the server's own two; the two applications are child
 * JVMs of {@code -Dargos.test.shopBoot3Jar} with {@code -Dargos.test.agentJar}.
 */
@Tag("integration")
@Tag("req:C-306")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DbmApmLinkIT {

  // Official image, alpine variant, pinned by digest (the PostgreSQL collector IT's 17).
  private static final String IMAGE =
      "postgres:17-alpine"
          + "@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73";

  /** The share of statements that must link (docs/21 §4, ADR-0011 C-306). */
  static final double TARGET_RATE = 0.90;

  /** How long both applications run the request mix. */
  private static final Duration WORKLOAD = Duration.ofSeconds(75);

  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String SUPERUSER = "it_admin";
  private static final String MONITOR = "argos_monitor";
  private static final String APP_USER = "shop";
  private static final String ENV = "dbm-link";
  private static final List<String> APPS = List.of("dbm-link-a", "dbm-link-b");
  private static final HttpClient HTTP =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  @TempDir static Path work;

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static ApiTestClient admin;
  private static ApiTestClient viewer;
  private static PostgreSQLContainer pg;
  private static String superPassword;
  private static String monitorPassword;
  private static String appPassword;
  private static Instant started;
  private static String entityId;
  private static final Map<String, Integer> APP_IDS = new LinkedHashMap<>();
  private static final Map<String, String> APP_URLS = new LinkedHashMap<>();
  private static final List<Process> PROCESSES = new ArrayList<>();

  @BeforeAll
  static void start() throws Exception {
    for (String key : List.of("agentJar", "shopBoot3Jar")) {
      assertThat(jar(key))
          .as("-Dargos.test.%s (run through ./gradlew :server:integrationTest)", key)
          .isRegularFile();
    }
    IntegrationLogs.ensureLogPath();
    superPassword = password();
    monitorPassword = password();
    appPassword = password();
    pg =
        new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("shop")
            .withUsername(SUPERUSER)
            .withPassword(superPassword)
            .withCommand(
                "postgres",
                "-c",
                "fsync=off",
                "-c",
                "shared_preload_libraries=pg_stat_statements",
                "-c",
                "track_activity_query_size=4096")
            .withLabel("argos.it", "dbm-apm-link");
    pg.start();
    superuser(
        "CREATE ROLE " + APP_USER + " LOGIN PASSWORD '" + appPassword + "'",
        "ALTER DATABASE shop OWNER TO " + APP_USER,
        "GRANT ALL ON SCHEMA public TO " + APP_USER);

    env = ServerTestEnvironment.start();
    Path dir = Files.createDirectories(work.resolve("server"));
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    p.put("argos.integrations.driver-dir", Files.createDirectories(dir.resolve("d")).toString());
    p.put("argos.integrations.work-dir", dir.resolve("w").toString());
    server = ArgosTestServer.start(env, p);
    TestUsers users = new TestUsers(env);
    TestUsers.TestUser a = users.create(Role.ADMIN, o -> o.mustChangePassword(false));
    admin = server.client();
    assertThat(admin.login(a.username(), a.password()).status()).isEqualTo(200);
    TestUsers.TestUser v = users.create(Role.VIEWER, o -> o.mustChangePassword(false));
    viewer = server.client();
    assertThat(viewer.login(v.username(), v.password()).status()).isEqualTo(200);
    started = Instant.now().truncatedTo(ChronoUnit.SECONDS);
  }

  @AfterAll
  static void stop() throws Exception {
    try {
      for (Process process : PROCESSES) {
        stopProcess(process);
      }
      if (server != null) {
        server.close();
      }
    } finally {
      try {
        if (env != null) {
          env.close();
        }
      } finally {
        if (pg != null) {
          pg.stop();
        }
      }
    }
  }

  // --- the chain -----------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-SV-169a chain: the target registered through the API (install SQL as superuser) reports"
          + " pg_query_metrics ok before the applications start; two shop-boot3 with the agent"
          + " connect; an alias of the address the agents see makes both services use the target")
  void chain() throws Exception {
    ApiResponse install =
        admin.get(
            "/api/v1/admin/integrations/install-sql?vendor=postgresql&version=17&username="
                + MONITOR
                + "&databases=shop");
    assertThat(install.status()).as(install.body()).isEqualTo(200);
    for (JsonNode step : install.json().path("data").path("steps")) {
      String db = step.path("database").isString() ? step.path("database").asString() : "shop";
      try (Connection c = DriverManager.getConnection(url(db), SUPERUSER, superPassword);
          Statement st = c.createStatement()) {
        st.execute(step.path("sql").asString().replace("<password>", monitorPassword));
      }
    }
    Map<String, Object> items = new LinkedHashMap<>();
    items.put("pg_query_metrics", Map.of("enabled", true, "interval_seconds", 10));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("vendor", "postgresql");
    body.put("name", "dbm-apm-link");
    body.put("host", pg.getHost());
    body.put("port", pg.getMappedPort(5432));
    body.put("database", "shop");
    body.put("username", MONITOR);
    body.put("password", monitorPassword);
    body.put("tls_mode", "disable");
    body.put("items", items);
    ApiResponse created = admin.post("/api/v1/admin/integrations/targets", body);
    assertThat(created.status()).as(created.body()).isEqualTo(201);
    entityId = created.json().path("data").path("entity_id").asString();
    assertThat(entityId).matches("[0-9]{1,20}");
    // The first poll only sets the baseline: every statement of the applications is new after it
    // and counts (DeltaEngine, rows created after the previous poll).
    Awaitility.await()
        .atMost(120, TimeUnit.SECONDS)
        .pollInterval(2, TimeUnit.SECONDS)
        .until(() -> "ok".equals(itemStatus("pg_query_metrics")));

    for (String name : APPS) {
      int appId = provisionApp(name);
      APP_IDS.put(name, appId);
      APP_URLS.put(name, startApp(name, appId));
    }
    // One request each: the agents send their db_target with the first statistics.
    for (String url : APP_URLS.values()) {
      assertThat(httpStatus("GET", url + "/api/orders/1")).isEqualTo(200);
    }

    long target = Long.parseUnsignedLong(entityId);
    EntityRegistry registry = server.bean(EntityRegistry.class);
    int port = pg.getMappedPort(5432);
    String[] discovered = new String[1];
    Awaitility.await()
        .atMost(120, TimeUnit.SECONDS)
        .pollInterval(2, TimeUnit.SECONDS)
        .until(
            () -> {
              discovered[0] = discoveredKey(registry, target, port);
              return discovered[0] != null;
            });
    // The operator's step for a target the agents reach by another name (docs/21 §4): an alias.
    ApiResponse alias =
        admin.post(
            "/api/v1/admin/entities/" + entityId + "/aliases", Map.of("alias", discovered[0]));
    assertThat(alias.status()).as(alias.body()).isEqualTo(200);
    Awaitility.await()
        .atMost(60, TimeUnit.SECONDS)
        .pollInterval(1, TimeUnit.SECONDS)
        .until(() -> DbmJobs.relatedApps(registry, target).containsAll(APP_IDS.values()));
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-SV-169 link rate: after the request mix of both applications and the link job, at least"
          + " 90 % of the agents' statements whose db_target is the database link to one of its"
          + " query signatures; [c306-link-rate] gives the rate and the causes by name only")
  void linkRate() throws Exception {
    assertThat(entityId).as("chain() registered the target").isNotNull();
    runWorkload();
    // Two DBM polls (10 s) and one agent statistics window (10 s) after the last request.
    TimeUnit.SECONDS.sleep(25);
    long target = Long.parseUnsignedLong(entityId);
    Set<Long> dbIds = dbTargetIds(pg.getMappedPort(5432));
    assertThat(dbIds)
        .as("db_target dictionary rows of the applications for the target")
        .isNotEmpty();
    Set<AppSql> statements = awaitStableStatements(dbIds);
    assertThat(statements).as("agent statements of the run").isNotEmpty();
    DbmJobs jobs = server.bean(DbmJobs.class);
    DbmJobs.Linked result = jobs.link();
    assertThat(result.databases()).as(result.toString()).isPositive();

    Set<AppSql> linked = linkedStatements(target);
    Map<Long, DbText> dbTexts = dbTexts(target);
    Map<AppSql, AgentText> agentTexts = agentTexts(statements);
    int dialect = SqlSignatures.dialect(DatabaseIdentity.Vendor.POSTGRESQL);
    Map<String, Integer> causes = new TreeMap<>();
    int linkedCount = 0;
    for (AppSql s : statements) {
      if (linked.contains(s)) {
        linkedCount++;
      } else {
        causes.merge(cause(agentTexts.get(s), dbTexts, dialect), 1, Integer::sum);
      }
    }
    double rate = (double) linkedCount / statements.size();
    String line =
        String.format(
            Locale.ROOT,
            "[c306-link-rate] rate=%.3f linked=%d total=%d causes=%s",
            rate,
            linkedCount,
            statements.size(),
            causes.isEmpty()
                ? "none"
                : causes.entrySet().stream()
                    .map(e -> e.getKey() + ":" + e.getValue())
                    .collect(Collectors.joining(",")));
    System.out.println(line);
    assertThat(rate).as(line).isGreaterThanOrEqualTo(TARGET_RATE);
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-SV-440 two applications, one query (T-SV-166): a statement both run is one signature;"
          + " its query detail lists both services, the calling services list both with calls and"
          + " each application's dbm-links of its statement return the same signature")
  void twoApplicationsOneQuery() throws Exception {
    assertThat(entityId).as("chain() registered the target").isNotNull();
    long target = Long.parseUnsignedLong(entityId);
    Map<Long, Map<Integer, Long>> shared = sharedSignatures(target);
    assertThat(shared).as("signatures linked to both applications").isNotEmpty();
    long signature = shared.keySet().iterator().next();
    Map<Integer, Long> sqlIds = shared.get(signature);
    String sig = SqlSignatures.format(signature);
    String range =
        "from=" + started.minus(5, ChronoUnit.MINUTES) + "&to=" + Instant.now().plusSeconds(60);
    String base = "/api/v1/databases/" + entityId + "/dbm";

    JsonNode detail = data(base + "/queries/" + sig + "?" + range);
    Map<Integer, String> services = new HashMap<>();
    for (JsonNode s : detail.path("services")) {
      services.put(s.path("app_id").asInt(), s.path("sql_id").asString());
    }
    for (Map.Entry<Integer, Long> e : sqlIds.entrySet()) {
      assertThat(services).as(detail.path("services").toString()).containsKey(e.getKey());
      assertThat(services.get(e.getKey())).isEqualTo(Long.toUnsignedString(e.getValue()));
    }

    JsonNode calling = data(base + "/services?" + range);
    Map<Integer, JsonNode> byApp = new HashMap<>();
    for (JsonNode s : calling) {
      byApp.put(s.path("app_id").asInt(), s);
    }
    for (int app : APP_IDS.values()) {
      assertThat(byApp).as(calling.toString()).containsKey(app);
      JsonNode s = byApp.get(app);
      assertThat(s.path("relation_only").asBoolean()).as(s.toString()).isFalse();
      assertThat(s.path("queries").asInt()).as(s.toString()).isPositive();
      assertThat(s.path("calls").asLong()).as(s.toString()).isPositive();
    }

    Set<String> signatures = new HashSet<>();
    for (Map.Entry<Integer, Long> e : sqlIds.entrySet()) {
      JsonNode links =
          data(
              "/api/v1/apps/"
                  + e.getKey()
                  + "/sql/dbm-links?sql_ids="
                  + Long.toUnsignedString(e.getValue()));
      List<String> found = new ArrayList<>();
      for (JsonNode l : links) {
        if (entityId.equals(l.path("entity_id").asString())) {
          found.add(l.path("signature").asString());
        }
      }
      assertThat(found).as(links.toString()).containsExactly(sig);
      signatures.addAll(found);
    }
    assertThat(signatures).containsExactly(sig);
  }

  // --- workload ------------------------------------------------------------------------------

  /** The request mix of both applications for {@link #WORKLOAD}: the SQL paths of the catalog. */
  private static void runWorkload() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(APP_URLS.size());
    try {
      List<Future<Integer>> runs = new ArrayList<>();
      long deadline = System.nanoTime() + WORKLOAD.toNanos();
      for (String url : APP_URLS.values()) {
        runs.add(
            pool.submit(
                () -> {
                  int ok = 0;
                  for (int i = 0; System.nanoTime() < deadline; i++) {
                    ok += round(url, i);
                  }
                  return ok;
                }));
      }
      for (Future<Integer> run : runs) {
        assertThat(run.get(WORKLOAD.toSeconds() + 120, TimeUnit.SECONDS))
            .as("answered requests of one application")
            .isPositive();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  /** One round of the SQL entries of the shop catalog; the number of 2xx answers. */
  private static int round(String url, int i) {
    String[][] requests = {
      {"GET", "/api/orders/" + (1 + i % 50)},
      {"GET", "/api/orders?page=" + (i % 3)},
      {"GET", "/api/orders/" + (1 + i % 20) + "/items"},
      {"GET", "/api/slow?ms=20&sql=1"},
      {"POST", "/api/tx/commit"},
      {"POST", "/api/tx/rollback"},
      {"GET", "/api/stmt?q=kim"},
      {"GET", "/api/batch-insert"},
      {"GET", "/api/forward"},
      {"GET", "/api/async/executor?work=sql"},
    };
    int ok = 0;
    for (String[] r : requests) {
      int status = httpStatus(r[0], url + r[1]);
      if (status >= 200 && status < 300) {
        ok++;
      }
    }
    return ok;
  }

  // --- the measurement -----------------------------------------------------------------------

  /** One agent statement of one application. */
  record AppSql(int appId, long sqlId) {}

  /** The agent's dictionary text of a statement (null when the dictionary has none). */
  record AgentText(String text, boolean truncated) {}

  /** A query text of the database. */
  record DbText(long signature, String text, boolean truncated) {}

  /**
   * The dictionary ids of the applications' db_target texts that name the target (PostgreSQL at the
   * container's port; the loopback the agents write is their machine).
   */
  private static Set<Long> dbTargetIds(int port) throws SQLException {
    Set<Long> out = new HashSet<>();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT hash64, text FROM argos.dictionary WHERE kind = 'db_target'"
                    + " AND app_id = ANY (?)")) {
      ps.setArray(1, c.createArrayOf("integer", APP_IDS.values().toArray()));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          Optional<DbTargets.Target> t = DbTargets.parse(rs.getString(2), () -> "agent-machine");
          if (t.isPresent()
              && t.get().vendor() == DatabaseIdentity.Vendor.POSTGRESQL
              && t.get().port() == port) {
            out.add(rs.getLong(1));
          }
        }
      }
    }
    return out;
  }

  /**
   * The statements of the applications whose statistics of the run name the target, once two reads
   * five seconds apart agree.
   */
  private static Set<AppSql> awaitStableStatements(Set<Long> dbIds) throws InterruptedException {
    Set<AppSql> last = statements(dbIds);
    long deadline = System.nanoTime() + Duration.ofMinutes(2).toNanos();
    while (System.nanoTime() < deadline) {
      TimeUnit.SECONDS.sleep(5);
      Set<AppSql> now = statements(dbIds);
      if (!now.isEmpty() && now.equals(last)) {
        return now;
      }
      last = now;
    }
    return last;
  }

  private static Set<AppSql> statements(Set<Long> dbIds) {
    ClickHouseHttp ch = env.clickHouse(Account.READER);
    String apps =
        APP_IDS.values().stream().map(String::valueOf).collect(Collectors.joining(",", "(", ")"));
    String dbs = dbIds.stream().map(String::valueOf).collect(Collectors.joining(",", "(", ")"));
    Set<AppSql> out = new HashSet<>();
    for (List<String> row :
        ch.rows(
            "SELECT DISTINCT app_id, toInt64(sql_id) FROM argos.sql_stat_raw WHERE app_id IN "
                + apps
                + " AND toInt64(db_id) IN "
                + dbs
                + " AND ts >= toDateTime("
                + started.minus(1, ChronoUnit.MINUTES).getEpochSecond()
                + ")")) {
      out.add(new AppSql(Integer.parseInt(row.get(0)), Long.parseLong(row.get(1))));
    }
    return out;
  }

  /** The statements the link job linked to the target. */
  private static Set<AppSql> linkedStatements(long target) throws SQLException {
    Set<AppSql> out = new HashSet<>();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT DISTINCT app_id, sql_id FROM argos.dbm_apm_links WHERE entity_id = ?")) {
      ps.setLong(1, target);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new AppSql(rs.getInt(1), rs.getLong(2)));
        }
      }
    }
    return out;
  }

  /** The query texts the database side holds for the target. */
  private static Map<Long, DbText> dbTexts(long target) throws SQLException {
    Map<Long, DbText> out = new HashMap<>();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT query_signature, text, truncated FROM argos.dbm_query_text"
                    + " WHERE entity_id = ?")) {
      ps.setLong(1, target);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.put(rs.getLong(1), new DbText(rs.getLong(1), rs.getString(2), rs.getBoolean(3)));
        }
      }
    }
    return out;
  }

  /** The agents' dictionary texts of {@code statements}. */
  private static Map<AppSql, AgentText> agentTexts(Set<AppSql> statements) throws SQLException {
    Map<AppSql, AgentText> out = new HashMap<>();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT app_id, hash64, text, truncated FROM argos.dictionary WHERE kind = 'sql'"
                    + " AND app_id = ANY (?)")) {
      ps.setArray(1, c.createArrayOf("integer", APP_IDS.values().toArray()));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          AppSql key = new AppSql(rs.getInt(1), rs.getLong(2));
          if (statements.contains(key)) {
            out.put(key, new AgentText(rs.getString(3), rs.getBoolean(4)));
          }
        }
      }
    }
    return out;
  }

  /**
   * Why an agent statement did not link, by name only: {@code truncated} (the agent's or the
   * database's text was cut), {@code unparsed} (the signature reader could not read the agent's
   * text), {@code normalization_mismatch} (the database has a query of the same words whose
   * signature differs), {@code not_in_db_stats} (no such query in the database's statistics),
   * {@code other} (no dictionary text, or a known signature the job did not link).
   */
  static String cause(AgentText agent, Map<Long, DbText> dbTexts, int dialect) {
    if (agent == null || agent.text() == null) {
      return "other";
    }
    if (agent.truncated()) {
      return "truncated";
    }
    String text = SqlSignatures.signatureText(agent.text(), dialect);
    if (SqlSignatures.UNPARSED.equals(text)) {
      return "unparsed";
    }
    if (dbTexts.containsKey(SqlSignatures.signature(text))) {
      return "other";
    }
    String words = words(text);
    boolean truncatedPrefix = false;
    boolean sameWords = false;
    for (DbText db : dbTexts.values()) {
      String dbText = SqlSignatures.signatureText(db.text(), dialect);
      String dbWords = words(SqlSignatures.UNPARSED.equals(dbText) ? db.text() : dbText);
      if (dbWords.equals(words)) {
        sameWords = true;
      } else if (db.truncated() && !dbWords.isEmpty() && words.startsWith(dbWords)) {
        truncatedPrefix = true;
      }
    }
    if (sameWords) {
      return "normalization_mismatch";
    }
    return truncatedPrefix ? "truncated" : "not_in_db_stats";
  }

  /** The letters of a text (keywords and names), lower case: what normalization leaves alone. */
  static String words(String text) {
    return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z_]", "");
  }

  /** Signatures linked to every application, with each application's statement id. */
  private static Map<Long, Map<Integer, Long>> sharedSignatures(long target) throws SQLException {
    Map<Long, Map<Integer, Long>> bySignature = new LinkedHashMap<>();
    try (Connection c = env.connect(PgAccount.OWNER);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT query_signature, app_id, min(sql_id) FROM argos.dbm_apm_links"
                    + " WHERE entity_id = ? GROUP BY query_signature, app_id"
                    + " ORDER BY query_signature, app_id")) {
      ps.setLong(1, target);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          bySignature
              .computeIfAbsent(rs.getLong(1), k -> new LinkedHashMap<>())
              .put(rs.getInt(2), rs.getLong(3));
        }
      }
    }
    bySignature.values().removeIf(m -> !m.keySet().containsAll(APP_IDS.values()));
    return bySignature;
  }

  // --- the target and the entity catalog -----------------------------------------------------

  /** The status of one item of the target, as the monitoring API reports it. */
  private static String itemStatus(String item) {
    ApiResponse r = admin.get("/api/v1/databases/" + entityId + "/monitoring");
    if (r.status() != 200) {
      return "";
    }
    for (JsonNode instance : r.json().path("data").path("instances")) {
      for (JsonNode i : instance.path("items")) {
        if (item.equals(i.path("item").asString())) {
          return i.path("status").asString();
        }
      }
    }
    return "";
  }

  /**
   * The identity of the database the agents' db_target registered for the container's port (their
   * loopback is their machine's name), or null while there is none.
   */
  private static String discoveredKey(EntityRegistry registry, long target, int port) {
    for (long id : registry.matching(EntityKind.DATABASE, Map.of())) {
      if (id == target) {
        continue;
      }
      Optional<EntityView> view = registry.find(id);
      if (view.isEmpty()) {
        continue;
      }
      String key = view.get().identityKey();
      Optional<DbTargets.Target> t = DbTargets.ofIdentity(key);
      if (t.isPresent()
          && t.get().vendor() == DatabaseIdentity.Vendor.POSTGRESQL
          && t.get().port() == port
          && !HostNames.isLoopback(t.get().host())) {
        return key;
      }
    }
    return null;
  }

  // --- applications --------------------------------------------------------------------------

  /** The app row and an ACTIVE token, written to an owner-only file. */
  private static int provisionApp(String name) throws Exception {
    int appId;
    String token;
    try (Connection c = env.connect(PgAccount.APP)) {
      appId = AgentTokens.ensureApp(c, name, ENV);
      token = AgentTokens.issue(c, appId).token();
    }
    Path file = work.resolve(name + ".token");
    Files.writeString(file, token, StandardCharsets.UTF_8);
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
    return appId;
  }

  /** shop-boot3 with the real agent over TLS to the server's collector, on the target database. */
  private static String startApp(String name, int appId) throws Exception {
    int port = freePort();
    Path agentLogs = Files.createDirectories(work.resolve("agent-logs-" + name));
    Path tmp = Files.createDirectories(work.resolve("app-tmp-" + name));
    List<String> command = new ArrayList<>();
    command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
    command.add("-Xmx384m");
    command.add("-Djava.io.tmpdir=" + tmp);
    command.add("-javaagent:" + jar("agentJar"));
    command.add("-Dargos.server.address=localhost:" + server.collectorPort());
    command.add("-Dargos.server.tls.ca-file=" + env.collectorCaCertificate());
    command.add("-Dargos.server.token-file=" + work.resolve(name + ".token"));
    command.add("-Dargos.app.name=" + name);
    command.add("-Dargos.app.env=" + ENV);
    command.add("-Dargos.app.instance=" + name + "-1");
    command.add("-Dargos.log.dir=" + agentLogs);
    // The CPU guard that halves the sampling rate on few cores is off (development-only key).
    command.add("-Dargos.test.overhead-monitor=off");
    command.add("-jar");
    command.add(jar("shopBoot3Jar").toString());
    command.add("--server.port=" + port);
    command.add("--server.address=127.0.0.1");
    Path stdout = work.resolve("app-" + name + ".out");
    ProcessBuilder builder =
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(stdout.toFile());
    Map<String, String> environment = builder.environment();
    environment
        .keySet()
        .removeIf(
            k ->
                k.startsWith("ARGOS_")
                    || k.startsWith("SAMPLE_")
                    || k.equals("JAVA_TOOL_OPTIONS")
                    || k.equals("JDK_JAVA_OPTIONS"));
    environment.put("SAMPLE_DB", "postgres");
    environment.put(
        "SAMPLE_DB_URL", "jdbc:postgresql://localhost:" + pg.getMappedPort(5432) + "/shop");
    environment.put("SAMPLE_DB_USER", APP_USER);
    environment.put("SAMPLE_DB_PASSWORD", appPassword);
    Process process = builder.start();
    PROCESSES.add(process);
    String url = "http://127.0.0.1:" + port;
    Awaitility.await()
        .atMost(3, TimeUnit.MINUTES)
        .pollInterval(1, TimeUnit.SECONDS)
        .until(
            () -> {
              requireAlive(process, name, stdout);
              return httpStatus("GET", url + "/api/version") == 200;
            });
    Awaitility.await()
        .atMost(2, TimeUnit.MINUTES)
        .pollInterval(1, TimeUnit.SECONDS)
        .until(
            () -> {
              requireAlive(process, name, stdout);
              return instanceUp(appId, name + "-1");
            });
    return url;
  }

  private static boolean instanceUp(int appId, String instance) {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement(
                "SELECT count(*) FROM argos.instances WHERE app_id = ? AND name = ? AND status ="
                    + " 'UP'")) {
      ps.setInt(1, appId);
      ps.setString(2, instance);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getLong(1) > 0;
      }
    } catch (SQLException e) {
      return false;
    }
  }

  // --- helpers -------------------------------------------------------------------------------

  private static JsonNode data(String path) {
    ApiResponse r = viewer.get(path);
    assertThat(r.status()).as(path + " " + r.body()).isEqualTo(200);
    return r.json().path("data");
  }

  private static Path jar(String key) {
    String value = System.getProperty("argos.test." + key);
    return value == null ? work.resolve("missing-" + key) : Paths.get(value);
  }

  private static String password() {
    String alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    StringBuilder out = new StringBuilder("Ar9");
    for (int i = 0; i < 24; i++) {
      out.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
    }
    return out.toString();
  }

  private static String url(String db) {
    return "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/" + db;
  }

  private static void superuser(String... statements) throws SQLException {
    try (Connection c = DriverManager.getConnection(url("shop"), SUPERUSER, superPassword);
        Statement st = c.createStatement()) {
      for (String s : statements) {
        st.execute(s);
      }
    }
  }

  private static int httpStatus(String method, String url) {
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(url))
              .timeout(Duration.ofSeconds(30))
              .method(method, HttpRequest.BodyPublishers.noBody())
              .build();
      return HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    } catch (IOException e) {
      return -1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return -1;
    }
  }

  private static void requireAlive(Process p, String name, Path log) {
    if (!p.isAlive()) {
      throw new AssertionError(name + " exited with " + p.exitValue() + "; log " + log);
    }
  }

  private static void stopProcess(Process p) throws InterruptedException {
    if (p == null || !p.isAlive()) {
      return;
    }
    p.destroy();
    if (!p.waitFor(30, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      var unused = p.waitFor(10, TimeUnit.SECONDS);
    }
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }
}
