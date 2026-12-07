/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.testing.fakeagent.TestCertificates;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T-SV-140: validation of a monitored database's fields (ADR-0011 C-295 (4), SEC-100): every value
 * that reaches a JDBC URL is restricted, hosts are not resolved, the AWS fields follow the variant,
 * and the CA bundle holds certificates only.
 */
@Tag("req:SEC-100")
@Tag("req:C-295")
class TargetRulesTest {

  private static String code(Runnable r) {
    try {
      r.run();
    } catch (TargetRules.Invalid e) {
      return e.field() + ":" + e.code();
    }
    return "ok";
  }

  @Test
  @DisplayName(
      "T-SV-140a hosts: DNS names, IPv4 and IPv6 literals; never resolved; unusable ones refused")
  void hosts() {
    assertThat(TargetRules.host(" DB1.Example.COM. ")).isEqualTo("db1.example.com");
    assertThat(TargetRules.host("orders_db-1.internal")).isEqualTo("orders_db-1.internal");
    assertThat(TargetRules.host("10.1.2.3")).isEqualTo("10.1.2.3");
    assertThat(TargetRules.host("[::1]")).isEqualTo("0:0:0:0:0:0:0:1");
    assertThat(TargetRules.host("fd00::5")).isEqualTo("fd00:0:0:0:0:0:0:5");
    assertThat(code(() -> TargetRules.host(null))).isEqualTo("host:required");
    assertThat(code(() -> TargetRules.host("db;host=evil"))).isEqualTo("host:invalid");
    assertThat(code(() -> TargetRules.host("db/x"))).isEqualTo("host:invalid");
    assertThat(code(() -> TargetRules.host("db@x"))).isEqualTo("host:invalid");
    assertThat(code(() -> TargetRules.host("-db.example.com"))).isEqualTo("host:invalid");
    // 999 is no octet: refused without a name lookup (an all-digit name never goes to DNS).
    assertThat(code(() -> TargetRules.host("999.1.1.1"))).isEqualTo("host:invalid");
    assertThat(code(() -> TargetRules.host("010.1.1.1"))).isEqualTo("host:invalid");
    assertThat(code(() -> TargetRules.host("0.0.0.0"))).isEqualTo("host:not_allowed");
    assertThat(code(() -> TargetRules.host("::"))).isEqualTo("host:not_allowed");
    assertThat(code(() -> TargetRules.host("224.0.0.1"))).isEqualTo("host:not_allowed");
    assertThat(code(() -> TargetRules.host("255.255.255.255"))).isEqualTo("host:not_allowed");
    assertThat(code(() -> TargetRules.host("fe80::1%eth0"))).isEqualTo("host:invalid");
    assertThat(code(() -> TargetRules.host("a".repeat(64) + ".example.com")))
        .isEqualTo("host:invalid");
  }

  @Test
  @DisplayName("T-SV-140b ports, services, databases, accounts and passwords")
  void fields() {
    assertThat(TargetRules.port(null, Vendor.ORACLE)).isEqualTo(1521);
    assertThat(TargetRules.port(0, Vendor.SQLSERVER)).isEqualTo(1433);
    assertThat(TargetRules.port(2484, Vendor.ORACLE)).isEqualTo(2484);
    assertThat(code(() -> TargetRules.port(70_000, Vendor.MYSQL))).isEqualTo("port:invalid");
    assertThat(code(() -> TargetRules.port(-1, Vendor.MYSQL))).isEqualTo("port:invalid");
    assertThat(TargetRules.oracleService(" ORCLPDB1 ", Vendor.ORACLE)).isEqualTo("ORCLPDB1");
    assertThat(code(() -> TargetRules.oracleService(null, Vendor.ORACLE)))
        .isEqualTo("oracle_service:required");
    assertThat(code(() -> TargetRules.oracleService("X", Vendor.POSTGRESQL)))
        .isEqualTo("oracle_service:not_supported");
    assertThat(code(() -> TargetRules.oracleService("a)(b", Vendor.ORACLE)))
        .isEqualTo("oracle_service:invalid");
    assertThat(TargetRules.database("orders", Vendor.POSTGRESQL)).isEqualTo("orders");
    assertThat(TargetRules.database(" ", Vendor.MYSQL)).isNull();
    assertThat(code(() -> TargetRules.database("x", Vendor.ORACLE)))
        .isEqualTo("database:not_supported");
    assertThat(code(() -> TargetRules.database("a?b=c", Vendor.MYSQL)))
        .isEqualTo("database:invalid");
    assertThat(TargetRules.username("argos_mon")).isEqualTo("argos_mon");
    assertThat(code(() -> TargetRules.username(" argos"))).isEqualTo("username:invalid");
    assertThat(code(() -> TargetRules.username("a\nb"))).isEqualTo("username:invalid");
    assertThat(TargetRules.password(" spaced pass ")).isEqualTo(" spaced pass ");
    assertThat(code(() -> TargetRules.password(""))).isEqualTo("password:required");
    assertThat(code(() -> TargetRules.password("a\u0000b"))).isEqualTo("password:invalid");
    assertThat(code(() -> TargetRules.password("x".repeat(257)))).isEqualTo("password:invalid");
    assertThat(code(() -> TargetRules.name("a\tb"))).isEqualTo("name:invalid");
    assertThat(code(() -> TargetRules.vendor("db2"))).isEqualTo("vendor:invalid");
    assertThat(TargetRules.vendor("MSSQL")).isEqualTo(Vendor.SQLSERVER);
  }

