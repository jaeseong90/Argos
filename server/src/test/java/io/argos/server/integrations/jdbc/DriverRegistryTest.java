/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.jdbc.DriverSupport.Support;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T-SV-143: the JDBC drivers (ADR-0011 C-295 (4) with the PM update on versions; docs/21 section
 * 5.3): shipped PostgreSQL and SQL Server drivers, several versions per vendor in the driver
 * directory, automatic selection by server version, explicit selection, isolated class loaders,
 * file names, versions and SHA-256 for administrators, unsafe and unsupported jars refused.
 *
 * <p>The directory drivers are tiny stand-ins compiled at test time with the real class names
 * ({@code com.mysql.cj.jdbc.Driver}, {@code oracle.jdbc.OracleDriver}); no vendor jar is used.
 */
@Tag("req:C-295")
@Tag("req:SEC-100")
class DriverRegistryTest {

  @TempDir static Path classes;

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC);

  @BeforeAll
  static void compileStandIns() throws IOException {
    compile("com.mysql.cj.jdbc", "Driver", "jdbc:mysql:");
    compile("oracle.jdbc", "OracleDriver", "jdbc:oracle:");
  }

  @Test
  @DisplayName("T-SV-143a no directory: the shipped PostgreSQL and SQL Server drivers only")
  void shippedOnly(@TempDir Path dir) throws Exception {
    DriverRegistry r = registry(dir.resolve("missing"));
    DriverRegistry.Scan scan = r.scan(true);
    assertThat(scan.directoryState()).isEqualTo("missing");
    assertThat(scan.of(Vendor.POSTGRESQL))
        .singleElement()
        .satisfies(
            c -> {
              assertThat(c.id()).isEqualTo("shipped");
              assertThat(c.usable()).isTrue();
              assertThat(c.version()).startsWith("42.");
              assertThat(c.supportedServers()).isEqualTo("8.4+");
            });
    assertThat(scan.of(Vendor.SQLSERVER))
        .singleElement()
        .satisfies(
            c -> {
              assertThat(c.id()).isEqualTo("shipped");
              assertThat(c.usable()).as("mssql-jdbc is on the class path").isTrue();
              assertThat(c.supportedServers()).isEqualTo("13.0+ (11.0 unverified)");
            });
    assertThat(scan.of(Vendor.MYSQL)).isEmpty();
    assertThatThrownBy(() -> r.select(Vendor.MYSQL, null, null))
        .isInstanceOfSatisfying(
            DriverRegistry.DriverUnavailableException.class,
            e -> assertThat(e.reason()).isEqualTo(Reasons.DRIVER_MISSING));
    assertThat(r.select(Vendor.POSTGRESQL, null, "9.6").candidateId()).isEqualTo("shipped");
    r.close();
  }

  @Test
  @DisplayName(
      "T-SV-143b several MySQL drivers: automatic selection by server version (8.0 for 5.6/5.7, 9.x"
          + " for 8.0+), the newest while the version is unknown, explicit selection")
  void severalVersions(@TempDir Path dir) throws Exception {
    Path d8 = jar(dir, "mysql-connector-j-8.0.33.jar", "8.0.33", "com/mysql/cj/jdbc/Driver");
    jar(dir, "mysql-connector-j-9.1.0.jar", "9.1.0", "com/mysql/cj/jdbc/Driver");
    jar(dir, "mariadb-java-client-3.4.1.jar", "3.4.1", "org/mariadb/jdbc/Driver");
    jar(dir, "commons-lang3-3.17.0.jar", "3.17.0", "org/apache/commons/lang3/StringUtils");
    Files.writeString(dir.resolve("README.txt"), "not a jar");
    DriverRegistry r = registry(dir);
    DriverRegistry.Scan scan = r.scan(true);
    assertThat(scan.directoryState()).isIn("ok", "insecure_permissions");
    assertThat(scan.of(Vendor.MYSQL))
        .extracting(DriverRegistry.Candidate::id)
        .containsExactly("mysql-connector-j-9.1.0.jar", "mysql-connector-j-8.0.33.jar");
    DriverRegistry.Candidate c8 = scan.of(Vendor.MYSQL).get(1);
    assertThat(c8.version()).isEqualTo("8.0.33");
    assertThat(c8.supportedServers()).isEqualTo("5.7+ (5.6 unverified)");
    assertThat(c8.jar().sha256()).isEqualTo(sha256(d8));
    assertThat(scan.ignored())
        .extracting(j -> j.file() + ":" + j.note())
        .containsExactlyInAnyOrder(
            "commons-lang3-3.17.0.jar:not_a_driver",
            "mariadb-java-client-3.4.1.jar:unsupported_driver");

    assertThat(r.autoOrder(Vendor.MYSQL, "5.6"))
        .extracting(DriverRegistry.DriverHandle::candidateId)
        .containsExactly("mysql-connector-j-8.0.33.jar", "mysql-connector-j-9.1.0.jar");
    assertThat(r.autoOrder(Vendor.MYSQL, "5.7").get(0).candidateId())
        .isEqualTo("mysql-connector-j-8.0.33.jar");
    assertThat(r.autoOrder(Vendor.MYSQL, "8.0").get(0).candidateId())
        .isEqualTo("mysql-connector-j-9.1.0.jar");
    assertThat(r.select(Vendor.MYSQL, null, null).candidateId())
        .isEqualTo("mysql-connector-j-9.1.0.jar");
    DriverRegistry.DriverHandle explicit =
        r.select(Vendor.MYSQL, "mysql-connector-j-8.0.33.jar", "8.4");
    assertThat(explicit.candidateId()).isEqualTo("mysql-connector-j-8.0.33.jar");
    assertThat(explicit.support("8.4")).isEqualTo(Support.SUPPORTED);
    assertThat(explicit.support("5.5")).isEqualTo(Support.UNSUPPORTED);
    assertThatThrownBy(() -> r.select(Vendor.MYSQL, "mysql-connector-j-5.1.49.jar", null))
        .isInstanceOfSatisfying(
            DriverRegistry.DriverUnavailableException.class,
            e -> {
              assertThat(e.reason()).isEqualTo(Reasons.DRIVER_MISSING);
              assertThat(e.detail()).contains("mysql-connector-j-5.1.49.jar");
            });

    // Isolation: the driver's loader sees the platform (java.sql) but no server class.
    ClassLoader loader = explicit.driver().getClass().getClassLoader();
    assertThat(loader.getParent()).isSameAs(ClassLoader.getPlatformClassLoader());
    assertThatThrownBy(() -> loader.loadClass(DriverRegistry.class.getName()))
        .isInstanceOf(ClassNotFoundException.class);
    assertThat(explicit.driver().acceptsURL("jdbc:mysql://x")).isTrue();
    r.close();
  }

  @Test
  @DisplayName(
      "T-SV-143c Oracle: ojdbc8 19.x for 11g/12c next to ojdbc11 23.x for 19c+, orai18n joins the"
          + " drivers of its major version; changed jars give a new generation")
  void oracle(@TempDir Path dir) throws Exception {
    jar(dir, "ojdbc8-19.21.0.0.jar", "19.21.0.0.0", "oracle/jdbc/OracleDriver");
    Path j23 = jar(dir, "ojdbc11-23.6.0.24.10.jar", "23.6.0.24.10", "oracle/jdbc/OracleDriver");
    jar(dir, "orai18n-19.21.0.0.jar", "19.21.0.0.0", "oracle/i18n/text/OraCharset");
    DriverRegistry r = registry(dir);
    List<DriverRegistry.Candidate> oracle = r.scan(true).of(Vendor.ORACLE);
    assertThat(oracle)
        .extracting(DriverRegistry.Candidate::id)
        .containsExactly("ojdbc11-23.6.0.24.10.jar", "ojdbc8-19.21.0.0.jar");
    assertThat(oracle.get(0).helpers()).isEmpty();
    assertThat(oracle.get(1).helpers())
        .extracting(DriverRegistry.JarInfo::file)
        .containsExactly("orai18n-19.21.0.0.jar");
    assertThat(oracle.get(0).supportedServers()).isEqualTo("19.0+");
    assertThat(oracle.get(1).supportedServers()).isEqualTo("11.2+");
    assertThat(r.select(Vendor.ORACLE, null, "11.2").candidateId())
        .isEqualTo("ojdbc8-19.21.0.0.jar");
    assertThat(r.select(Vendor.ORACLE, null, "19.0").candidateId())
        .isEqualTo("ojdbc11-23.6.0.24.10.jar");
    assertThat(r.autoOrder(Vendor.ORACLE, "11.2"))
        .extracting(DriverRegistry.DriverHandle::candidateId)
        .as("23.x does not support 11g: last")
        .containsExactly("ojdbc8-19.21.0.0.jar", "ojdbc11-23.6.0.24.10.jar");

    long before = r.select(Vendor.ORACLE, "ojdbc11-23.6.0.24.10.jar", null).generation();
    // A matching orai18n changes the jars of ojdbc11 (a replaced jar does the same; Windows keeps
    // a loaded jar locked, so the test adds one instead of rewriting it).
    jar(dir, "orai18n-23.6.0.24.10.jar", "23.6.0.24.10", "oracle/i18n/text/OraCharset");
    assertThat(j23).exists();
    r.scan(true);
    assertThat(r.select(Vendor.ORACLE, "ojdbc11-23.6.0.24.10.jar", null).generation())
        .isGreaterThan(before);
    r.close();
  }

  @Test
  @DisplayName(
      "T-SV-143d POSIX: a jar or directory writable by others is not loaded (driver_insecure)")
  void insecure(@TempDir Path dir) throws Exception {
    assumeTrue(
        Files.getFileStore(dir).supportsFileAttributeView("posix"),
        "POSIX permissions are not available on this file system");
    Path j = jar(dir, "mysql-connector-j-9.1.0.jar", "9.1.0", "com/mysql/cj/jdbc/Driver");
    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
    Files.setPosixFilePermissions(j, PosixFilePermissions.fromString("rw-rw-rw-"));
    DriverRegistry r = registry(dir);
    assertThat(r.scan(true).of(Vendor.MYSQL))
        .singleElement()
        .satisfies(c -> assertThat(c.reason()).isEqualTo(Reasons.DRIVER_INSECURE));
    assertThatThrownBy(() -> r.select(Vendor.MYSQL, null, null))
        .isInstanceOfSatisfying(
            DriverRegistry.DriverUnavailableException.class,
            e -> assertThat(e.reason()).isEqualTo(Reasons.DRIVER_INSECURE));
    r.close();
  }

  @Test
  @DisplayName("T-SV-143e the support table follows the vendors' matrices")
  void supportTable() {
    assertThat(DriverSupport.support(Vendor.SQLSERVER, "13.4.0.jre11", "16.0"))
        .isEqualTo(Support.SUPPORTED);
    assertThat(DriverSupport.support(Vendor.SQLSERVER, "13.4.0.jre11", "12.0"))
        .isEqualTo(Support.UNVERIFIED);
    assertThat(DriverSupport.support(Vendor.SQLSERVER, "13.4.0.jre11", "10.50"))
        .isEqualTo(Support.UNSUPPORTED);
    assertThat(DriverSupport.support(Vendor.SQLSERVER, "11.2.3", "11.0"))
        .isEqualTo(Support.SUPPORTED);
    assertThat(DriverSupport.support(Vendor.ORACLE, "23.6.0.24.10", "11.2"))
        .isEqualTo(Support.UNSUPPORTED);
    assertThat(DriverSupport.support(Vendor.ORACLE, "21.15", "12.1")).isEqualTo(Support.SUPPORTED);
    assertThat(DriverSupport.support(Vendor.ORACLE, "19.21.0.0.0", "11.2"))
        .isEqualTo(Support.SUPPORTED);
    assertThat(DriverSupport.support(Vendor.MYSQL, "9.1.0", "5.7")).isEqualTo(Support.UNVERIFIED);
    assertThat(DriverSupport.support(Vendor.MYSQL, "9.1.0", "5.6")).isEqualTo(Support.UNSUPPORTED);
    assertThat(DriverSupport.support(Vendor.POSTGRESQL, "42.7.14", "9.6"))
        .isEqualTo(Support.SUPPORTED);
    assertThat(DriverSupport.support(Vendor.POSTGRESQL, "42.7.14", null))
        .isEqualTo(Support.UNKNOWN);
    assertThat(DriverSupport.support(Vendor.MYSQL, "5.1.49", "5.7")).isEqualTo(Support.UNKNOWN);
    assertThat(DriverSupport.describe(Vendor.ORACLE, "nonsense")).isNull();
  }

  private static DriverRegistry registry(Path dir) {
    return new DriverRegistry(dir, CLOCK, DriverRegistryTest.class.getClassLoader());
  }

  private static void compile(String pkg, String name, String prefix) throws IOException {
    Path src = classes.resolve("src").resolve(pkg.replace('.', '/')).resolve(name + ".java");
    Files.createDirectories(src.getParent());
    Files.writeString(
        src,
        "package "
            + pkg
            + ";\n"
            + "public class "
            + name
            + " implements java.sql.Driver {\n"
            + "  public java.sql.Connection connect(String url, java.util.Properties info) { return null; }\n"
            + "  public boolean acceptsURL(String url) { return url.startsWith(\""
            + prefix
            + "\"); }\n"
            + "  public java.sql.DriverPropertyInfo[] getPropertyInfo(String u, java.util.Properties i) {"
            + " return new java.sql.DriverPropertyInfo[0]; }\n"
            + "  public int getMajorVersion() { return 1; }\n"
            + "  public int getMinorVersion() { return 0; }\n"
            + "  public boolean jdbcCompliant() { return false; }\n"
            + "  public java.util.logging.Logger getParentLogger() { return java.util.logging.Logger.getGlobal(); }\n"
            + "}\n",
        StandardCharsets.UTF_8);
    JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
    int exit =
        javac.run(
            null,
            null,
            null,
            "--release",
            "11",
            "-d",
            classes.resolve("out").toString(),
            src.toString());
    assertThat(exit).isZero();
  }

  /** A jar with a manifest version and the given entries (compiled stand-ins where they exist). */
  private static Path jar(Path dir, String file, String version, String... entries)
      throws IOException {
    Manifest m = new Manifest();
    m.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
    m.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, version);
    Path out = dir.resolve(file);
    try (OutputStream os = Files.newOutputStream(out);
        JarOutputStream jar = new JarOutputStream(os, m)) {
      for (String entry : entries) {
        jar.putNextEntry(new JarEntry(entry + ".class"));
        Path compiled = classes.resolve("out").resolve(entry + ".class");
        jar.write(Files.exists(compiled) ? Files.readAllBytes(compiled) : new byte[] {1, 2, 3});
        jar.closeEntry();
      }
    }
    return out;
  }

  private static String sha256(Path p) throws Exception {
    return HexFormat.of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
  }
}
