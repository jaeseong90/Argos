/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** SNMP4J's own log text is scrubbed before it reaches the server log (SEC-120, docs/24 2.4). */
@Tag("req:SEC-120")
@Tag("req:C-307")
class Snmp4jLoggingTest {

  @Test
  @DisplayName(
      "SNMP4J log text keeps no community, key, varbind value, hex dump or quoted string; it is cut"
          + " to 300 characters")
  void scrub() {
    String secret = "s3cr3t-community";
    String scrubbed =
        Snmp4jLogging.scrub(
            "Failed to send message to CommunityTarget[address=10.1.2.3/161,community="
                + secret
                + ",version=1] PDU VBS[1.3.6.1.2.1.1.1.0 = Linux; 1.3.6.1.2.1.1.5.0 = core-sw]"
                + " authenticationKey: 0a:1b:2c:3d:4e:5f "
                + "key=0123456789abcdef0123" // gitleaks:allow (test value)
                + " user 'alice'");
    assertThat(scrubbed)
        .doesNotContain(secret)
        .doesNotContain("Linux")
        .doesNotContain("core-sw")
        .doesNotContain("0a:1b:2c")
        .doesNotContain("0123456789abcdef")
        .doesNotContain("alice")
        .contains("Failed to send message");
    assertThat(Snmp4jLogging.scrub("1.3.6.1.2.1.1.5.0 = router-a, next"))
        .doesNotContain("router-a");
    assertThat(Snmp4jLogging.scrub("x".repeat(1000))).hasSize(Snmp4jLogging.MAX_MESSAGE);
    assertThat(Snmp4jLogging.scrub("line\nbreak")).doesNotContain("\n");
  }
}
