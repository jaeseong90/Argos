/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;

/**
 * The JDBC URL and driver properties of one connection to a monitored database (docs/21 section
 * 3.3, SEC-100). The URL carries only validated host, port, service and database values ({@code
 * TargetRules}); the account and the password are driver properties, never part of the URL, so a
 * driver message that quotes the URL does not show them.
 *
 * <p>Common to every vendor: connect and login timeouts of 10 to 15 seconds, a socket timeout of 30
 * seconds, the program name {@value #PROGRAM}, no ambient credentials (Kerberos, integrated
 * authentication), and the TLS mode mapped to the driver's own switches: the JVM trust store, or
 * the target's CA bundle ({@link TrustFiles.Trust}) as the only trusted CAs. Oracle's {@link
 * TlsMode#NATIVE_ENCRYPTION} requires the server's native encryption and checksums instead of TCPS.
 */
public final class ConnectionPlan {

  /** The program or application name the database shows for the monitoring session. */
  public static final String PROGRAM = "argos-dbm";

  private final String url;
  private final Map<String, String> settings;
  private final String password;

  private ConnectionPlan(String url, Map<String, String> settings, String password) {
    this.url = url;
    this.settings = Collections.unmodifiableMap(new TreeMap<>(settings));
    this.password = password;
  }

  /**
   * The plan of a spec with its password.
   *
   * @param trust the files of the spec's CA bundle (required when it has one), or null
   */
  public static ConnectionPlan of(
      TargetSpec spec, String password, TrustFiles.@Nullable Trust trust) {
    if (spec.caBundle() != null && trust == null) {
      throw new IllegalArgumentException("the spec has a CA bundle: its trust files are required");
    }
    TrustFiles.Trust t = spec.caBundle() == null ? null : trust;
    Map<String, String> p = new TreeMap<>();
    p.put("user", spec.username());
    String url =
        switch (spec.vendor()) {
          case POSTGRESQL -> postgres(spec, t, p);
          case SQLSERVER -> sqlServer(spec, t, p);
          case MYSQL -> mysql(spec, t, p);
          case ORACLE -> oracle(spec, t, p);
        };
    return new ConnectionPlan(url, p, password);
  }

  /** The JDBC URL (no credentials). */
  public String url() {
    return url;
  }

  /** The driver properties without the password (tests, diagnostics). */
  public Map<String, String> settings() {
    return settings;
  }

  /** The driver properties with the password, for {@code Driver.connect} only. */
  Properties properties() {
    Properties props = new Properties();
    props.putAll(settings);
    props.setProperty("password", password);
    return props;
  }

  @Override
  public String toString() {
    return "ConnectionPlan[" + url + "]";
  }

