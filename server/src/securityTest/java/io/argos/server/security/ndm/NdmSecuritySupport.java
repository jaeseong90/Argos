/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.security.ndm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.auth.Role;
import io.argos.server.cli.AdminCli;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.security.SecuritySuiteAccess;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.auth.ArgosTestServer;
import io.argos.server.testing.auth.TestUsers;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import io.argos.storage.clickhouse.Account;
import io.argos.storage.clickhouse.ClickHouseHttp;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.JsonNode;

/**
 * Shared pieces of the NDM security tests (T-SEC-115, 117, 118): random secrets, loopback devices
 * of the in-JVM SNMP agent, real login sessions, error details, and scans of storage and logs. No
 * address outside 127.0.0.0/8 is ever sent to.
 */
final class NdmSecuritySupport {

  static final String ADMIN = "/api/v1/admin/network";
  static final String NETWORK = "/api/v1/network";
  static final SecureRandom RANDOM = new SecureRandom();

  /** OID of the LLDP remote port description, local port 1, timeMark 0, remIndex 1. */
  static final String LLDP_PORT_DESC = "1.0.8802.1.1.2.1.4.1.1.8.0.1.1";

  private NdmSecuritySupport() {}

  /** A random secret with a recognisable prefix (letters and digits only). */
  static String secret(String prefix) {
    byte[] b = new byte[12];
    RANDOM.nextBytes(b);
    return prefix + HexFormat.of().formatHex(b);
  }

  /** 127.0.0.{@code host}. */
  static InetAddress loopback(int host) {
    try {
      return InetAddress.getByAddress(new byte[] {127, 0, 0, (byte) host});
    } catch (UnknownHostException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Server properties of these tests: loopback devices, no rate limit in the way. */
  static Map<String, Object> serverProperties(boolean allowLoopback) {
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("argos.ratelimit.login-per-ip-per-minute", "100000");
    p.put("argos.ratelimit.api-per-user-per-second", "100000");
    p.put("argos.ratelimit.api-burst-per-user", "100000");
    if (allowLoopback) {
      p.put("argos.testing.ndm-allow-loopback", "true");
    }
    return p;
  }

  /** A real login session of a new user with {@code role} (not the test header). */
  static ApiTestClient login(ServerTestEnvironment env, ArgosTestServer server, Role role) {
    TestUsers.TestUser user = new TestUsers(env).create(role, o -> o.mustChangePassword(false));
    ApiTestClient client = server.client();
    ApiResponse r = client.login(user.username(), user.password());
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    return client;
  }

  /** The reason of {@code field} in an error body ({@code error.details}), or null. */
  static String detail(ApiResponse r, String field) {
    for (JsonNode d : r.json().path("error").path("details")) {
      if (field.equals(d.path("field").asString(""))) {
        return d.path("reason").asString();
      }
    }
    return null;
  }

  /** A v2c credential body. */
  static Map<String, Object> v2c(String name, String community, List<String> scope) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", name);
    b.put("version", "v2c");
    b.put("community", community);
    b.put("scope", scope);
    return b;
  }

  /** A v3 authPriv credential body (SHA-256, AES-128). */
  static Map<String, Object> v3(
      String name, String user, String auth, String priv, List<String> scope) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", name);
    b.put("version", "v3");
    b.put("user", user);
    b.put("auth_protocol", "sha256");
    b.put("auth_passphrase", auth);
    b.put("priv_protocol", "aes128");
    b.put("priv_passphrase", priv);
    b.put("scope", scope);
    return b;
  }

  /** Creates a credential; returns its id. */
  static String credential(ApiTestClient admin, Map<String, Object> body) {
    ApiResponse r = admin.post(ADMIN + "/credentials", body);
    assertThat(r.status()).as(r.toString()).isEqualTo(201);
    return r.json().path("data").path("id").asString();
  }

