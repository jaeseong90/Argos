/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import static io.argos.server.ndm.snmp4j.SnmpTestSupport.FAST;
import static io.argos.server.ndm.snmp4j.SnmpTestSupport.open;
import static io.argos.server.ndm.snmp4j.SnmpTestSupport.v3;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.EngineInfo;
import io.argos.server.testing.snmp.FakeSnmpAgent;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.smi.OctetString;

/** SNMPv3 USM through the adapter (docs/24 sections 3.2, 3.4, 3.6; T-SV-301). */
@Tag("req:C-307")
class UsmSessionTest {

  private static final Oid UPTIME = Oid.parse("1.3.6.1.2.1.1.3.0");
  private static final String AUTH = "auth-pass-" + UUID.randomUUID();
  private static final String PRIV = "priv-pass-" + UUID.randomUUID();

  private Snmp4jTransport transport;

  @BeforeEach
  void start() {
    transport = SnmpTestSupport.transport();
  }

  @AfterEach
  void stop() {
    transport.close();
  }

  private static FakeSnmpAgent agent(
      String user, AuthProtocol auth, String authPass, PrivProtocol priv, String privPass) {
    return FakeSnmpAgent.builder()
        .v3User(user, auth, authPass, priv, privPass)
        .v3User("readonly", AuthProtocol.SHA1, AUTH, null, null)
        .value(UPTIME, SnmpValue.timeTicks(100))
        .liveSysUpTime()
        .start();
  }

