/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.reports;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.alert.channel.ChannelService;
import io.argos.server.alert.channel.WebhookSignature;
import io.argos.server.audit.Actor;
import io.argos.server.auth.Role;
import io.argos.server.config.IntegrationLogs;
import io.argos.server.report.ReportCleanupJob;
import io.argos.server.report.ReportScheduler;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import io.argos.server.testing.alert.FakeSmtpServer;
import io.argos.server.testing.alert.FakeWebhookReceiver;
import io.argos.server.testing.alert.TestMasterKey;
import io.argos.server.testing.alert.TestTls;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.fakeagent.TestCertificates;
import io.argos.server.testing.querydata.HandMadeRows;
import io.argos.server.testing.querydata.HandMadeRows.XlogRow;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Reports end to end on real PostgreSQL and ClickHouse (F-S12, ADR-0010 C-275): hand-made
 * transactions of yesterday in Asia/Seoul (the server's display time zone), alert transitions,
 * collection outages and a deploy marker → {@code POST /reports} (T-API-020a: exact local day
 * edges, KPIs and changes, hourly trend, top lists, alerts, deploys, the stored snapshot returned
 * unchanged), validation and roles (T-API-020b), all applications (T-API-020c), a schedule
 * delivered through a signed HTTPS webhook and an SMTP mail with escaped HTML once per period
 * (T-SV-061g), and the nightly clean-up (T-SV-061h).
 */
@Tag("integration")
@Tag("req:F-S12")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReportsIT {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final String BASE = "/api/v1/reports";

  static final int APP = 940;
  static final int OTHER_APP = 941;
  static final int INSTANCE = 9401;
  static final long SERVICE_SLOW = 0x7E40_0000_0000_0001L;
  static final long SERVICE_EDGE = 0x7E40_0000_0000_0002L;
  static final String SCRIPT_NAME = "GET /orders<script>alert(1)</script>";
  static final String SMTP_USER = "argos-reports";

  private static ServerTestEnvironment env;
  private static ArgosTestServer server;
  private static FakeWebhookReceiver receiver;
  private static FakeSmtpServer smtp;
  private static ApiTestClient viewer;
  private static ApiTestClient operator;
  private static LocalDate day;
  private static String createdReportId;

  @BeforeAll
  static void start() throws Exception {
    IntegrationLogs.ensureLogPath();
    env = ServerTestEnvironment.start();
    Path dir = Files.createTempDirectory("argos-reports-it");
    TestCertificates.TestPki pki = TestTls.pki(dir);
    SSLContext tls = TestTls.serverContext(pki);
    receiver = FakeWebhookReceiver.https(tls);
    String smtpPassword = "smtp-" + UUID.randomUUID();
    smtp = new FakeSmtpServer(true, tls, SMTP_USER, smtpPassword);
    Path passwordFile = Files.writeString(dir.resolve("smtp-password"), smtpPassword + "\n");
    TestMasterKey key = TestMasterKey.create(dir);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put(key.property(), key.file().toString());
    p.put("argos.server.timezone", "Asia/Seoul");
    p.put("argos.alert.webhook.allow-cidrs[0]", "127.0.0.1/32");
    p.put("argos.testing.alert-ca-file", pki.caCertificate().toString());
    p.put("argos.testing.notify-retry-delays", "100ms,100ms,100ms");
    p.put("argos.alert.smtp.host", "localhost");
    p.put("argos.alert.smtp.port", Integer.toString(smtp.port()));
    p.put("argos.alert.smtp.username", SMTP_USER);
    p.put("argos.alert.smtp.password-file", passwordFile.toString());
    p.put("argos.alert.smtp.from", "argos@example.test");
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    server = ArgosTestServer.start(env, p);
    viewer = login(Role.VIEWER);
    operator = login(Role.OPERATOR);
    day = LocalDate.now(SEOUL).minusDays(1);
    seed();
  }

  @AfterAll
  static void stop() {
    if (server != null) {
      server.close();
    }
    if (receiver != null) {
      receiver.close();
    }
    if (smtp != null) {
      smtp.close();
    }
    if (env != null) {
      env.close();
    }
  }

  private static ApiTestClient login(Role role) {
    TestUsers.TestUser user = new TestUsers(env).create(role, o -> o.mustChangePassword(false));
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  private static Instant local(LocalDate d, int hour, int minute, int second) {
    return ZonedDateTime.of(d, LocalTime.of(hour, minute, second), SEOUL).toInstant();
  }

  /**
   * Transactions of application 940 around the local day {@code day} (Asia/Seoul): 10 at 00:00:10
   * (1 error), 40 of the slow service at 12:00:30, 5 at 23:59:30; outside it 7 at the next day's
   * 00:00:10 and 4 at the previous day's 23:59:30 (the previous period). Application 941 has 3 at
   * 06:00. Alerts, outages and a deploy of the same day in PostgreSQL.
   */
  private static void seed() throws SQLException {
    try (Connection c = env.connect(PgAccount.APP)) {
      update(
          c,
          "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, 'c275-shop', 'prod',"
              + " TRUE)",
          APP);
      update(
          c,
          "INSERT INTO argos.apps (id, name, env, auto_register) VALUES (?, 'c275-pay', 'prod',"
              + " TRUE)",
          OTHER_APP);
      dictionary(c, APP, SERVICE_SLOW, SCRIPT_NAME);
      dictionary(c, APP, SERVICE_EDGE, "GET /edge");
    }
    List<XlogRow> rows = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      rows.add(
          XlogRow.at(APP, INSTANCE, local(day, 0, 0, 10).plusMillis(i))
              .service(SERVICE_EDGE)
              .elapsedMs(50)
              .error(i == 0));
    }
    for (int i = 0; i < 40; i++) {
      rows.add(
          XlogRow.at(APP, INSTANCE, local(day, 12, 0, 30).plusMillis(i))
              .service(SERVICE_SLOW)
              .elapsedMs(1_000 + i));
    }
    for (int i = 0; i < 5; i++) {
      rows.add(
          XlogRow.at(APP, INSTANCE, local(day, 23, 59, 30).plusMillis(i)).service(SERVICE_EDGE));
    }
    for (int i = 0; i < 7; i++) {
      rows.add(
          XlogRow.at(APP, INSTANCE, local(day.plusDays(1), 0, 0, 10).plusMillis(i))
              .service(SERVICE_EDGE));
    }
    for (int i = 0; i < 4; i++) {
      rows.add(
          XlogRow.at(APP, INSTANCE, local(day.minusDays(1), 23, 59, 30).plusMillis(i))
              .service(SERVICE_EDGE));
    }
    for (int i = 0; i < 3; i++) {
      rows.add(XlogRow.at(OTHER_APP, 9411, local(day, 6, 0, 0).plusMillis(i)));
    }
    HandMadeRows.of(env).xlog(rows);

    UUID rule = UUID.randomUUID();
    try (Connection owner = env.connect(PgAccount.OWNER)) {
      partition(owner, local(day.minusDays(1), 10, 0, 0));
      partition(owner, local(day, 0, 0, 0));
      partition(owner, local(day, 23, 0, 0));
    }
    try (Connection c = env.connect(PgAccount.APP)) {
      update(
          c,
          "INSERT INTO argos.alert_rules (id, app_id, env, name, enabled, spec) VALUES (?, ?,"
              + " 'prod', 'c275 error rate', TRUE, '{}'::jsonb)",
          rule,
          APP);
      alert(c, rule, "app", null, "OK", "FIRING", "warn", local(day.minusDays(1), 10, 0, 0));
      alert(c, rule, "app", null, "FIRING", "RESOLVED", "warn", local(day.minusDays(1), 10, 5, 0));
      alert(c, rule, "app", null, "OK", "FIRING", "warn", local(day, 2, 0, 0));
      alert(c, rule, "app", null, "FIRING", "ACKED", "warn", local(day, 2, 10, 0));
      alert(c, rule, "app", null, "ACKED", "RESOLVED", "warn", local(day, 2, 30, 0));
      alert(c, rule, "instance", INSTANCE, "OK", "FIRING", "critical", local(day, 20, 0, 0));
      // Collection outage of the instance: 03:00 to 03:30 (30 minutes).
      event(
          c,
          APP,
          INSTANCE,
          "state",
          local(day, 3, 0, 0),
          "{\"to\":\"DOWN\",\"reason\":\"session_lost\"}");
      event(c, APP, INSTANCE, "state", local(day, 3, 30, 0), "{\"to\":\"UP\"}");
      event(c, APP, null, "deploy", local(day, 10, 0, 0), null);
    }
  }

  private static void partition(Connection owner, Instant at) throws SQLException {
    ZonedDateTime month =
        at.atZone(ZoneOffset.UTC).withDayOfMonth(1).toLocalDate().atStartOfDay(ZoneOffset.UTC);
    String name =
        "alert_events_p" + month.format(DateTimeFormatter.ofPattern("yyyyMM", Locale.ROOT));
    try (PreparedStatement ps =
        owner.prepareStatement("SELECT to_regclass('argos." + name + "') IS NULL")) {
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        if (!rs.getBoolean(1)) {
          return;
        }
      }
    }
    try (PreparedStatement ps =
        owner.prepareStatement(
            "CREATE TABLE argos."
                + name
                + " PARTITION OF argos.alert_events FOR VALUES FROM ('"
                + month.toInstant()
                + "') TO ('"
                + month.plusMonths(1).toInstant()
                + "')")) {
      ps.execute();
    }
  }

  private static void alert(
      Connection c,
      UUID rule,
      String targetKind,
      Integer targetId,
      String from,
      String to,
      String severity,
      Instant ts)
      throws SQLException {
    update(
        c,
        "INSERT INTO argos.alert_events (id, rule_id, app_id, env, target_kind, target_id,"
            + " target_name, from_state, to_state, severity, ts) VALUES (?, ?, ?, 'prod', ?, ?,"
            + " NULL, ?, ?, ?, ?)",
        UUID.randomUUID(),
        rule,
        APP,
        targetKind,
        targetId == null ? null : (long) targetId,
        from,
        to,
        severity,
        Timestamp.from(ts));
  }

  private static void event(
      Connection c, int app, Integer instance, String type, Instant ts, String detail)
      throws SQLException {
    update(
        c,
        "INSERT INTO argos.events (id, app_id, env, instance_id, type, title, detail, version, ts)"
            + " VALUES (?, ?, 'prod', ?, ?, ?, CAST(? AS jsonb), ?, ?)",
        UUID.randomUUID(),
        app,
        instance,
        type,
        "deploy".equals(type) ? "release <b>2</b>" : null,
        detail,
        "deploy".equals(type) ? "2.0.1" : null,
        Timestamp.from(ts));
  }

  private static void dictionary(Connection c, int app, long hash, String text)
      throws SQLException {
    update(
        c,
        "INSERT INTO argos.dictionary (app_id, kind, hash64, text) VALUES (?,"
            + " 'service'::argos.dict_kind, ?, ?) ON CONFLICT DO NOTHING",
        app,
        hash,
        text);
  }

  private static void update(Connection c, String sql, Object... values) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        ps.setObject(i + 1, values[i]);
      }
      ps.executeUpdate();
    }
  }

  private static Map<String, Object> body(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  // --- T-API-020a ------------------------------------------------------------------------------

  @Test
  @Order(1)
  @DisplayName(
      "T-API-020a POST /reports (viewer): a daily report of yesterday in Asia/Seoul counts exactly"
          + " the local day (the next day's 00:00 and the previous day's 23:59 are outside),"
          + " compares with the previous day, and is stored and returned unchanged")
  void dailyReportOfOneApplication() {
    ApiResponse r = viewer.post(BASE, body("app_id", APP, "kind", "daily", "day", day.toString()));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    JsonNode data = r.json().path("data");
    JsonNode summary = data.path("summary");
    createdReportId = summary.path("report_id").asString();
    assertThat(summary.path("kind").asString()).isEqualTo("daily");
    assertThat(summary.path("app_id").asInt()).isEqualTo(APP);
    assertThat(summary.path("timezone").asString()).isEqualTo("Asia/Seoul");
    assertThat(summary.path("first_day").asString()).isEqualTo(day.toString());
    assertThat(summary.path("period_from").asString()).isEqualTo(local(day, 0, 0, 0).toString());
    assertThat(summary.path("created_by_name").isNull()).isFalse();

    JsonNode b = data.path("body");
    assertThat(b.path("schema_version").asInt()).isEqualTo(1);
    assertThat(b.path("transaction_kind").asString()).isEqualTo("HTTP");
    JsonNode k = b.path("kpis");
    assertThat(k.path("requests").path("current").asLong()).isEqualTo(55);
    assertThat(k.path("requests").path("previous").asLong()).isEqualTo(4);
    assertThat(k.path("errors").path("current").asLong()).isEqualTo(1);
    assertThat(k.path("error_rate").path("current").asDouble())
        .isCloseTo(1.0 / 55, org.assertj.core.data.Offset.offset(1e-6));
    assertThat(k.path("p95_ms").path("current").isNumber()).isTrue();
    assertThat(k.path("apdex").path("current").isNumber()).isTrue();
    assertThat(k.path("outage_minutes").path("current").asDouble()).isEqualTo(30.0);

    JsonNode buckets = b.path("trend").path("buckets");
    assertThat(b.path("trend").path("bucket").asString()).isEqualTo("1h");
    assertThat(buckets.size()).isEqualTo(24);
    assertThat(buckets.path(0).path("from").asString()).isEqualTo(local(day, 0, 0, 0).toString());
    assertThat(buckets.path(0).path("requests").asLong()).isEqualTo(10);
    assertThat(buckets.path(0).path("errors").asLong()).isEqualTo(1);
    assertThat(buckets.path(12).path("requests").asLong()).isEqualTo(40);
    assertThat(buckets.path(23).path("requests").asLong()).isEqualTo(5);
    long sum = 0;
    for (JsonNode bucket : buckets) {
      sum += bucket.path("requests").asLong();
    }
    assertThat(sum).as("the trend adds up to the KPI").isEqualTo(55);

    JsonNode services = b.path("top_services");
    assertThat(services.size()).as("only services with 30 requests or more").isEqualTo(1);
    assertThat(services.path(0).path("service_id").asString())
        .isEqualTo(Long.toUnsignedString(SERVICE_SLOW));
    assertThat(services.path(0).path("service").asString()).isEqualTo(SCRIPT_NAME);
    assertThat(services.path(0).path("requests").asLong()).isEqualTo(40);

    JsonNode alerts = b.path("alerts");
    assertThat(alerts.path("warn").asLong()).isEqualTo(1);
    assertThat(alerts.path("critical").asLong()).isEqualTo(1);
    assertThat(alerts.path("previous_total").asLong()).isEqualTo(1);
    assertThat(alerts.path("avg_time_to_ack_s").asDouble()).isEqualTo(600.0);
    assertThat(alerts.path("avg_time_to_resolve_s").asDouble()).isEqualTo(1_800.0);
    assertThat(alerts.path("open").asLong()).isEqualTo(1);
    assertThat(alerts.path("top_rules").path(0).path("name").asString())
        .isEqualTo("c275 error rate");
    assertThat(alerts.path("top_rules").path(0).path("firings").asLong()).isEqualTo(2);

    assertThat(b.path("deploys").size()).isEqualTo(1);
    assertThat(b.path("deploys").path(0).path("version").asString()).isEqualTo("2.0.1");
    assertThat(b.path("deploys").path(0).path("title").asString()).isEqualTo("release <b>2</b>");
    assertThat(b.path("apps").size()).isZero();
    assertThat(r.header("Cache-Control"))
        .hasValueSatisfying(v -> assertThat(v).contains("no-store"));

    // The stored snapshot is what GET returns, unchanged.
    ApiResponse got = viewer.get(BASE + "/" + createdReportId);
    assertThat(got.status()).as(got.toString()).isEqualTo(200);
    assertThat(got.json().path("data").path("body")).isEqualTo(b);
    assertThat(got.json().path("data").path("deliveries").size()).isZero();

    // The list, filtered by application and kind.
    ApiResponse list = viewer.get(BASE + "?app=" + APP + "&kind=daily");
    assertThat(list.status()).as(list.toString()).isEqualTo(200);
    assertThat(list.json().path("data").path(0).path("report_id").asString())
        .isEqualTo(createdReportId);
    assertThat(list.json().path("data").path(0).has("body")).isFalse();
    assertThat(viewer.get(BASE + "?app=" + APP + "&kind=weekly").json().path("data").size())
        .isZero();
  }

  @Test
  @Order(2)
  @DisplayName(
      "T-API-020b validation in the error format (unknown field, kind, day, env with app,"
          + " unknown application) and roles: a viewer reads schedules but cannot change them")
  void validationAndRoles() {
    ApiResponse unknown = viewer.post(BASE, body("kind", "daily", "user_id", "x"));
    assertThat(unknown.status()).isEqualTo(400);
    assertThat(unknown.body()).contains("unknown_field");
    assertThat(viewer.post(BASE, body("app_id", APP)).status()).isEqualTo(400);
    assertThat(viewer.post(BASE, body("app_id", APP, "kind", "monthly")).body())
        .contains("unsupported_value");
    ApiResponse today =
        viewer.post(
            BASE, body("app_id", APP, "kind", "daily", "day", LocalDate.now(SEOUL).toString()));
    assertThat(today.status()).isEqualTo(400);
    assertThat(today.body()).contains("not_complete");
    ApiResponse old =
        viewer.post(
            BASE,
            body(
                "app_id",
                APP,
                "kind",
                "daily",
                "day",
                LocalDate.now(SEOUL).minusDays(90).toString()));
    assertThat(old.status()).isEqualTo(400);
    assertThat(old.body()).contains("too_old");
    assertThat(viewer.post(BASE, body("app_id", APP, "env", "prod", "kind", "daily")).status())
        .isEqualTo(400);
    assertThat(viewer.post(BASE, body("app_id", 99_999, "kind", "daily")).status()).isEqualTo(404);
    assertThat(viewer.get(BASE + "/not-a-uuid").status()).isIn(400, 404);
    assertThat(viewer.get(BASE + "/" + UUID.randomUUID()).status()).isEqualTo(404);

    assertThat(viewer.get(BASE + "/schedules").status()).isEqualTo(200);
    ApiResponse forbidden =
        viewer.post(
            BASE + "/schedules",
            body(
                "name",
                "v",
                "kind",
                "daily",
                "channel_ids",
                List.of(UUID.randomUUID().toString())));
    assertThat(forbidden.status()).isEqualTo(403);
    ApiResponse badSchedule =
        operator.post(
            BASE + "/schedules",
            body(
                "name",
                "",
                "kind",
                "daily",
                "send_time",
                "25:00",
                "weekday",
                9,
                "channel_ids",
                List.of(UUID.randomUUID().toString())));
    assertThat(badSchedule.status()).isEqualTo(400);
    assertThat(badSchedule.body()).contains("send_time").contains("weekday");
  }

  @Test
  @Order(3)
  @DisplayName(
      "T-API-020c a weekly report of all applications has one row per application, the summed"
          + " requests and no merged p95 or Apdex")
  void allApplications() {
    ApiResponse r = viewer.post(BASE, body("kind", "weekly", "env", "prod"));
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    JsonNode b = r.json().path("data").path("body");
    assertThat(b.path("scope").path("app_id").isNull()).isTrue();
    assertThat(b.path("scope").path("env").asString()).isEqualTo("prod");
    assertThat(b.path("kpis").path("p95_ms").path("current").isNull()).isTrue();
    assertThat(b.path("kpis").path("apdex").path("current").isNull()).isTrue();
    assertThat(b.path("trend").path("bucket").asString()).isEqualTo("1d");
    LocalDate monday = LocalDate.parse(b.path("period").path("first_day").asString());
    assertThat(monday.getDayOfWeek()).isEqualTo(java.time.DayOfWeek.MONDAY);
    boolean dayInWeek = !day.isBefore(monday) && day.isBefore(monday.plusDays(7));
    long shop = -1;
    long pay = -1;
    for (JsonNode row : b.path("apps")) {
      if (row.path("app_id").asInt() == APP) {
        shop = row.path("requests").path("current").asLong();
      }
      if (row.path("app_id").asInt() == OTHER_APP) {
        pay = row.path("requests").path("current").asLong();
      }
    }
    assertThat(shop).as("application rows").isGreaterThanOrEqualTo(0);
    assertThat(pay).isGreaterThanOrEqualTo(0);
    if (dayInWeek) {
      assertThat(pay).isEqualTo(3);
    }
    long total = 0;
    for (JsonNode row : b.path("apps")) {
      total += row.path("requests").path("current").asLong();
    }
    assertThat(b.path("kpis").path("requests").path("current").asLong()).isEqualTo(total);
  }

  // --- T-SV-061g -------------------------------------------------------------------------------

  @Test
  @Order(4)
  @DisplayName(
      "T-SV-061g a schedule sends its period once: signed webhook JSON and a multipart mail whose"
          + " HTML escapes collected names, deliveries recorded as sent; a second tick sends"
          + " nothing")
  void scheduledDelivery() throws Exception {
    ChannelService channels = server.bean(ChannelService.class);
    UUID hook =
        channels
            .create(
                new ChannelService.CreateCommand(
                    "webhook", "c275-hook", receiver.url("/report"), null, null),
                Actor.system())
            .channel()
            .id();
    UUID mail =
        channels
            .create(
                new ChannelService.CreateCommand(
                    "email", "c275-mail", "ops@example.test", null, null),
                Actor.system())
            .channel()
            .id();
    // The send time is three hours from now (Seoul): saving marks the latest due period done, so
    // nothing is sent until the test moves the scheduler's clock past the send time.
    Instant now = Instant.now();
    LocalTime sendAt =
        now.plus(Duration.ofHours(3)).atZone(SEOUL).toLocalTime().withSecond(0).withNano(0);
    String sendTime = String.format(Locale.ROOT, "%02d:%02d", sendAt.getHour(), sendAt.getMinute());
    ApiResponse created =
        operator.post(
            BASE + "/schedules",
            body(
                "name",
                "c275 daily shop",
                "app_id",
                APP,
                "kind",
                "daily",
                "send_time",
                sendTime,
                "channel_ids",
                List.of(hook.toString(), mail.toString())));
    assertThat(created.status()).as(created.toString()).isEqualTo(201);
    JsonNode schedule = created.json().path("data");
    String scheduleId = schedule.path("schedule_id").asString();
    assertThat(schedule.path("timezone").asString()).isEqualTo("Asia/Seoul");
    assertThat(schedule.path("channels").size()).isEqualTo(2);
    Instant next = Instant.parse(schedule.path("next_send_at").asString());

    ReportScheduler scheduler = server.bean(ReportScheduler.class);
    assertThat(scheduler.tick(now)).as("nothing due before the send time").isEmpty();
    List<UUID> made = scheduler.tick(next.plusSeconds(30));
    assertThat(made).hasSize(1);
    assertThat(scheduler.tick(next.plusSeconds(90))).as("once per period").isEmpty();

    List<FakeWebhookReceiver.Received> hooks = receiver.await(1, Duration.ofSeconds(30));
    FakeWebhookReceiver.Received request = hooks.get(0);
    JsonNode payload = JSON.readTree(request.bodyText());
    assertThat(payload.path("schema_version").asInt()).isEqualTo(1);
    assertThat(payload.path("report").path("id").asString()).isEqualTo(made.get(0).toString());
    assertThat(payload.path("report").path("app").path("id").asInt()).isEqualTo(APP);
    assertThat(payload.path("report").path("kpis").path("requests").has("current")).isTrue();
    assertThat(payload.path("link").asString())
        .isEqualTo(server.baseUrl() + "/reports/" + made.get(0));
    assertThat(request.header(WebhookSignature.HEADER)).startsWith("t=");

    List<FakeSmtpServer.Message> inbox = smtp.await(1, Duration.ofSeconds(30));
    FakeSmtpServer.Message message = inbox.get(0);
    assertThat(message.tls()).isTrue();
    assertThat(message.header("Content-Type")).startsWith("multipart/alternative");
    String html = htmlPart(message.data());
    assertThat(html).doesNotContain("<script");
    assertThat(html).doesNotContain("<img");
    assertThat(html).contains(server.baseUrl() + "/reports/" + made.get(0));
    JsonNode sent = viewer.get(BASE + "/" + made.get(0)).json().path("data").path("body");
    if (sent.path("period").path("first_day").asString().equals(day.toString())) {
      // The collected service name with a script element is escaped text in the mail.
      assertThat(html).contains("GET /orders&lt;script&gt;alert(1)&lt;/script&gt;");
    }

    Awaitility.await()
        .atMost(30, TimeUnit.SECONDS)
        .until(
            () -> {
              JsonNode d =
                  viewer.get(BASE + "/schedules/" + scheduleId + "/deliveries").json().path("data");
              return d.size() == 2
                  && "sent".equals(d.path(0).path("status").asString())
                  && "sent".equals(d.path(1).path("status").asString());
            });
    JsonNode listed = viewer.get(BASE + "/schedules/" + scheduleId).json().path("data");
    assertThat(listed.path("last_delivery").path("sent").asLong()).isEqualTo(2);
    assertThat(listed.path("last_status").asString()).isEqualTo("ok");
    JsonNode report = viewer.get(BASE + "/" + made.get(0)).json().path("data");
    assertThat(report.path("summary").path("schedule_id").asString()).isEqualTo(scheduleId);
    assertThat(report.path("summary").path("created_by_name").isNull()).isTrue();
    assertThat(report.path("deliveries").size()).isEqualTo(2);

    // A viewer cannot change or delete it; an operator can.
    assertThat(viewer.delete(BASE + "/schedules/" + scheduleId).status()).isEqualTo(403);
    ApiResponse disabled =
        operator.put(
            BASE + "/schedules/" + scheduleId,
            body(
                "name",
                "c275 daily shop",
                "app_id",
                APP,
                "kind",
                "daily",
                "send_time",
                sendTime,
                "channel_ids",
                List.of(hook.toString()),
                "enabled",
                false));
    assertThat(disabled.status()).as(disabled.toString()).isEqualTo(200);
    assertThat(disabled.json().path("data").path("enabled").asBoolean()).isFalse();
    assertThat(disabled.json().path("data").path("next_send_at").isNull()).isTrue();
    assertThat(operator.delete(BASE + "/schedules/" + scheduleId).status()).isEqualTo(204);
    assertThat(viewer.get(BASE + "/" + made.get(0)).status()).as("its reports stay").isEqualTo(200);
  }

  private static String htmlPart(String data) {
    int type = data.indexOf("Content-Type: text/html");
    assertThat(type).as("an HTML part").isPositive();
    int start = data.indexOf("\r\n\r\n", type) + 4;
    int end = data.indexOf("\r\n--", start);
    return new String(
        Base64.getMimeDecoder().decode(data.substring(start, end).strip()), StandardCharsets.UTF_8);
  }

  // --- T-SV-061h -------------------------------------------------------------------------------

  @Test
  @Order(5)
  @DisplayName(
      "T-SV-061h the nightly clean-up deletes reports older than argos.retention.reports (365"
          + " days) with their deliveries and keeps newer ones")
  void cleanup() throws Exception {
    UUID old = UUID.randomUUID();
    try (Connection c = env.connect(PgAccount.APP)) {
      update(
          c,
          "INSERT INTO argos.reports (id, app_id, env, kind, period_from, period_to, timezone,"
              + " created_at, body) VALUES (?, ?, 'prod', 'daily', ?, ?, 'Asia/Seoul', ?,"
              + " '{}'::jsonb)",
          old,
          APP,
          Timestamp.from(Instant.now().minus(Duration.ofDays(400))),
          Timestamp.from(Instant.now().minus(Duration.ofDays(399))),
          Timestamp.from(Instant.now().minus(Duration.ofDays(366))));
    }
    ReportCleanupJob job = server.bean(ReportCleanupJob.class);
    assertThat(job.isScheduled()).isTrue();
    assertThat(job.run()).isPresent();
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps =
            c.prepareStatement("SELECT count(*) FROM argos.reports WHERE id = ? OR id = ?")) {
      ps.setObject(1, old);
      ps.setObject(2, UUID.fromString(createdReportId));
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        assertThat(rs.getLong(1)).as("the old one is gone, the new one stays").isEqualTo(1);
      }
    }
  }
}
