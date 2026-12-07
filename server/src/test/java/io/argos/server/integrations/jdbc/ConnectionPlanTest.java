/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.CaBundle;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.testing.fakeagent.TestCertificates;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T-SV-141: the JDBC URL and driver properties per vendor (docs/21 section 3.3, SEC-100): the
 * password is never in the URL or the settings, TLS modes map to each driver's switches, the CA
 * bundle becomes the only trust store, driver features that a hostile server could abuse are off.
 */
@Tag("req:SEC-100")
@Tag("req:C-295")
class ConnectionPlanTest {

  private static final String PASSWORD = "S3cret;pass=word&x";

  private static TargetSpec spec(
      Vendor vendor, String host, TlsMode tls, String service, String db) {
    return new TargetSpec(
        vendor, host, vendor.defaultPort(), service, db, "argos_mon", tls, null, null);
  }

  @Test
  @DisplayName(
      "T-SV-141a PostgreSQL: verify-full on the JVM trust store, read-only, timeouts, no GSS")
  void postgres() {
    ConnectionPlan p =
        ConnectionPlan.of(
            spec(Vendor.POSTGRESQL, "db1", TlsMode.VERIFY_FULL, null, "my db"), PASSWORD, null);
    assertThat(p.url()).isEqualTo("jdbc:postgresql://db1:5432/my%20db");
    assertThat(p.settings())
        .containsEntry("user", "argos_mon")
        .containsEntry("sslmode", "verify-full")
        .containsEntry("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory")
        .containsEntry("readOnly", "true")
        .containsEntry("readOnlyMode", "always")
        .containsEntry("gssEncMode", "disable")
        .containsEntry("ApplicationName", "argos-dbm")
        .containsEntry("connectTimeout", "10")
        .doesNotContainKey("password");
    assertThat(p.properties().getProperty("password")).isEqualTo(PASSWORD);
    assertThat(p.url() + p.settings() + p).doesNotContain(PASSWORD);
    assertThat(
            ConnectionPlan.of(
                    spec(Vendor.POSTGRESQL, "fd00:0:0:0:0:0:0:5", TlsMode.REQUIRE, null, null),
                    PASSWORD,
                    null)
                .url())
        .isEqualTo("jdbc:postgresql://[fd00:0:0:0:0:0:0:5]:5432/postgres");
    assertThat(
            ConnectionPlan.of(
                    spec(Vendor.POSTGRESQL, "db1", TlsMode.REQUIRE, null, null), PASSWORD, null)
                .settings())
        .containsEntry("sslmode", "require")
        .containsEntry("sslfactory", "org.postgresql.ssl.NonValidatingFactory");
    assertThat(
            ConnectionPlan.of(
                    spec(Vendor.POSTGRESQL, "db1", TlsMode.DISABLE, null, null), PASSWORD, null)
                .settings())
        .containsEntry("sslmode", "disable");
  }

  @Test
  @DisplayName(
      "T-SV-141b SQL Server: host and port as properties, SQL authentication only, never"
          + " ApplicationIntent=ReadOnly, encrypt and trustServerCertificate per mode")
  void sqlServer() {
    ConnectionPlan p =
        ConnectionPlan.of(
            spec(Vendor.SQLSERVER, "db1", TlsMode.VERIFY_FULL, null, "master"), PASSWORD, null);
    assertThat(p.url()).isEqualTo("jdbc:sqlserver://");
    assertThat(p.settings())
        .containsEntry("serverName", "db1")
        .containsEntry("portNumber", "1433")
        .containsEntry("databaseName", "master")
        .containsEntry("encrypt", "true")
        .containsEntry("trustServerCertificate", "false")
        .containsEntry("integratedSecurity", "false")
        .containsEntry("authentication", "SqlPassword")
        .doesNotContainKey("applicationIntent")
        .doesNotContainKey("password");
    assertThat(
            ConnectionPlan.of(
                    spec(Vendor.SQLSERVER, "db1", TlsMode.REQUIRE, null, null), PASSWORD, null)
                .settings())
        .containsEntry("trustServerCertificate", "true");
    assertThat(
            ConnectionPlan.of(
                    spec(Vendor.SQLSERVER, "db1", TlsMode.DISABLE, null, null), PASSWORD, null)
                .settings())
        .containsEntry("encrypt", "false");
  }

  @Test
  @DisplayName(
      "T-SV-141c MySQL: VERIFY_IDENTITY by default, no LOCAL INFILE, no deserialization, no"
          + " multi-queries, no public key retrieval")
  void mysql() {
    ConnectionPlan p =
        ConnectionPlan.of(
            spec(Vendor.MYSQL, "db1", TlsMode.VERIFY_FULL, null, null), PASSWORD, null);
    assertThat(p.url()).isEqualTo("jdbc:mysql://db1:3306/");
    assertThat(p.settings())
        .containsEntry("sslMode", "VERIFY_IDENTITY")
        .containsEntry("allowLoadLocalInfile", "false")
        .containsEntry("allowUrlInLocalInfile", "false")
        .containsEntry("autoDeserialize", "false")
        .containsEntry("allowMultiQueries", "false")
        .containsEntry("allowPublicKeyRetrieval", "false")
        .containsEntry("connectionAttributes", "program_name:argos-dbm");
    assertThat(
            ConnectionPlan.of(
                    spec(Vendor.MYSQL, "db1", TlsMode.DISABLE, null, null), PASSWORD, null)
                .settings())
        .containsEntry("sslMode", "DISABLED");
  }

