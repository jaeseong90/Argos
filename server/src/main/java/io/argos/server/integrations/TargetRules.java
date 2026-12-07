/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Validation of the fields of a monitored database (ADR-0011 C-295 (4), SEC-100). A field that
 * fails is an {@link Invalid} naming the API field and a code; the API answers 400 with it.
 *
 * <p>Host names are not resolved here (no DNS lookup at validation; the connection reports {@code
 * dns_failed}). Every value that reaches a JDBC URL is restricted to characters that cannot change
 * the URL's structure; the account and the password travel only as driver properties.
 */
public final class TargetRules {
  private TargetRules() {}

  /** Monitored databases at most (docs/20 section 9 assumes 30). */
  public static final int MAX_TARGETS = 200;

  /** Longest name. */
  public static final int MAX_NAME = 100;

  /** Longest host (a DNS name). */
  public static final int MAX_HOST = 253;

  /** Longest account name, service name and database name. */
  public static final int MAX_IDENTIFIER = 128;

  /** Longest password. */
  public static final int MAX_PASSWORD = 256;

  /** Longest interval an operator may set for an item (one day). */
  public static final int MAX_INTERVAL_SECONDS = 86_400;

  private static final Pattern LABEL =
      Pattern.compile("[A-Za-z0-9_](?:[A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?");
  private static final Pattern IPV4 = Pattern.compile("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}");
  private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
  private static final Pattern SERVICE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.$#-]{0,127}");
  private static final Pattern DATABASE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_$.-]{0,127}");

  /** An AWS region: {@code ap-northeast-2}, {@code us-gov-west-1}, {@code cn-north-1}. */
  private static final Pattern AWS_REGION = Pattern.compile("[a-z]{2}(?:-[a-z]+){1,3}-[0-9]{1,2}");

  /** An AWS DB cluster identifier: a letter, then letters, digits and single hyphens, 1-63. */
  private static final Pattern CLUSTER_ID = Pattern.compile("[A-Za-z](?:[A-Za-z0-9]|-(?!-)){0,62}");

  /** A driver selection: {@code shipped} or a jar file name of the driver directory. */
  private static final Pattern DRIVER = Pattern.compile("shipped|[A-Za-z0-9._+-]{1,200}\\.jar");

  /** An AWS cluster, reader or custom endpoint (host names of {@code *.rds.amazonaws.com}). */
  private static final Pattern CLUSTER_HOST =
      Pattern.compile("\\.cluster-(?:ro-|custom-)?[a-z0-9]+\\.");

  /** A field that failed: the API field name and a code. */
  public static final class Invalid extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String field;
    private final String code;

    public Invalid(String field, String code) {
      super(field + ": " + code, null, false, false);
      this.field = field;
      this.code = code;
    }

    /** The API field. */
    public String field() {
      return field;
    }

    /** The code ({@code required}, {@code invalid}, {@code not_supported}, ...). */
    public String code() {
      return code;
    }
  }

  /** The vendor of an API name (aliases of {@link Vendor#parse}). */
  public static Vendor vendor(@Nullable String value) {
    if (value == null || value.isBlank()) {
      throw new Invalid("vendor", "required");
    }
    Vendor v = Vendor.parse(value);
    if (v == null) {
      throw new Invalid("vendor", "invalid");
    }
    return v;
  }

  /** A display name: 1 to 100 characters, one line. */
  public static String name(@Nullable String value) {
    if (value == null || value.isBlank()) {
      throw new Invalid("name", "required");
    }
    String n = value.strip();
    if (n.length() > MAX_NAME || hasControl(n)) {
      throw new Invalid("name", "invalid");
    }
    return n;
  }

  /**
   * A host: a DNS name (labels of letters, digits, hyphens and underscores; a trailing dot is
   * dropped), an IPv4 address or an IPv6 address (brackets optional, no zone). The unspecified
   * address, multicast and broadcast are refused: nothing can be monitored there.
   */
  public static String host(@Nullable String value) {
    if (value == null || value.isBlank()) {
      throw new Invalid("host", "required");
    }
    String h = value.strip();
    if (h.startsWith("[") && h.endsWith("]")) {
      h = h.substring(1, h.length() - 1);
    }
    if (h.indexOf(':') >= 0) {
      if (!IPV6.matcher(h).matches()) {
        throw new Invalid("host", "invalid");
      }
      InetAddress address = literal(h);
      if (!(address instanceof Inet6Address)) {
        throw new Invalid("host", "invalid");
      }
      refuseUnusable(address);
      return address.getHostAddress().toLowerCase(Locale.ROOT);
    }
    if (IPV4.matcher(h).matches()) {
      InetAddress address = ipv4(h);
      refuseUnusable(address);
      return address.getHostAddress();
    }
    while (h.endsWith(".")) {
      h = h.substring(0, h.length() - 1);
    }
    if (h.isEmpty() || h.length() > MAX_HOST) {
      throw new Invalid("host", "invalid");
    }
    for (String label : h.split("\\.", -1)) {
      if (!LABEL.matcher(label).matches()) {
        throw new Invalid("host", "invalid");
      }
    }
    return h.toLowerCase(Locale.ROOT);
  }

  /** A port: 1 to 65535; null or 0 is the vendor's default. */
  public static int port(@Nullable Integer value, Vendor vendor) {
    if (value == null || value == 0) {
      return vendor.defaultPort();
    }
    if (value < 1 || value > 65_535) {
      throw new Invalid("port", "invalid");
    }
    return value;
  }

  /** The Oracle service name: required for Oracle, refused for the other vendors. */
  public static @Nullable String oracleService(@Nullable String value, Vendor vendor) {
    boolean given = value != null && !value.isBlank();
    if (vendor != Vendor.ORACLE) {
      if (given) {
        throw new Invalid("oracle_service", "not_supported");
      }
      return null;
    }
    if (!given) {
      throw new Invalid("oracle_service", "required");
    }
    String s = value.strip();
    if (!SERVICE.matcher(s).matches()) {
      throw new Invalid("oracle_service", "invalid");
    }
    return s;
  }

  /** The initial database: optional; not for Oracle (the service selects the database). */
  public static @Nullable String database(@Nullable String value, Vendor vendor) {
    if (value == null || value.isBlank()) {
      return null;
    }
    if (vendor == Vendor.ORACLE) {
      throw new Invalid("database", "not_supported");
    }
    String d = value.strip();
    if (!DATABASE.matcher(d).matches()) {
      throw new Invalid("database", "invalid");
    }
    return d;
  }

  /** The account: 1 to 128 characters without control characters or surrounding blanks. */
  public static String username(@Nullable String value) {
    if (value == null || value.isEmpty()) {
      throw new Invalid("username", "required");
    }
    if (value.length() > MAX_IDENTIFIER || hasControl(value) || !value.equals(value.strip())) {
      throw new Invalid("username", "invalid");
    }
    return value;
  }

  /**
   * A password: 1 to 256 characters without control characters (never stripped: blanks may be part
   * of it). Required: an empty password would let a driver fall back to ambient credentials ({@code
   * .pgpass}, Kerberos, integrated authentication).
   */
  public static String password(@Nullable String value) {
    if (value == null || value.isEmpty()) {
      throw new Invalid("password", "required");
    }
    if (value.length() > MAX_PASSWORD || hasControl(value)) {
      throw new Invalid("password", "invalid");
    }
    return value;
  }

  /** The TLS mode: verify_full when absent; refused when the vendor's driver cannot do it. */
  public static TlsMode tlsMode(@Nullable String value, Vendor vendor) {
    TlsMode mode =
        value == null || value.isBlank()
            ? TlsMode.VERIFY_FULL
            : TlsMode.of(value).orElseThrow(() -> new Invalid("tls_mode", "invalid"));
    if (!mode.supportedBy(vendor)) {
      throw new Invalid("tls_mode", "not_supported");
    }
    return mode;
  }

  /** The CA bundle: optional; only with verify_full (verification on). */
  public static @Nullable CaBundle caBundle(@Nullable String value, TlsMode mode) {
    if (value == null || value.isBlank()) {
      return null;
    }
    if (mode != TlsMode.VERIFY_FULL) {
      throw new Invalid("ca_bundle", "requires_verify_full");
    }
    return CaBundle.parse(value);
  }

  /** The driver selection: null or {@code auto} for automatic, else {@code shipped} or a jar. */
  public static @Nullable String driver(@Nullable String value) {
    if (value == null || value.isBlank() || "auto".equals(value.strip())) {
      return null;
    }
    String d = value.strip();
    if (!DRIVER.matcher(d).matches() || d.startsWith(".")) {
      throw new Invalid("driver", "invalid");
    }
    return d;
  }

  /** The variant: self_hosted when absent; Aurora only for PostgreSQL and MySQL. */
  public static Variant variant(@Nullable String value, Vendor vendor) {
    Variant v =
        value == null || value.isBlank()
            ? Variant.SELF_HOSTED
            : Variant.of(value).orElseThrow(() -> new Invalid("variant", "invalid"));
    if (!v.supports(vendor)) {
      throw new Invalid("variant", "not_supported");
    }
    return v;
  }

  /**
   * Where the database runs: the AWS fields only for an AWS variant; a cluster identifier needs the
   * region (the cluster entity's identity is region and identifier).
   */
  public static Placement placement(
      Variant variant,
      @Nullable String awsRegion,
      @Nullable String clusterIdentifier,
      @Nullable String clusterEndpoint,
      @Nullable String readerEndpoint) {
    boolean any =
        given(awsRegion)
            || given(clusterIdentifier)
            || given(clusterEndpoint)
            || given(readerEndpoint);
    if (!variant.aws()) {
      if (any) {
        String field =
            given(awsRegion)
                ? "aws_region"
                : given(clusterIdentifier)
                    ? "cluster_identifier"
                    : given(clusterEndpoint) ? "cluster_endpoint" : "reader_endpoint";
        throw new Invalid(field, "not_supported");
      }
      return Placement.SELF_HOSTED;
    }
    String region = null;
    if (given(awsRegion)) {
      region = awsRegion.strip().toLowerCase(java.util.Locale.ROOT);
      if (!AWS_REGION.matcher(region).matches()) {
        throw new Invalid("aws_region", "invalid");
      }
    }
    String cluster = null;
    if (given(clusterIdentifier)) {
      cluster = clusterIdentifier.strip();
      if (!CLUSTER_ID.matcher(cluster).matches() || cluster.endsWith("-")) {
        throw new Invalid("cluster_identifier", "invalid");
      }
      cluster = cluster.toLowerCase(java.util.Locale.ROOT);
      if (region == null) {
        throw new Invalid("aws_region", "required_with_cluster");
      }
    }
    String writer = given(clusterEndpoint) ? endpoint("cluster_endpoint", clusterEndpoint) : null;
    String reader = given(readerEndpoint) ? endpoint("reader_endpoint", readerEndpoint) : null;
    if ((writer != null || reader != null) && cluster == null) {
      throw new Invalid("cluster_identifier", "required_with_endpoints");
    }
    return new Placement(variant, region, cluster, writer, reader);
  }

  /**
   * Warnings that do not block saving (PM update of C-295 (4)): {@code cluster_endpoint_host} when
   * an AWS target's host is a cluster, reader or custom endpoint (metrics differ per instance:
   * connect to the instance endpoint); {@code aws_host_self_hosted} when a self-hosted target's
   * host is an RDS endpoint.
   */
  public static java.util.List<String> warnings(TargetSpec spec, Placement placement) {
    java.util.List<String> out = new java.util.ArrayList<>();
    String host = spec.host().toLowerCase(java.util.Locale.ROOT) + ".";
    boolean rdsHost =
        host.endsWith(".rds.amazonaws.com.") || host.endsWith(".rds.amazonaws.com.cn.");
    if (placement.variant().aws() && CLUSTER_HOST.matcher(host).find()) {
      out.add("cluster_endpoint_host");
    }
    if (!placement.variant().aws() && rdsHost) {
      out.add("aws_host_self_hosted");
    }
    return out;
  }

  private static String endpoint(String field, String value) {
    try {
      return host(value);
    } catch (Invalid e) {
      throw new Invalid(field, e.code());
    }
  }

  private static boolean given(@Nullable String value) {
    return value != null && !value.isBlank();
  }

  private static InetAddress literal(String text) {
    try {
      // An IPv6 literal (the text has a colon): getByName parses it without a name lookup.
      return InetAddress.getByName(text);
    } catch (UnknownHostException | SecurityException e) {
      throw new Invalid("host", "invalid");
    }
  }

  private static InetAddress ipv4(String text) {
    String[] parts = text.split("\\.", -1);
    byte[] bytes = new byte[4];
    for (int i = 0; i < 4; i++) {
      int octet = Integer.parseInt(parts[i]);
      if (octet > 255 || (parts[i].length() > 1 && parts[i].startsWith("0"))) {
        throw new Invalid("host", "invalid");
      }
      bytes[i] = (byte) octet;
    }
    try {
      return InetAddress.getByAddress(bytes);
    } catch (UnknownHostException e) {
      throw new Invalid("host", "invalid");
    }
  }

  private static void refuseUnusable(InetAddress address) {
    if (address.isAnyLocalAddress()
        || address.isMulticastAddress()
        || "255.255.255.255".equals(address.getHostAddress())) {
      throw new Invalid("host", "not_allowed");
    }
  }

  private static boolean hasControl(String s) {
    return s.chars().anyMatch(Character::isISOControl);
  }
}