  /** A device body: reachability every 10 seconds, interfaces every 15. */
  static Map<String, Object> device(String address, int port, String name, String credentialId) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", address);
    b.put("port", port);
    b.put("name", name);
    if (credentialId != null) {
      b.put("credential_id", credentialId);
    }
    Map<String, Object> items = new LinkedHashMap<>();
    items.put("snmp_reachability", Map.of("enabled", true, "interval_seconds", 10));
    items.put("snmp_if_state", Map.of("enabled", true, "interval_seconds", 15));
    items.put("snmp_interfaces", Map.of("enabled", true, "interval_seconds", 15));
    b.put("items", items);
    return b;
  }

  /** A connection test body. */
  static Map<String, Object> test(String address, int port, String credentialId) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", address);
    b.put("port", port);
    if (credentialId != null) {
      b.put("credential_id", credentialId);
    }
    return b;
  }

  /** A switch of the in-JVM agent: system group, two interfaces, ENTITY-MIB, one LLDP entry. */
  static SortedMap<Oid, SnmpValue> switchRecords(
      String sysName,
      String sysContact,
      String sysLocation,
      String alias1,
      String alias2,
      String lldpPortDesc) {
    SortedMap<Oid, SnmpValue> m = new TreeMap<>();
    m.put(Oid.parse("1.3.6.1.2.1.1.1.0"), SnmpValue.text("Argos test switch 1.0"));
    m.put(Oid.parse("1.3.6.1.2.1.1.2.0"), SnmpValue.oid(Oid.parse("1.3.6.1.4.1.8072.3.2.10")));
    m.put(FakeSnmpAgent.SYS_UP_TIME, SnmpValue.timeTicks(0));
    m.put(Oid.parse("1.3.6.1.2.1.1.4.0"), SnmpValue.text(sysContact));
    m.put(Oid.parse("1.3.6.1.2.1.1.5.0"), SnmpValue.text(sysName));
    m.put(Oid.parse("1.3.6.1.2.1.1.6.0"), SnmpValue.text(sysLocation));
    m.put(Oid.parse("1.3.6.1.2.1.2.1.0"), SnmpValue.integer(2));
    for (int i = 1; i <= 2; i++) {
      String n = String.valueOf(i);
      m.put(col("1.3.6.1.2.1.2.2.1.1", n), SnmpValue.integer(i));
      m.put(col("1.3.6.1.2.1.2.2.1.2", n), SnmpValue.text("GigabitEthernet0/" + i));
      m.put(col("1.3.6.1.2.1.2.2.1.3", n), SnmpValue.integer(6));
      m.put(col("1.3.6.1.2.1.2.2.1.5", n), SnmpValue.gauge32(1_000_000_000L));
      m.put(col("1.3.6.1.2.1.2.2.1.7", n), SnmpValue.integer(1));
      m.put(col("1.3.6.1.2.1.2.2.1.8", n), SnmpValue.integer(1));
      m.put(col("1.3.6.1.2.1.2.2.1.9", n), SnmpValue.timeTicks(100));
      m.put(col("1.3.6.1.2.1.2.2.1.10", n), SnmpValue.counter32(1000L * i));
      m.put(col("1.3.6.1.2.1.2.2.1.13", n), SnmpValue.counter32(0));
      m.put(col("1.3.6.1.2.1.2.2.1.14", n), SnmpValue.counter32(0));
      m.put(col("1.3.6.1.2.1.2.2.1.16", n), SnmpValue.counter32(2000L * i));
      m.put(col("1.3.6.1.2.1.2.2.1.19", n), SnmpValue.counter32(0));
      m.put(col("1.3.6.1.2.1.2.2.1.20", n), SnmpValue.counter32(0));
      m.put(col("1.3.6.1.2.1.31.1.1.1.1", n), SnmpValue.text("Gi0/" + i));
      m.put(col("1.3.6.1.2.1.31.1.1.1.6", n), SnmpValue.counter64(10_000L * i));
      m.put(col("1.3.6.1.2.1.31.1.1.1.10", n), SnmpValue.counter64(20_000L * i));
      m.put(col("1.3.6.1.2.1.31.1.1.1.15", n), SnmpValue.gauge32(1000));
      m.put(col("1.3.6.1.2.1.31.1.1.1.18", n), SnmpValue.text(i == 1 ? alias1 : alias2));
    }
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.2.1"), SnmpValue.text("Test chassis"));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.4.1"), SnmpValue.integer(0));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.5.1"), SnmpValue.integer(3));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.11.1"), SnmpValue.text("SN-SEC-0001"));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.13.1"), SnmpValue.text("TS-1000"));
    m.put(Oid.parse("1.0.8802.1.1.2.1.4.1.1.5.0.1.1"), SnmpValue.text("core-chassis"));
    m.put(Oid.parse("1.0.8802.1.1.2.1.4.1.1.7.0.1.1"), SnmpValue.text("Gi1/0/24"));
    m.put(Oid.parse(LLDP_PORT_DESC), SnmpValue.text(lldpPortDesc));
    m.put(Oid.parse("1.0.8802.1.1.2.1.4.1.1.9.0.1.1"), SnmpValue.text("core-1"));
    return m;
  }

  /** A plain switch without personal data. */
  static SortedMap<Oid, SnmpValue> plainSwitch(String sysName) {
    return switchRecords(sysName, "", "Rack 1", "uplink", "", "to core");
  }

  private static Oid col(String column, String index) {
    return Oid.parse(column + "." + index);
  }

  /** The item of a device's monitoring view ({@code /network/devices/{entity}/monitoring}). */
  static JsonNode item(ApiTestClient client, String entityId, String item) {
    ApiResponse r = client.get(NETWORK + "/devices/" + entityId + "/monitoring");
    assertThat(r.status()).as(r.toString()).isEqualTo(200);
    for (JsonNode i : r.json().path("data").path("items")) {
      if (item.equals(i.path("item").asString())) {
        return i;
      }
    }
    throw new AssertionError("no item " + item + " in " + r.body());
  }

  // --- storage and logs ---------------------------------------------------------------------

  /** {@code pg_dump --data-only} of the {@code argos} database (in the PostgreSQL container). */
  static String pgDump(ServerTestEnvironment env) throws Exception {
    var result =
        env.postgresContainer()
            .execInContainer(
                "pg_dump",
                "--data-only",
                "--encoding=UTF8",
                "-U",
                "postgres",
                "-d",
                ServerTestEnvironment.DATABASE);
    assertThat(result.getExitCode()).as("pg_dump exit code").isZero();
    assertThat(result.getStdout()).contains("COPY ");
    return result.getStdout();
  }

  /**
   * Rows of every ClickHouse table of the {@code argos*} databases (not views) with a string column
   * that contains one of {@code needles}, as {@code db.table: count}; empty when none.
   */
  static List<String> clickHouseHits(ServerTestEnvironment env, List<String> needles) {
    ClickHouseHttp ch = env.clickHouse(Account.READER);
    Map<String, List<String>> byTable = new LinkedHashMap<>();
    for (List<String> row :
        ch.rows(
            "SELECT c.database, c.table, c.name FROM system.columns AS c INNER JOIN system.tables"
                + " AS t ON c.database = t.database AND c.table = t.name WHERE c.database LIKE"
                + " 'argos%' AND c.type LIKE '%String%' AND c.type NOT LIKE 'AggregateFunction(%'"
                + " AND t.engine NOT IN ('View', 'MaterializedView', 'LiveView', 'WindowView',"
                + " 'Dictionary') ORDER BY c.database, c.table, c.position")) {
      byTable
          .computeIfAbsent(quote(row.get(0)) + "." + quote(row.get(1)), k -> new ArrayList<>())
          .add(quote(row.get(2)));
    }
    assertThat(byTable).as("ClickHouse string columns").isNotEmpty();
    List<String> hits = new ArrayList<>();
    byTable.forEach(
        (table, columns) -> {
          List<String> or = new ArrayList<>();
          for (String c : columns) {
            for (String needle : needles) {
              assertThat(needle).doesNotContain("'").doesNotContain("\\");
              or.add("position(toString(" + c + "), '" + needle + "') > 0");
            }
          }
          long n =
              Long.parseLong(
                  ch.scalar("SELECT count() FROM " + table + " WHERE " + String.join(" OR ", or))
                      .strip());
          if (n > 0) {
            hits.add(table + ": " + n);
          }
        });
    return hits;
  }

  private static String quote(String identifier) {
    return "`" + identifier.replace("\\", "\\\\").replace("`", "\\`") + "`";
  }

  /** The server log of this JVM (every server of the suite writes it). */
  static String serverLog() {
    try {
      return Files.readString(SecuritySuiteAccess.logFile(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Output of an {@code argos-admin} run in this JVM. */
  record Cli(int code, String out, String err) {}

  /**
   * Runs {@code argos-admin} against {@code env} (its configuration plus {@code args}) and puts the
   * server log configuration back afterwards (C-226 (11)).
   */
  static Cli admin(ServerTestEnvironment env, String... args) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    Map<String, Object> properties = new LinkedHashMap<>(env.springProperties());
    properties.put("argos.web.public-url", "http://127.0.0.1:8080");
    int code =
        AdminCli.run(
            args,
            properties,
            new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    LoggingSystem system = LoggingSystem.get(NdmSecuritySupport.class.getClassLoader());
    system.cleanUp();
    system.beforeInitialize();
    system.initialize(
        new LoggingInitializationContext(new StandardEnvironment()),
        "classpath:log4j2-spring.xml",
        null);
    return new Cli(
        code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  /**
   * A UDP socket on a loopback address that counts every datagram it receives (a device that must
   * never be sent to). Close it to stop counting.
   */
  static final class Interceptor implements AutoCloseable {

    private final DatagramSocket socket;
    private final AtomicInteger received = new AtomicInteger();
    private final Thread thread;

    Interceptor(InetAddress address) {
      this(address, 0);
    }

    /** On a fixed port (a discovery port); {@code 0} for a free one. */
    Interceptor(InetAddress address, int port) {
      try {
        socket = new DatagramSocket(new InetSocketAddress(address, port));
        socket.setSoTimeout(200);
      } catch (SocketException e) {
        throw new UncheckedIOException(e);
      }
      thread = new Thread(this::receive, "ndm-sec-interceptor-" + port());
      thread.setDaemon(true);
      thread.start();
    }

    private void receive() {
      byte[] buffer = new byte[65_535];
      while (!socket.isClosed()) {
        try {
          socket.receive(new DatagramPacket(buffer, buffer.length));
          received.incrementAndGet();
        } catch (SocketTimeoutException e) {
          // poll the closed flag
        } catch (IOException e) {
          return;
        }
      }
    }

    int port() {
      return socket.getLocalPort();
    }

    String address() {
      return socket.getLocalAddress().getHostAddress();
    }

    int received() {
      return received.get();
    }

    @Override
    public void close() {
      socket.close();
      try {
        thread.join(2_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
