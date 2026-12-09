/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.credentials;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.ndm.device.AddressRules;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Credential rules (docs/24 sections 3.2, 3.3; SEC-120; T-SV-305a,c,d,e). */
@Tag("req:C-307")
@Tag("req:SEC-120")
class CredentialRulesTest {

  private static StoredCredential cred(String name, int priority, String scope, boolean poll) {
    return new StoredCredential(
        UUID.randomUUID(),
        name,
        SnmpVersion.V2C,
        poll,
        !poll,
        "env",
        null,
        null,
        null,
        null,
        null,
        null,
        List.of(AddressRange.parse(scope)),
        priority,
        Instant.EPOCH,
        Instant.EPOCH);
  }

  private final CredentialService service =
      new CredentialService(null, null, null, Clock.systemUTC());

  @Test
  @DisplayName(
      "T-SV-305a an address outside the pinned credential's scope gets no credential"
          + " (credential_out_of_scope, never sent)")
  void outOfScope() {
    StoredCredential c = cred("core", 10, "10.1.0.0/16", true);
    CredentialService.Candidates r =
        service.candidates(AddressRules.parse("192.0.2.1"), c.id(), null, List.of(c));
    assertThat(r.list()).isEmpty();
    assertThat(r.outOfScope()).isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-305c automatic selection: polling credentials in scope by priority, the learnt one"
          + " first, at most 5")
  void automatic() {
    StoredCredential a = cred("a", 30, "10.0.0.0/8", true);
    StoredCredential b = cred("b", 10, "10.0.0.0/8", true);
    StoredCredential trapOnly = cred("t", 1, "10.0.0.0/8", false);
    StoredCredential other = cred("o", 1, "172.16.0.0/12", true);
    List<StoredCredential> more = new java.util.ArrayList<>(List.of(a, b, trapOnly, other));
    for (int i = 0; i < 6; i++) {
      more.add(cred("x" + i, 100 + i, "10.0.0.0/8", true));
    }
    CredentialService.Candidates r =
        service.candidates(AddressRules.parse("10.9.9.9"), null, a.id(), more);
    assertThat(r.list()).hasSize(5);
    assertThat(r.list().get(0)).isEqualTo(a);
    assertThat(r.list().get(1)).isEqualTo(b);
    assertThat(r.list()).doesNotContain(trapOnly, other);
  }

  @Test
  @DisplayName(
      "T-SV-305d protocol names: aes192, aes256, 3des and empty names refused; weak protocols and"
          + " authNoPriv warn")
  void protocols() {
    assertThatThrownBy(() -> PrivProtocol.of("aes192"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PrivProtocol.of("aes256"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> PrivProtocol.of("3des")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> AuthProtocol.of("")).isInstanceOf(IllegalArgumentException.class);
    assertThat(PrivProtocol.of("AES256-CISCO")).isEqualTo(PrivProtocol.AES256_CISCO);
    assertThat(PrivProtocol.AES192_BLUMENTHAL.otherExtension())
        .isEqualTo(PrivProtocol.AES192_CISCO);
    StoredCredential weak =
        new StoredCredential(
            UUID.randomUUID(),
            "w",
            SnmpVersion.V3,
            true,
            false,
            null,
            "u",
            AuthProtocol.MD5,
            "env",
            null,
            null,
            null,
            List.of(AddressRange.parse("10.0.0.0/8")),
            1,
            Instant.EPOCH,
            Instant.EPOCH);
    assertThat(CredentialService.warnings(weak)).containsExactly("weak_auth", "v3_no_privacy");
    assertThat(CredentialService.warnings(cred("c", 1, "10.0.0.0/8", true)))
        .containsExactly("v2c_plaintext");
    assertThat(
            CredentialService.covers(
                List.of(AddressRange.parse("10.0.0.0/8")),
                List.of(AddressRange.parse("10.1.0.0/16"))))
        .isTrue();
    assertThat(
            CredentialService.covers(
                List.of(AddressRange.parse("10.1.0.0/16")),
                List.of(AddressRange.parse("10.0.0.0/8"))))
        .as("wider: secrets again")
        .isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-305e secrets never print and are overwritten on destroy; noAuthNoPriv cannot be built")
  void secrets() {
    SecretBytes community = SecretBytes.ofUtf8("s3cret-community");
    SnmpCredential c =
        new SnmpCredential(
            UUID.randomUUID(),
            "n",
            SnmpVersion.V2C,
            true,
            false,
            List.of(AddressRange.parse("10.0.0.0/8")),
            community,
            null,
            null,
            null,
            null,
            null,
            null,
            1);
    assertThat(c.toString()).doesNotContain("s3cret").contains("****");
    assertThat(
            community.matches("s3cret-community".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
        .isTrue();
    c.destroy();
    assertThat(community.isDestroyed()).isTrue();
    assertThatThrownBy(community::bytes).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () ->
                new SnmpCredential(
                    UUID.randomUUID(),
                    "n",
                    SnmpVersion.V3,
                    true,
                    false,
                    List.of(AddressRange.parse("10.0.0.0/8")),
                    null,
                    "user",
                    null,
                    null,
                    null,
                    null,
                    null,
                    1))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