  @Test
  @DisplayName(
      "T-SV-140c TLS modes per vendor: verify_full by default, require not for Oracle, native"
          + " encryption Oracle only; a CA bundle only with verify_full")
  void tls() {
    assertThat(TargetRules.tlsMode(null, Vendor.MYSQL)).isEqualTo(TlsMode.VERIFY_FULL);
    assertThat(TargetRules.tlsMode("require", Vendor.SQLSERVER)).isEqualTo(TlsMode.REQUIRE);
    assertThat(code(() -> TargetRules.tlsMode("require", Vendor.ORACLE)))
        .isEqualTo("tls_mode:not_supported");
    assertThat(TargetRules.tlsMode("native_encryption", Vendor.ORACLE))
        .isEqualTo(TlsMode.NATIVE_ENCRYPTION);
    assertThat(code(() -> TargetRules.tlsMode("native_encryption", Vendor.POSTGRESQL)))
        .isEqualTo("tls_mode:not_supported");
    assertThat(code(() -> TargetRules.tlsMode("prefer", Vendor.POSTGRESQL)))
        .isEqualTo("tls_mode:invalid");
    assertThat(code(() -> TargetRules.caBundle("x", TlsMode.REQUIRE)))
        .isEqualTo("ca_bundle:requires_verify_full");
    assertThat(TargetRules.caBundle("", TlsMode.REQUIRE)).isNull();
    assertThat(TlsMode.DISABLE.weakerThan(TlsMode.VERIFY_FULL)).isTrue();
    assertThat(TlsMode.REQUIRE.weakerThan(TlsMode.NATIVE_ENCRYPTION)).isTrue();
    assertThat(TlsMode.VERIFY_FULL.weakerThan(TlsMode.DISABLE)).isFalse();
    assertThat(TlsMode.REQUIRE.weakerThan(TlsMode.REQUIRE)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-140d variants: Aurora only PostgreSQL and MySQL, RDS every vendor (Oracle too); AWS"
          + " fields only for AWS; a cluster needs the region; endpoints need the cluster")
  void variants() {
    assertThat(TargetRules.variant(null, Vendor.ORACLE)).isEqualTo(Variant.SELF_HOSTED);
    assertThat(TargetRules.variant("aws_rds", Vendor.ORACLE)).isEqualTo(Variant.AWS_RDS);
    assertThat(code(() -> TargetRules.variant("aws_aurora", Vendor.ORACLE)))
        .isEqualTo("variant:not_supported");
    assertThat(code(() -> TargetRules.variant("aws_aurora", Vendor.SQLSERVER)))
        .isEqualTo("variant:not_supported");
    assertThat(
            code(
                () ->
                    TargetRules.placement(Variant.SELF_HOSTED, "ap-northeast-2", null, null, null)))
        .isEqualTo("aws_region:not_supported");
    assertThat(code(() -> TargetRules.placement(Variant.AWS_AURORA, null, "c1", null, null)))
        .isEqualTo("aws_region:required_with_cluster");
    assertThat(
            code(
                () ->
                    TargetRules.placement(
                        Variant.AWS_AURORA,
                        "us-east-1",
                        null,
                        "c.cluster-x.rds.amazonaws.com",
                        null)))
        .isEqualTo("cluster_identifier:required_with_endpoints");
    assertThat(code(() -> TargetRules.placement(Variant.AWS_RDS, "Seoul", null, null, null)))
        .isEqualTo("aws_region:invalid");
    assertThat(code(() -> TargetRules.placement(Variant.AWS_RDS, "us-east-1", "a--b", null, null)))
        .isEqualTo("cluster_identifier:invalid");
    assertThat(code(() -> TargetRules.placement(Variant.AWS_RDS, "us-east-1", "1abc", null, null)))
        .isEqualTo("cluster_identifier:invalid");
    Placement oracleRds = TargetRules.placement(Variant.AWS_RDS, "us-gov-west-1", null, null, null);
    assertThat(oracleRds.hasCluster()).isFalse();
    assertThat(oracleRds.aliasKeys(Vendor.ORACLE, 2484)).isEmpty();
    Placement aurora =
        TargetRules.placement(
            Variant.AWS_AURORA,
            "ap-northeast-2",
            "Orders-Cluster",
            "orders-cluster.cluster-abc123.ap-northeast-2.rds.amazonaws.com",
            "orders-cluster.cluster-ro-abc123.ap-northeast-2.rds.amazonaws.com");
    assertThat(aurora.clusterIdentifier()).isEqualTo("orders-cluster");
    assertThat(aurora.clusterIdentityKey(Vendor.POSTGRESQL))
        .isEqualTo("postgresql://aws-cluster/ap-northeast-2/orders-cluster");
    assertThat(aurora.clusterEntityId(Vendor.POSTGRESQL))
        .isEqualTo(
            EntityIds.of(
                EntityKind.DATABASE, "postgresql://aws-cluster/ap-northeast-2/orders-cluster"));
    assertThat(aurora.aliasKeys(Vendor.POSTGRESQL, 5432))
        .containsExactly(
            "postgresql://orders-cluster.cluster-abc123.ap-northeast-2.rds.amazonaws.com:5432",
            "postgresql://orders-cluster.cluster-ro-abc123.ap-northeast-2.rds.amazonaws.com:5432");
  }

  @Test
  @DisplayName(
      "T-SV-140e warnings: an AWS target on a cluster, reader or custom endpoint; a self-hosted"
          + " target on an RDS endpoint (warn, never block)")
  void warnings() {
    Placement aws = new Placement(Variant.AWS_AURORA, "us-east-1", null, null, null);
    assertThat(TargetRules.warnings(spec("db.cluster-abc.us-east-1.rds.amazonaws.com"), aws))
        .containsExactly("cluster_endpoint_host");
    assertThat(TargetRules.warnings(spec("db.cluster-ro-abc.us-east-1.rds.amazonaws.com"), aws))
        .containsExactly("cluster_endpoint_host");
    assertThat(TargetRules.warnings(spec("db.cluster-custom-abc.us-east-1.rds.amazonaws.com"), aws))
        .containsExactly("cluster_endpoint_host");
    assertThat(TargetRules.warnings(spec("db-1.abc.us-east-1.rds.amazonaws.com"), aws)).isEmpty();
    assertThat(
            TargetRules.warnings(
                spec("db-1.abc.us-east-1.rds.amazonaws.com"), Placement.SELF_HOSTED))
        .containsExactly("aws_host_self_hosted");
    assertThat(TargetRules.warnings(spec("db1.example.com"), Placement.SELF_HOSTED)).isEmpty();
  }

  @Test
  @DisplayName("T-SV-140f driver selections: auto, shipped or a jar name; no paths")
  void drivers() {
    assertThat(TargetRules.driver(null)).isNull();
    assertThat(TargetRules.driver("auto")).isNull();
    assertThat(TargetRules.driver("shipped")).isEqualTo("shipped");
    assertThat(TargetRules.driver("ojdbc8-19.21.0.0.jar")).isEqualTo("ojdbc8-19.21.0.0.jar");
    assertThat(code(() -> TargetRules.driver("../x.jar"))).isEqualTo("driver:invalid");
    assertThat(code(() -> TargetRules.driver("lib/x.jar"))).isEqualTo("driver:invalid");
    assertThat(code(() -> TargetRules.driver(".hidden.jar"))).isEqualTo("driver:invalid");
    assertThat(code(() -> TargetRules.driver("x.zip"))).isEqualTo("driver:invalid");
  }

  @Test
  @DisplayName(
      "T-SV-140g CA bundles: certificates only (no key), 1 to 500, normalised; a change of bundle"
          + " is a change of destination")
  void caBundles(@TempDir Path dir) throws Exception {
    TestCertificates.TestPki pki = TestCertificates.generate(dir.resolve("a"));
    TestCertificates.TestPki other = TestCertificates.generate(dir.resolve("b"));
    String pem = Files.readString(pki.caCertificate());
    CaBundle bundle =
        CaBundle.parse(
            "junk before\r\n" + pem + "\r\n" + Files.readString(pki.serverCertificate()));
    assertThat(bundle.certificates()).hasSizeGreaterThanOrEqualTo(2);
    assertThat(bundle.pem()).startsWith("-----BEGIN CERTIFICATE-----\n").doesNotContain("\r");
    assertThat(CaBundle.parse(bundle.pem()).sha256()).isEqualTo(bundle.sha256());
    assertThat(bundle.subjects(1)).hasSize(1);
    assertThat(bundle.earliestExpiry()).isNotNull();
    assertThat(code(() -> CaBundle.parse("no pem here"))).isEqualTo("ca_bundle:no_certificates");
    String key = Files.readString(pki.serverKey());
    assertThat(code(() -> CaBundle.parse(key))).isEqualTo("ca_bundle:not_certificates");
    assertThat(
            code(
                () ->
                    CaBundle.parse(
                        "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n")))
        .isEqualTo("ca_bundle:invalid_certificate");
    assertThat(code(() -> CaBundle.parse(pem.repeat(501))))
        .isEqualTo("ca_bundle:too_many_certificates");
    assertThat(code(() -> CaBundle.parse("x".repeat(CaBundle.MAX_BYTES + 1))))
        .isEqualTo("ca_bundle:too_large");

    TargetSpec base = spec("db1.example.com");
    TargetSpec withCa = withCa(base, bundle);
    TargetSpec otherCa = withCa(base, CaBundle.parse(Files.readString(other.caCertificate())));
    assertThat(withCa.sameDestination(withCa)).isTrue();
    assertThat(withCa.sameDestination(base)).isFalse();
    assertThat(otherCa.sameDestination(withCa)).isFalse();
  }

  @Test
  @DisplayName(
      "T-SV-140h the stored password goes only to the same vendor, host, port, service, account"
          + " and no weaker TLS")
  void sameDestination() {
    TargetSpec a = spec("db1.example.com");
    assertThat(a.sameDestination(a)).isTrue();
    assertThat(spec("DB1.example.com.").sameDestination(a)).isTrue();
    assertThat(spec("db2.example.com").sameDestination(a)).isFalse();
    TargetSpec otherUser =
        new TargetSpec(
            Vendor.POSTGRESQL,
            "db1.example.com",
            5432,
            null,
            null,
            "root",
            TlsMode.VERIFY_FULL,
            null,
            null);
    assertThat(otherUser.sameDestination(a)).isFalse();
    TargetSpec weaker =
        new TargetSpec(
            Vendor.POSTGRESQL,
            "db1.example.com",
            5432,
            null,
            null,
            "mon",
            TlsMode.DISABLE,
            null,
            null);
    assertThat(weaker.sameDestination(a)).isFalse();
    assertThat(a.sameDestination(weaker)).isTrue();
    TargetSpec otherDb =
        new TargetSpec(
            Vendor.POSTGRESQL,
            "db1.example.com",
            5432,
            null,
            "orders",
            "mon",
            TlsMode.VERIFY_FULL,
            null,
            "shipped");
    assertThat(otherDb.sameDestination(a))
        .as("database and driver are not the destination")
        .isTrue();
    assertThat(a.dbInstance()).isEqualTo("db1.example.com:5432");
    assertThat(a.entityId())
        .isEqualTo(EntityIds.of(EntityKind.DATABASE, "postgresql://db1.example.com:5432"));
    assertThat(List.of(a.address(), a.destination()))
        .containsExactly("db1.example.com:5432", "postgresql://db1.example.com:5432");
  }

  private static TargetSpec spec(String host) {
    return new TargetSpec(
        Vendor.POSTGRESQL,
        TargetRules.host(host),
        5432,
        null,
        null,
        "mon",
        TlsMode.VERIFY_FULL,
        null,
        null);
  }

  private static TargetSpec withCa(TargetSpec s, CaBundle ca) {
    return new TargetSpec(
        s.vendor(),
        s.host(),
        s.port(),
        s.oracleService(),
        s.database(),
        s.username(),
        s.tlsMode(),
        ca,
        s.driver());
  }

  @Test
  @DisplayName("T-SV-140i an invalid field reports the API field and a code")
  void invalid() {
    assertThatThrownBy(() -> TargetRules.host("a b"))
        .isInstanceOfSatisfying(
            TargetRules.Invalid.class, e -> assertThat(e.field()).isEqualTo("host"));
  }
}