  private static String hostForUrl(String host) {
    return host.indexOf(':') >= 0 ? "[" + host + "]" : host;
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static String postgres(
      TargetSpec spec, TrustFiles.@Nullable Trust trust, Map<String, String> p) {
    p.put("ApplicationName", PROGRAM);
    p.put("connectTimeout", "10");
    p.put("loginTimeout", "15");
    p.put("socketTimeout", "30");
    p.put("tcpKeepAlive", "true");
    p.put("readOnly", "true");
    p.put("readOnlyMode", "always");
    // No GSSAPI (Kerberos) negotiation: only the account and password of the target are used.
    p.put("gssEncMode", "disable");
    switch (spec.tlsMode()) {
      case VERIFY_FULL -> {
        p.put("sslmode", "verify-full");
        if (trust != null) {
          // The bundle as the root certificates (the driver's default factory reads PEM).
          p.put("sslrootcert", trust.pem().toString());
        } else {
          // The JVM trust store (not ~/.postgresql/root.crt); the driver verifies the host name.
          p.put("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
        }
      }
      case REQUIRE -> {
        p.put("sslmode", "require");
        p.put("sslfactory", "org.postgresql.ssl.NonValidatingFactory");
      }
      case NATIVE_ENCRYPTION, DISABLE -> p.put("sslmode", "disable");
    }
    String db = spec.database() == null ? "postgres" : spec.database();
    return "jdbc:postgresql://" + hostForUrl(spec.host()) + ":" + spec.port() + "/" + encode(db);
  }

  private static String sqlServer(
      TargetSpec spec, TrustFiles.@Nullable Trust trust, Map<String, String> p) {
    // Host and port as properties: IPv6 addresses need no URL syntax.
    p.put("serverName", spec.host());
    p.put("portNumber", Integer.toString(spec.port()));
    if (spec.database() != null) {
      p.put("databaseName", spec.database());
    }
    p.put("applicationName", PROGRAM);
    p.put("loginTimeout", "15");
    p.put("socketTimeout", "30000");
    p.put("integratedSecurity", "false");
    p.put("authentication", "SqlPassword");
    // Never ApplicationIntent=ReadOnly: an availability group listener would route the session
    // to a secondary replica, and Argos would monitor another server than the one registered.
    switch (spec.tlsMode()) {
      case VERIFY_FULL -> {
        p.put("encrypt", "true");
        p.put("trustServerCertificate", "false");
        if (trust != null) {
          p.put("trustStore", trust.pkcs12().toString());
          p.put("trustStoreType", "PKCS12");
          p.put("trustStorePassword", trust.password());
        }
      }
      case REQUIRE -> {
        p.put("encrypt", "true");
        p.put("trustServerCertificate", "true");
      }
      case NATIVE_ENCRYPTION, DISABLE -> p.put("encrypt", "false");
    }
    return "jdbc:sqlserver://";
  }

  private static String mysql(
      TargetSpec spec, TrustFiles.@Nullable Trust trust, Map<String, String> p) {
    p.put("connectTimeout", "10000");
    p.put("socketTimeout", "30000");
    p.put("tcpKeepAlive", "true");
    p.put("connectionAttributes", "program_name:" + PROGRAM);
    p.put("readOnlyPropagatesToServer", "true");
    // Driver features that read files or deserialize data are off (they are the classic
    // Connector/J attack surface of a hostile server).
    p.put("allowLoadLocalInfile", "false");
    p.put("allowUrlInLocalInfile", "false");
    p.put("autoDeserialize", "false");
    p.put("allowMultiQueries", "false");
    // No RSA public key fetched from an unauthenticated server (caching_sha2_password over plain
    // TCP): use TLS instead.
    p.put("allowPublicKeyRetrieval", "false");
    p.put(
        "sslMode",
        switch (spec.tlsMode()) {
          case VERIFY_FULL -> "VERIFY_IDENTITY";
          case REQUIRE -> "REQUIRED";
          case NATIVE_ENCRYPTION, DISABLE -> "DISABLED";
        });
    if (trust != null) {
      p.put("trustCertificateKeyStoreUrl", trust.pkcs12().toUri().toString());
      p.put("trustCertificateKeyStoreType", "PKCS12");
      p.put("trustCertificateKeyStorePassword", trust.password());
      p.put("fallbackToSystemTrustStore", "false");
    }
    String db = spec.database() == null ? "" : encode(spec.database());
    return "jdbc:mysql://" + hostForUrl(spec.host()) + ":" + spec.port() + "/" + db;
  }

  private static String oracle(
      TargetSpec spec, TrustFiles.@Nullable Trust trust, Map<String, String> p) {
    p.put("oracle.net.CONNECT_TIMEOUT", "10000");
    p.put("oracle.jdbc.ReadTimeout", "30000");
    p.put("v$session.program", PROGRAM);
    p.put("oracle.jdbc.fanEnabled", "false");
    p.put("oracle.jdbc.timezoneAsRegion", "false");
    String prefix = "//";
    switch (spec.tlsMode()) {
      case VERIFY_FULL -> {
        // The TCPS listener (RDS for Oracle: the SSL option, usually port 2484).
        prefix = "tcps://";
        p.put("oracle.net.ssl_server_dn_match", "true");
        if (trust != null) {
          p.put("javax.net.ssl.trustStore", trust.pkcs12().toString());
          p.put("javax.net.ssl.trustStoreType", "PKCS12");
          p.put("javax.net.ssl.trustStorePassword", trust.password());
        }
      }
      case NATIVE_ENCRYPTION -> {
        // Oracle native network encryption (RDS option NATIVE_NETWORK_ENCRYPTION): the session
        // is refused unless the server encrypts and checksums it. SHA1 last for Oracle 11g.
        p.put("oracle.net.encryption_client", "REQUIRED");
        p.put("oracle.net.encryption_types_client", "( AES256, AES192, AES128 )");
        p.put("oracle.net.crypto_checksum_client", "REQUIRED");
        p.put("oracle.net.crypto_checksum_types_client", "( SHA512, SHA384, SHA256, SHA1 )");
      }
      case REQUIRE, DISABLE -> {
        // plain TCP (REQUIRE is refused for Oracle by TargetRules)
      }
    }
    return "jdbc:oracle:thin:@"
        + prefix
        + hostForUrl(spec.host())
        + ":"
        + spec.port()
        + "/"
        + spec.oracleService();
  }
}
