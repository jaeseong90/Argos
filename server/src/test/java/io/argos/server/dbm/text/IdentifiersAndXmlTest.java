/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm.text;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Operational identifiers and XML masking (docs/21 section 6, ADR-0011 C-306). */
@Tag("req:C-306")
class IdentifiersAndXmlTest {

  private static final String SENTINEL = "ARGOSSEED7731";

  @Test
  @DisplayName(
      "T-SV-154a client addresses follow the IP collection mode: off keeps nothing, masked"
          + " zeroes the last IPv4 octet and the low IPv6 bits and drops ports, full drops the port"
          + " only")
  void clientAddress() {
    assertThat(Identifiers.clientAddress("10.1.2.3", "off")).isEmpty();
    assertThat(Identifiers.clientAddress("10.1.2.3", "masked")).isEqualTo("10.1.2.0");
    assertThat(Identifiers.clientAddress("10.1.2.3:51234", "masked")).isEqualTo("10.1.2.0");
    assertThat(Identifiers.clientAddress("10.1.2.3:51234", "full")).isEqualTo("10.1.2.3");
    String v6 = Identifiers.clientAddress("[2001:db8:1:2:3:4:5:6]:5432", "masked");
    assertThat(v6).startsWith("2001:db8:1").doesNotContain(":5:6").doesNotContain("5432");
    assertThat(Identifiers.clientAddress(null, "full")).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-154b setting names that say they hold a secret keep **** (password, token,"
          + " secret, *_key words), others keep their value; identifiers lose control characters"
          + " and are bounded")
  void secretsAndClean() {
    for (String name :
        new String[] {
          "ssl_passphrase_command", "ldap.bind.password", "api_token", "tde_master_key", "SECRET"
        }) {
      assertThat(Identifiers.secretSetting(name)).as(name).isTrue();
    }
    for (String name : new String[] {"shared_buffers", "max_connections", "password_encryption"}) {
      assertThat(Identifiers.secretSetting(name)).as(name).isEqualTo(name.contains("password"));
    }
    assertThat(Identifiers.secretSetting("key_buffer_size")).isFalse();
    assertThat(Identifiers.clean("app\u0000name\n")).isEqualTo("appname");
    assertThat(Identifiers.clean("x".repeat(1000)))
        .hasSizeLessThanOrEqualTo(Identifiers.MAX_IDENTIFIER);
  }

  @Test
  @DisplayName(
      "T-SV-154c a SQL Server deadlock report is masked: the statements of inputbuf and frame"
          + " lose their literals, structure (processes, resources, ids) stays; no entity"
          + " expansion; an unterminated document is not kept")
  void deadlockXml() {
    String xml =
        "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e \"boom\">]><deadlock><victim-list>"
            + "<victimProcess id=\"process1\"/></victim-list><process-list><process"
            + " id=\"process1\" spid=\"55\" loginname=\"app\"><executionStack><frame"
            + " procname=\"adhoc\">UPDATE accounts SET balance = 10 WHERE owner = '"
            + SENTINEL
            + "'</frame></executionStack><inputbuf>UPDATE accounts SET balance = 10 WHERE owner"
            + " = N'"
            + SENTINEL
            + "' &amp;e;</inputbuf></process></process-list><resource-list><keylock"
            + " dbid=\"5\" objectname=\"shop.dbo.accounts\" mode=\"X\"/></resource-list>"
            + "<!-- "
            + SENTINEL
            + " --></deadlock>";
    String masked = XmlMasker.mask(xml, SqlSignatures.dialect(Vendor.SQLSERVER));
    assertThat(masked).isNotNull();
    assertThat(masked).doesNotContain(SENTINEL).doesNotContain("boom");
    assertThat(masked).contains("process1", "shop.dbo.accounts", "UPDATE accounts");
    assertThat(XmlMasker.mask("<deadlock><process id=\"p", 0)).isNull();
  }
}