  @Test
  @DisplayName(
      "T-SV-141d Oracle: TCPS with host name match for verify_full (RDS SSL option port 2484),"
          + " native network encryption required for native_encryption, plain TCP for disable")
  void oracle() {
    TargetSpec tcps =
        new TargetSpec(
            Vendor.ORACLE,
            "ora1",
            2484,
            "ORCL",
            null,
            "argos_mon",
            TlsMode.VERIFY_FULL,
            null,
            null);
    ConnectionPlan p = ConnectionPlan.of(tcps, PASSWORD, null);
    assertThat(p.url()).isEqualTo("jdbc:oracle:thin:@tcps://ora1:2484/ORCL");
    assertThat(p.settings())
        .containsEntry("oracle.net.ssl_server_dn_match", "true")
        .containsEntry("v$session.program", "argos-dbm")
        .doesNotContainKey("oracle.net.encryption_client");
    ConnectionPlan nne =
        ConnectionPlan.of(
            spec(Vendor.ORACLE, "ora1", TlsMode.NATIVE_ENCRYPTION, "ORCL", null), PASSWORD, null);
    assertThat(nne.url()).isEqualTo("jdbc:oracle:thin:@//ora1:1521/ORCL");
    assertThat(nne.settings())
        .containsEntry("oracle.net.encryption_client", "REQUIRED")
        .containsEntry("oracle.net.crypto_checksum_client", "REQUIRED");
    assertThat(nne.settings().get("oracle.net.crypto_checksum_types_client")).contains("SHA1");
    assertThat(
            ConnectionPlan.of(
                    spec(Vendor.ORACLE, "ora1", TlsMode.DISABLE, "ORCL", null), PASSWORD, null)
                .url())
        .isEqualTo("jdbc:oracle:thin:@//ora1:1521/ORCL");
  }

  @Test
  @DisplayName(
      "T-SV-141e a CA bundle becomes each driver's only trust store (PEM for pgjdbc, PKCS#12"
          + " otherwise; files 0600 in a 0700 directory where POSIX)")
  void caBundle(@TempDir Path dir) throws Exception {
    TestCertificates.TestPki pki = TestCertificates.generate(dir.resolve("pki"));
    CaBundle ca = CaBundle.parse(Files.readString(pki.caCertificate()));
    TrustFiles files = new TrustFiles(dir.resolve("work"));
    UUID id = UUID.randomUUID();
    TrustFiles.Trust trust = files.materialize(id, ca);
    assertThat(trust.pem()).exists();
    assertThat(Files.readString(trust.pem())).isEqualTo(ca.pem());
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (var in = Files.newInputStream(trust.pkcs12())) {
      store.load(in, trust.password().toCharArray());
    }
    assertThat(store.size()).isEqualTo(ca.certificates().size());
    if (Files.getFileStore(trust.pem()).supportsFileAttributeView("posix")) {
      assertThat(
              java.nio.file.attribute.PosixFilePermissions.toString(
                  Files.getPosixFilePermissions(trust.pem())))
          .isEqualTo("rw-------");
      assertThat(
              java.nio.file.attribute.PosixFilePermissions.toString(
                  Files.getPosixFilePermissions(files.directory())))
          .isEqualTo("rwx------");
    }
    for (Vendor v : Vendor.values()) {
      TargetSpec s =
          new TargetSpec(
              v,
              "db1",
              v.defaultPort(),
              v == Vendor.ORACLE ? "ORCL" : null,
              null,
              "mon",
              TlsMode.VERIFY_FULL,
              ca,
              null);
      var settings = ConnectionPlan.of(s, PASSWORD, trust).settings();
      switch (v) {
        case POSTGRESQL ->
            assertThat(settings)
                .containsEntry("sslrootcert", trust.pem().toString())
                .doesNotContainKey("sslfactory");
        case SQLSERVER ->
            assertThat(settings)
                .containsEntry("trustStore", trust.pkcs12().toString())
                .containsEntry("trustStoreType", "PKCS12");
        case MYSQL ->
            assertThat(settings)
                .containsEntry("trustCertificateKeyStoreUrl", trust.pkcs12().toUri().toString())
                .containsEntry("fallbackToSystemTrustStore", "false");
        case ORACLE ->
            assertThat(settings)
                .containsEntry("javax.net.ssl.trustStore", trust.pkcs12().toString());
      }
    }
    TargetSpec withCa =
        new TargetSpec(Vendor.MYSQL, "db1", 3306, null, null, "mon", TlsMode.VERIFY_FULL, ca, null);
    assertThatThrownBy(() -> ConnectionPlan.of(withCa, PASSWORD, null))
        .isInstanceOf(IllegalArgumentException.class);
    // A replaced bundle and a deleted target leave no files behind.
    files.retain(Set.of());
    assertThat(trust.pem()).doesNotExist();
    assertThat(trust.pkcs12()).doesNotExist();
  }
}