  @Test
  @DisplayName(
      "T-SV-301a the engine ID is discovered (report of a credential-less request) and kept; the"
          + " localized keys equal SNMP4J's password-to-key for every protocol name")
  void engineDiscoveryAndKeys() throws SnmpException {
    try (FakeSnmpAgent agent = agent("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV)) {
      EngineInfo info =
          transport.discoverEngine(
              UUID.randomUUID(), agent.address(), agent.port(), Duration.ofMillis(500));
      assertThat(info.engineIdHex()).isEqualTo(agent.engineIdHex());
      // SNMP4J does not trust the unauthenticated boots and time of a discovery report: the
      // engine's boots come from the first authenticated answer (below).
      assertThat(info.boots()).isBetween(0L, (long) agent.engineBoots());
      UUID device = UUID.randomUUID();
      DeviceSession s =
          open(
              transport,
              device,
              agent,
              v3("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV),
              null,
              FAST);
      assertThat(s.get(List.of(UPTIME)).get(0).value().type()).isEqualTo(SnmpValue.Type.TIMETICKS);
      assertThat(s.engineIdHex()).isEqualTo(agent.engineIdHex());
      assertThat(s.engineBoots()).isEqualTo(agent.engineBoots());
      // The engine is remembered: the next session sends no discovery.
      agent.resetCounters();
      DeviceSession next =
          open(
              transport,
              device,
              agent,
              v3("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV),
              null,
              FAST);
      next.get(List.of(UPTIME));
      assertThat(next.requests()).isEqualTo(1);
    }

    SecurityProtocols protocols = UsmKeys.allProtocols();
    UsmKeys keys = new UsmKeys(protocols);
    byte[] engine = HexFormat.of().parseHex("80007ed90501020304050607");
    for (AuthProtocol auth : AuthProtocol.values()) {
      for (PrivProtocol priv : PrivProtocol.values()) {
        if (auth != AuthProtocol.SHA1 && auth != AuthProtocol.MD5 && priv != PrivProtocol.AES128) {
          continue;
        }
        SnmpCredential c = v3("u", auth, AUTH, priv, PRIV);
        UsmKeys.Keys k = keys.keys(c, engine);
        assertThat(k.auth())
            .as("%s auth key", auth.key())
            .isEqualTo(
                protocols.passwordToKey(UsmKeys.authOid(auth), new OctetString(AUTH), engine));
        assertThat(k.priv())
            .as("%s/%s privacy key", auth.key(), priv.key())
            .isEqualTo(
                protocols.passwordToKey(
                    UsmKeys.privOid(priv), UsmKeys.authOid(auth), new OctetString(PRIV), engine));
      }
    }
  }

  @Test
  @DisplayName(
      "T-SV-301b the same user name with different passphrases on two devices: each answers with"
          + " its own keys")
  void sameUserTwoDevices() throws SnmpException {
    String otherAuth = "other-auth-" + UUID.randomUUID();
    String otherPriv = "other-priv-" + UUID.randomUUID();
    try (FakeSnmpAgent a = agent("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV);
        FakeSnmpAgent b =
            agent(
                "ops", AuthProtocol.SHA512, otherAuth, PrivProtocol.AES256_BLUMENTHAL, otherPriv)) {
      DeviceSession sa =
          open(
              transport,
              UUID.randomUUID(),
              a,
              v3("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV),
              null,
              FAST);
      DeviceSession sb =
          open(
              transport,
              UUID.randomUUID(),
              b,
              v3("ops", AuthProtocol.SHA512, otherAuth, PrivProtocol.AES256_BLUMENTHAL, otherPriv),
              null,
              FAST);
      assertThat(sa.get(List.of(UPTIME))).hasSize(1);
      assertThat(sb.get(List.of(UPTIME))).hasSize(1);
      assertThat(sa.engineIdHex()).isNotEqualTo(sb.engineIdHex());
    }
  }

  @Test
  @DisplayName(
      "T-SV-301c a reboot (engineBoots + 1): the notInTimeWindow report resynchronises once and the"
          + " session reports the new engineBoots")
  void timeWindowResync() throws SnmpException {
    try (FakeSnmpAgent agent = agent("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV)) {
      UUID device = UUID.randomUUID();
      SnmpCredential c = v3("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV);
      DeviceSession first = open(transport, device, agent, c, null, FAST);
      first.get(List.of(UPTIME));
      long boots = first.engineBoots();
      agent.reboot();
      DeviceSession after = open(transport, device, agent, c, first.engineIdHex(), FAST);
      assertThat(after.get(List.of(UPTIME))).hasSize(1);
      assertThat(after.engineBoots()).isEqualTo(boots + 1);
      assertThat(after.timeouts()).isZero();
    }
  }

  @Test
  @DisplayName(
      "T-SV-301d a new engine ID (device replaced): the session finds it again and reports it, so"
          + " the runner can record engine_id_changed")
  void engineIdChanged() throws SnmpException {
    try (FakeSnmpAgent agent = agent("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV)) {
      UUID device = UUID.randomUUID();
      SnmpCredential c = v3("ops", AuthProtocol.SHA256, AUTH, PrivProtocol.AES128, PRIV);
      DeviceSession first = open(transport, device, agent, c, null, FAST);
      first.get(List.of(UPTIME));
      String old = first.engineIdHex();
      agent.changeEngineId(HexFormat.of().parseHex("80007ed905aabbccddeeff0011"));
      DeviceSession after = open(transport, device, agent, c, old, FAST);
      assertThat(after.get(List.of(UPTIME))).hasSize(1);
      assertThat(after.engineIdHex()).isEqualTo("80007ed905aabbccddeeff0011").isNotEqualTo(old);
    }
  }

  @Test
  @DisplayName(
      "T-SV-301e reason codes: usm_unknown_user, usm_wrong_digest, usm_decryption_error (also the"
          + " other AES key extension), usm_not_in_time_window, usm_unsupported_security_level")
  void reasons() {
    try (FakeSnmpAgent agent =
        agent("ops", AuthProtocol.SHA1, AUTH, PrivProtocol.AES256_CISCO, PRIV)) {
      assertReason(
          agent,
          v3("nobody", AuthProtocol.SHA1, AUTH, PrivProtocol.AES256_CISCO, PRIV),
          SnmpException.USM_UNKNOWN_USER);
      assertReason(
          agent,
          v3("ops", AuthProtocol.SHA1, "wrong-" + AUTH, PrivProtocol.AES256_CISCO, PRIV),
          SnmpException.USM_WRONG_DIGEST);
      assertReason(
          agent,
          v3("ops", AuthProtocol.SHA1, AUTH, PrivProtocol.AES256_CISCO, "wrong-" + PRIV),
          SnmpException.USM_DECRYPTION_ERROR);
      // SHA-1 keys are 20 bytes: AES-256 needs the key extension, and the two differ.
      assertReason(
          agent,
          v3("ops", AuthProtocol.SHA1, AUTH, PrivProtocol.AES256_BLUMENTHAL, PRIV),
          SnmpException.USM_DECRYPTION_ERROR);
      assertReason(
          agent,
          v3("readonly", AuthProtocol.SHA1, AUTH, PrivProtocol.AES128, PRIV),
          SnmpException.USM_UNSUPPORTED_SECURITY_LEVEL);
      agent.notInTimeWindow(true);
      assertReason(
          agent,
          v3("ops", AuthProtocol.SHA1, AUTH, PrivProtocol.AES256_CISCO, PRIV),
          SnmpException.USM_NOT_IN_TIME_WINDOW);
      agent.notInTimeWindow(false);
      // The right key extension works.
      assertThat(
              assertDoesNotThrow(
                  agent, v3("ops", AuthProtocol.SHA1, AUTH, PrivProtocol.AES256_CISCO, PRIV)))
          .isTrue();
    }
  }

  private void assertReason(FakeSnmpAgent agent, SnmpCredential c, String reason) {
    DeviceSession s = open(transport, UUID.randomUUID(), agent, c, null, FAST);
    assertThatThrownBy(() -> s.get(List.of(UPTIME)))
        .isInstanceOfSatisfying(
            SnmpException.class,
            e -> {
              assertThat(e.reason()).isEqualTo(reason);
              assertThat(e.getMessage()).doesNotContain(AUTH).doesNotContain(PRIV);
            });
  }

  private boolean assertDoesNotThrow(FakeSnmpAgent agent, SnmpCredential c) {
    try {
      return !open(transport, UUID.randomUUID(), agent, c, null, FAST)
          .get(List.of(UPTIME))
          .isEmpty();
    } catch (SnmpException e) {
      throw new AssertionError(e.reason(), e);
    }
  }
}
