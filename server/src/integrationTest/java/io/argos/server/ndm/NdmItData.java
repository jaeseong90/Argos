/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.testing.auth.ApiResponse;
import io.argos.server.testing.auth.ApiTestClient;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Synthetic data of the network API integration tests (ADR-0011 C-307): a small switch with two
 * interfaces, a chassis and one LLDP neighbour, served by the in-JVM {@link FakeSnmpAgent} on
 * loopback (the server runs with {@code argos.testing.ndm-allow-loopback=true}). Self-made values,
 * no recording of a real device.
 */
final class NdmItData {

  private NdmItData() {}

  static final SecureRandom RANDOM = new SecureRandom();

  /** A random secret for one run (never a fixed test password). */
  static String secret(String prefix) {
    byte[] b = new byte[12];
    RANDOM.nextBytes(b);
    return prefix + HexFormat.of().formatHex(b);
  }

  /** Marker that must never be stored or shown (sysContact is off by default). */
  static final String CONTACT_SENTINEL = "ndm-contact-sentinel@example.com";

  /** The switch's values. */
  static SortedMap<Oid, SnmpValue> switchRecords(String sysName) {
    SortedMap<Oid, SnmpValue> m = new TreeMap<>();
    m.put(Oid.parse("1.3.6.1.2.1.1.1.0"), SnmpValue.text("Argos test switch 1.0"));
    m.put(Oid.parse("1.3.6.1.2.1.1.2.0"), SnmpValue.oid(Oid.parse("1.3.6.1.4.1.8072.3.2.10")));
    // sysUpTime: answered live from the agent's start (or its last reboot) with liveSysUpTime.
    m.put(FakeSnmpAgent.SYS_UP_TIME, SnmpValue.timeTicks(0));
    m.put(Oid.parse("1.3.6.1.2.1.1.4.0"), SnmpValue.text(CONTACT_SENTINEL));
    m.put(Oid.parse("1.3.6.1.2.1.1.5.0"), SnmpValue.text(sysName));
    m.put(Oid.parse("1.3.6.1.2.1.1.6.0"), SnmpValue.text("Rack 1, call 010-1234-5678"));
    m.put(Oid.parse("1.3.6.1.2.1.2.1.0"), SnmpValue.integer(2));
    for (int i = 1; i <= 2; i++) {
      String n = Integer.toString(i);
      m.put(col("1.3.6.1.2.1.2.2.1.1", n), SnmpValue.integer(i));
      m.put(col("1.3.6.1.2.1.2.2.1.2", n), SnmpValue.text("GigabitEthernet0/" + i));
      m.put(col("1.3.6.1.2.1.2.2.1.3", n), SnmpValue.integer(6));
      m.put(col("1.3.6.1.2.1.2.2.1.5", n), SnmpValue.gauge32(1_000_000_000L));
      m.put(
          col("1.3.6.1.2.1.2.2.1.6", n),
          SnmpValue.octets(new byte[] {0, 0x1b, 0x21, 0, 0, (byte) i}));
      m.put(col("1.3.6.1.2.1.2.2.1.7", n), SnmpValue.integer(1));
      m.put(col("1.3.6.1.2.1.2.2.1.8", n), SnmpValue.integer(i == 1 ? 1 : 2));
      m.put(col("1.3.6.1.2.1.2.2.1.9", n), SnmpValue.timeTicks(100));
      m.put(col("1.3.6.1.2.1.2.2.1.10", n), SnmpValue.counter32(1000L * i));
      m.put(col("1.3.6.1.2.1.2.2.1.13", n), SnmpValue.counter32(0));
      m.put(col("1.3.6.1.2.1.2.2.1.14", n), SnmpValue.counter32(0));
      m.put(col("1.3.6.1.2.1.2.2.1.16", n), SnmpValue.counter32(2000L * i));
      m.put(col("1.3.6.1.2.1.2.2.1.19", n), SnmpValue.counter32(0));
      m.put(col("1.3.6.1.2.1.2.2.1.20", n), SnmpValue.counter32(0));
      m.put(col("1.3.6.1.2.1.31.1.1.1.1", n), SnmpValue.text("Gi0/" + i));
      m.put(col("1.3.6.1.2.1.31.1.1.1.6", n), SnmpValue.counter64(10_000L * i));
      m.put(col("1.3.6.1.2.1.31.1.1.1.7", n), SnmpValue.counter64(100L * i));
      m.put(col("1.3.6.1.2.1.31.1.1.1.10", n), SnmpValue.counter64(20_000L * i));
      m.put(col("1.3.6.1.2.1.31.1.1.1.11", n), SnmpValue.counter64(200L * i));
      m.put(col("1.3.6.1.2.1.31.1.1.1.15", n), SnmpValue.gauge32(1000));
      m.put(col("1.3.6.1.2.1.31.1.1.1.18", n), SnmpValue.text(i == 1 ? "uplink to core" : ""));
    }
    // ENTITY-MIB: the chassis.
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.2.1"), SnmpValue.text("Test chassis"));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.4.1"), SnmpValue.integer(0));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.5.1"), SnmpValue.integer(3));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.7.1"), SnmpValue.text("Chassis"));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.11.1"), SnmpValue.text("SN-IT-0001"));
    m.put(Oid.parse("1.3.6.1.2.1.47.1.1.1.1.13.1"), SnmpValue.text("TS-1000"));
    // LLDP: one neighbour on local port 1 (timeMark 0, remIndex 1).
    m.put(Oid.parse("1.0.8802.1.1.2.1.4.1.1.5.0.1.1"), SnmpValue.text("core-chassis"));
    m.put(Oid.parse("1.0.8802.1.1.2.1.4.1.1.7.0.1.1"), SnmpValue.text("Gi1/0/24"));
    m.put(Oid.parse("1.0.8802.1.1.2.1.4.1.1.8.0.1.1"), SnmpValue.text("to sw-it"));
    m.put(Oid.parse("1.0.8802.1.1.2.1.4.1.1.9.0.1.1"), SnmpValue.text("core-1"));
    return m;
  }

  private static Oid col(String column, String index) {
    return Oid.parse(column + "." + index);
  }

  /** A started agent with a v2c community. */
  static FakeSnmpAgent agent(String community, String sysName) {
    return FakeSnmpAgent.builder()
        .community(community)
        .records(switchRecords(sysName))
        .liveSysUpTime()
        .start();
  }

  /** Creates a v2c credential for loopback; returns its id. */
  static String v2cCredential(ApiTestClient admin, String name, String community) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("name", name);
    b.put("version", "v2c");
    b.put("community", community);
    b.put("scope", List.of("127.0.0.0/8"));
    ApiResponse r = admin.post("/api/v1/admin/network/credentials", b);
    if (r.status() != 201) {
      throw new AssertionError("credential: " + r);
    }
    return r.json().path("data").path("id").asString();
  }

  /** Registers a loopback device; returns the response. */
  static ApiResponse device(
      ApiTestClient admin, String address, int port, String name, String credentialId) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("address", address);
    b.put("port", port);
    b.put("name", name);
    b.put("credential_id", credentialId);
    Map<String, Object> items = new LinkedHashMap<>();
    items.put("snmp_reachability", Map.of("enabled", true, "interval_seconds", 10));
    items.put("snmp_if_state", Map.of("enabled", true, "interval_seconds", 15));
    items.put("snmp_interfaces", Map.of("enabled", true, "interval_seconds", 15));
    b.put("items", items);
    return admin.post("/api/v1/admin/network/devices", b);
  }
}
