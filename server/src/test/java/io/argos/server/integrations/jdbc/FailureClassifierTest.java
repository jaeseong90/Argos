/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.jdbc.FailureClassifier.Stage;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * T-SV-142: connection and query failures become reason codes with a hint (ADR-0011 C-295 (4)), and
 * the detail never carries the password (SEC-100 (1)).
 */
@Tag("req:SEC-100")
@Tag("req:C-295")
class FailureClassifierTest {

  private static String reason(Throwable t, Vendor v) {
    return FailureClassifier.classify(t, v, Stage.CONNECT, null).reason();
  }

  @Test
  @DisplayName("T-SV-142a vendor SQL states and error codes")
  void vendorCodes() {
    assertThat(reason(new SQLException("x", "28P01"), Vendor.POSTGRESQL))
        .isEqualTo(Reasons.AUTH_FAILED);
    assertThat(
            reason(
                new SQLException(
                    "no pg_hba.conf entry for host, user, database, no encryption", "28000"),
                Vendor.POSTGRESQL))
        .isEqualTo(Reasons.TLS_REQUIRED);
    assertThat(reason(new SQLException("x", "3D000"), Vendor.POSTGRESQL))
        .isEqualTo(Reasons.DATABASE_NOT_FOUND);
    assertThat(reason(new SQLException("x", "53300"), Vendor.POSTGRESQL))
        .isEqualTo(Reasons.TOO_MANY_CONNECTIONS);
    assertThat(
            reason(
                new SQLException("The server does not support SSL.", "08004"), Vendor.POSTGRESQL))
        .isEqualTo(Reasons.TLS_UNSUPPORTED);
    assertThat(reason(new SQLException("denied", "28000", 1045), Vendor.MYSQL))
        .isEqualTo(Reasons.AUTH_FAILED);
    assertThat(reason(new SQLException("x", "08004", 1251), Vendor.MYSQL))
        .isEqualTo(Reasons.DRIVER_INCOMPATIBLE);
    assertThat(reason(new SQLException("x", "HY000", 3159), Vendor.MYSQL))
        .isEqualTo(Reasons.TLS_REQUIRED);
    assertThat(
            reason(
                new SQLException("Login failed for user 'x'.", "S0001", 18456), Vendor.SQLSERVER))
        .isEqualTo(Reasons.AUTH_FAILED);
    assertThat(reason(new SQLException("x", "S0001", 4060), Vendor.SQLSERVER))
        .isEqualTo(Reasons.DATABASE_NOT_FOUND);
    assertThat(reason(new SQLException("ORA-01017", "72000", 1017), Vendor.ORACLE))
        .isEqualTo(Reasons.AUTH_FAILED);
    assertThat(reason(new SQLException("ORA-28040", "99999", 28040), Vendor.ORACLE))
        .isEqualTo(Reasons.DRIVER_INCOMPATIBLE);
    assertThat(reason(new SQLException("ORA-12514", "08006", 12514), Vendor.ORACLE))
        .isEqualTo(Reasons.SERVICE_NOT_FOUND);
    assertThat(reason(new SQLException("ORA-28000", "99999", 28000), Vendor.ORACLE))
        .isEqualTo(Reasons.ACCOUNT_LOCKED);
  }

  @Test
  @DisplayName("T-SV-142b exception chains: unknown host, refused, timeouts, TLS verification")
  void chains() {
    assertThat(
            reason(
                new SQLException("io", "08001", new UnknownHostException("db.invalid")),
                Vendor.POSTGRESQL))
        .isEqualTo(Reasons.DNS_FAILED);
    assertThat(
            reason(
                new SQLException("io", "08001", new ConnectException("Connection refused")),
                Vendor.POSTGRESQL))
        .isEqualTo(Reasons.CONNECT_REFUSED);
    assertThat(
            reason(
                new SQLException("io", "08001", new SocketTimeoutException("connect timed out")),
                Vendor.MYSQL))
        .isEqualTo(Reasons.CONNECT_TIMEOUT);
    assertThat(
            FailureClassifier.classify(
                    new SQLTimeoutException("cancel"), Vendor.MYSQL, Stage.QUERY, null)
                .reason())
        .isEqualTo(Reasons.QUERY_TIMEOUT);
    assertThat(
            reason(
                new SQLException(
                    "ssl",
                    "08S01",
                    new SSLHandshakeException(
                        "PKIX path building failed: unable to find valid certification path")),
                Vendor.POSTGRESQL))
        .isEqualTo(Reasons.TLS_VERIFICATION_FAILED);
    assertThat(
            reason(
                new SQLException(
                    "ssl", "08S01", new SSLHandshakeException("no cipher suites in common")),
                Vendor.POSTGRESQL))
        .isEqualTo(Reasons.TLS_FAILED);
    // SQL Server puts the cause into the message only.
    assertThat(
            reason(
                new SQLException(
                    "The driver could not establish a secure connection to SQL Server by using Secure"
                        + " Sockets Layer (SSL) encryption. Error: \"PKIX path building failed\".",
                    "08S01"),
                Vendor.SQLSERVER))
        .isEqualTo(Reasons.TLS_VERIFICATION_FAILED);
    assertThat(
            reason(
                new SQLException(
                    "The TCP/IP connection to the host x, port 1 has failed. Error: \"Connection refused\"",
                    "08S01"),
                Vendor.SQLSERVER))
        .isEqualTo(Reasons.CONNECT_REFUSED);
    assertThat(reason(new IllegalStateException(), Vendor.POSTGRESQL))
        .isEqualTo(Reasons.UNKNOWN_ERROR);
    SQLException loop = new SQLException("loop");
    loop.initCause(new SQLException("inner", loop));
    assertThat(reason(loop, Vendor.POSTGRESQL)).isEqualTo(Reasons.UNKNOWN_ERROR);
  }

  @Test
  @DisplayName(
      "T-SV-142c the detail is one line of at most 300 characters without the password (plain,"
          + " URL-encoded or as password=...)")
  void scrub() {
    String password = "p@ss word&1";
    SQLException e =
        new SQLException(
            "FATAL: password authentication failed (sent "
                + password
                + ")\n url=jdbc:x?password=other;"
                + " encoded p%40ss+word%261 pwd: abc",
            "28P01");
    FailureClassifier.Failure f =
        FailureClassifier.classify(e, Vendor.POSTGRESQL, Stage.CONNECT, password);
    assertThat(f.detail())
        .doesNotContain(password)
        .doesNotContain("p%40ss+word%261")
        .doesNotContain("other")
        .doesNotContain("abc")
        .doesNotContain("\n")
        .contains("****");
    assertThat(f.hint()).isEqualTo(Reasons.hint(Reasons.AUTH_FAILED));
    assertThat(f.connectionBroken()).isTrue();
    assertThat(FailureClassifier.scrub("x".repeat(1000), null)).hasSize(300);
    assertThat(Reasons.HINTS).containsKey(Reasons.DRIVER_INCOMPATIBLE).hasSizeGreaterThan(30);
    assertThat(Reasons.hint("no_such_code")).isEqualTo(Reasons.hint(Reasons.UNKNOWN_ERROR));
  }

  @Test
  @DisplayName("T-SV-142d a query failure keeps the connection unless it broke")
  void broken() {
    assertThat(
            FailureClassifier.classify(
                    new SQLException("denied", "42501"), Vendor.POSTGRESQL, Stage.QUERY, null)
                .connectionBroken())
        .isFalse();
    assertThat(
            FailureClassifier.classify(
                    new SQLException("gone", "08006"), Vendor.POSTGRESQL, Stage.QUERY, null)
                .connectionBroken())
        .isTrue();
  }
}
