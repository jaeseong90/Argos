/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import io.argos.server.integrations.TargetRules.Invalid;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Validation of the CloudWatch settings and the AWS endpoints of a region (docs/21 section 5.4).
 * Field names of {@link Invalid} are the API fields below {@code cloudwatch.}.
 *
 * <p>Endpoints: only the regional CloudWatch ({@code monitoring}), RDS and STS endpoints of the
 * target's region in its partition ({@code aws}, {@code aws-cn}, {@code aws-us-gov}) are ever
 * called (DSN-02-22: no address the operator did not choose). The isolated partitions are not
 * supported.
 */
public final class AwsRules {
  private AwsRules() {}

  /** The API object of the settings. */
  public static final String FIELD = "cloudwatch";

  /** A long-term IAM user access key id. */
  private static final Pattern ACCESS_KEY_ID = Pattern.compile("AKIA[A-Z0-9]{16}");

  /** A temporary (STS) access key id: refused, it expires within hours. */
  private static final Pattern TEMPORARY_KEY_ID = Pattern.compile("ASIA[A-Z0-9]{16}");

  /** A secret access key: 40 characters of base64. */
  private static final Pattern SECRET_ACCESS_KEY = Pattern.compile("[A-Za-z0-9/+=]{40}");

  /** An IAM role ARN. */
  private static final Pattern ROLE_ARN =
      Pattern.compile("arn:(aws|aws-cn|aws-us-gov):iam::[0-9]{12}:role/[A-Za-z0-9+=,.@_/-]{1,512}");

  /** An AssumeRole external id. */
  private static final Pattern EXTERNAL_ID = Pattern.compile("[A-Za-z0-9+=,.@:/_-]{2,1224}");

  /** An RDS DB instance identifier (lower case: RDS stores them so). */
  private static final Pattern INSTANCE_IDENTIFIER =
      Pattern.compile("[a-z](?:[a-z0-9]|-(?!-)){0,62}");

  /**
   * An RDS endpoint: {@code <identifier>.<account hash>.<region>.rds.amazonaws.com[.cn]}. Aurora
   * cluster, reader, custom and proxy endpoints have a second label starting with {@code cluster-}
   * or {@code proxy-}; they name no instance.
   */
  private static final Pattern RDS_HOST =
      Pattern.compile(
          "([a-z][a-z0-9-]{0,62})\\.([a-z0-9-]+)\\.([a-z]{2}(?:-[a-z]+){1,3}-[0-9]{1,2})"
              + "\\.rds\\.amazonaws\\.com(?:\\.cn)?\\.?");

  /** The AWS partitions Argos calls. */
  public enum Partition {
    AWS("aws", "amazonaws.com"),
    AWS_CN("aws-cn", "amazonaws.com.cn"),
    AWS_US_GOV("aws-us-gov", "amazonaws.com");

    private final String id;
    private final String domain;

    Partition(String id, String domain) {
      this.id = id;
      this.domain = domain;
    }

    /** The partition id of ARNs. */
    public String id() {
      return id;
    }

    /** The DNS suffix of the regional endpoints. */
    public String domain() {
      return domain;
    }
  }

  /**
   * The regional endpoints a client of a target may call.
   *
   * @param monitoring CloudWatch
   * @param rds RDS
   * @param sts STS (credential check, AssumeRole)
   * @param signingRegion the region of the SigV4 scope
   */
  public record Endpoints(URI monitoring, URI rds, URI sts, String signingRegion) {}

  /**
   * The regional endpoints the clients of an AWS account connection may call (docs/27 section
   * 3.1.2): CloudWatch, EC2, MSK ({@code kafka}) and STS of one region.
   *
   * @param monitoring CloudWatch
   * @param ec2 EC2
   * @param kafka MSK
   * @param sts STS (credential check, AssumeRole)
   * @param signingRegion the region of the SigV4 scope
   */
  public record AccountEndpoints(
      URI monitoring, URI ec2, URI kafka, URI sts, String signingRegion) {}

  /**
   * The endpoints of an account connection in a region, or of {@code override} (a development
   * build's test endpoint, the same base for every service).
   */
  public static AccountEndpoints accountEndpoints(String region, @Nullable URI override) {
    if (override != null) {
      return new AccountEndpoints(override, override, override, override, region);
    }
    Partition p =
        partition(region).orElseThrow(() -> new Invalid("aws_region", "partition_unsupported"));
    return new AccountEndpoints(
        URI.create("https://monitoring." + region + "." + p.domain()),
        URI.create("https://ec2." + region + "." + p.domain()),
        URI.create("https://kafka." + region + "." + p.domain()),
        URI.create("https://sts." + region + "." + p.domain()),
        region);
  }

  /**
   * The host suffixes an endpoint override of an account connection may end with (ADR-0011 C-347,
   * SEC-141): AWS public and VPC interface endpoint names only, so that a stored setting cannot
   * send signed requests (and the credentials' signatures) to another host.
   */
  public static final List<String> ENDPOINT_HOST_SUFFIXES =
      List.of(".amazonaws.com", ".amazonaws.com.cn", ".api.aws");

  /** A DNS host name: labels of letters, digits and hyphens. */
  private static final Pattern DNS_HOST =
      Pattern.compile("(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}");

  /**
   * The AWS endpoint names of one service: {@code [vpce-<id>.]<service>[-fips][.<region>][.vpce]}
   * followed by an AWS domain ({@link #ENDPOINT_HOST_SUFFIXES}). Another AWS-hosted name (an API
   * Gateway or a load balancer anyone can create under {@code amazonaws.com}) never matches, so a
   * stored override cannot send signed requests (an STS AssumeRole signature among them) to a host
   * someone else runs.
   */
  private static Pattern serviceHost(String service) {
    return Pattern.compile(
        "(?:vpce-[a-z0-9]+(?:-[a-z0-9]+)*\\.)?"
            + Pattern.quote(service)
            + "(?:-fips)?(?:\\.[a-z]{2}(?:-[a-z]+)+-[0-9]{1,2})?"
            + "(?:\\.vpce)?\\.(?:amazonaws\\.com|amazonaws\\.com\\.cn|api\\.aws)");
  }

  /**
   * A checked endpoint override of one service ({@code monitoring}, {@code ec2}, {@code sts},
   * {@code kafka}): {@code https://<host>[:443]} with no path (or {@code /}), query, fragment or
   * user info, the host that service's AWS endpoint name ({@link #serviceHost}: the regional, FIPS,
   * dual-stack and VPC interface endpoint names). Returned without the trailing slash, the host
   * lower case.
   *
   * @throws Invalid {@code invalid} (not a URL), {@code https_required}, {@code host_not_allowed},
   *     {@code path_not_allowed}, {@code port_not_allowed}
   */
  public static String endpointOverride(@Nullable String value, String service, String field) {
    String v = value == null ? "" : value.strip();
    if (v.isEmpty() || v.length() > 300 || v.chars().anyMatch(c -> c <= ' ' || c == 127)) {
      throw new Invalid(field, "invalid");
    }
    URI uri;
    try {
      uri = new URI(v);
    } catch (URISyntaxException e) {
      throw new Invalid(field, "invalid");
    }
    if (uri.getScheme() == null || !"https".equals(uri.getScheme().toLowerCase(Locale.ROOT))) {
      throw new Invalid(field, "https_required");
    }
    if (uri.getRawUserInfo() != null || uri.getHost() == null) {
      throw new Invalid(field, "host_not_allowed");
    }
    String host = uri.getHost().toLowerCase(Locale.ROOT);
    boolean allowed =
        DNS_HOST.matcher(host).matches()
            && service.matches("[a-z0-9]{2,20}")
            && serviceHost(service).matcher(host).matches();
    if (!allowed) {
      throw new Invalid(field, "host_not_allowed");
    }
    if (uri.getPort() != -1 && uri.getPort() != 443) {
      throw new Invalid(field, "port_not_allowed");
    }
    String path = uri.getRawPath();
    if ((path != null && !path.isEmpty() && !path.equals("/"))
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null) {
      throw new Invalid(field, "path_not_allowed");
    }
    return "https://" + host;
  }

  /**
   * The endpoints of an account connection in a region with per-service overrides ({@code
   * monitoring}, {@code ec2}, {@code kafka}, {@code sts} to a URL checked again here: a stored
   * value that no longer passes {@link #endpointOverride} is {@code aws_configuration}); a
   * development build's test endpoint wins over both. The signing region stays the connection's
   * region.
   */
  public static AccountEndpoints accountEndpoints(
      String region, @Nullable URI test, Map<String, String> overrides) {
    AccountEndpoints base = accountEndpoints(region, test);
    if (test != null || overrides.isEmpty()) {
      return base;
    }
    return new AccountEndpoints(
        endpoint(overrides.get("monitoring"), "monitoring", base.monitoring()),
        endpoint(overrides.get("ec2"), "ec2", base.ec2()),
        endpoint(overrides.get("kafka"), "kafka", base.kafka()),
        endpoint(overrides.get("sts"), "sts", base.sts()),
        region);
  }

  private static URI endpoint(@Nullable String override, String service, URI fallback) {
    return override == null
        ? fallback
        : URI.create(endpointOverride(override, service, "endpoints"));
  }

  /** The partition of a region, or empty for an isolated (unsupported) partition. */
  public static Optional<Partition> partition(String region) {
    if (region.contains("-iso")) {
      return Optional.empty();
    }
    if (region.startsWith("cn-")) {
      return Optional.of(Partition.AWS_CN);
    }
    if (region.startsWith("us-gov-")) {
      return Optional.of(Partition.AWS_US_GOV);
    }
    return Optional.of(Partition.AWS);
  }

  /**
   * The endpoints of a region, or of {@code override} (a development build's test endpoint, the
   * same base for all three services).
   */
  public static Endpoints endpoints(String region, @Nullable URI override) {
    if (override != null) {
      return new Endpoints(override, override, override, region);
    }
    Partition p =
        partition(region).orElseThrow(() -> new Invalid("aws_region", "partition_unsupported"));
    return new Endpoints(
        URI.create("https://monitoring." + region + "." + p.domain()),
        URI.create("https://rds." + region + "." + p.domain()),
        URI.create("https://sts." + region + "." + p.domain()),
        region);
  }

  /** The auth mode of an API value. */
  public static AwsAuth auth(@Nullable String value) {
    if (value == null || value.isBlank()) {
      throw new Invalid(FIELD + ".auth", "required");
    }
    return AwsAuth.of(value.trim()).orElseThrow(() -> new Invalid(FIELD + ".auth", "invalid"));
  }

  /** A checked access key id. */
  public static String accessKeyId(@Nullable String value) {
    String v = value == null ? "" : value.trim();
    if (v.isEmpty()) {
      throw new Invalid(FIELD + ".access_key_id", "required");
    }
    if (TEMPORARY_KEY_ID.matcher(v).matches()) {
      throw new Invalid(FIELD + ".access_key_id", "temporary_key");
    }
    if (!ACCESS_KEY_ID.matcher(v).matches()) {
      throw new Invalid(FIELD + ".access_key_id", "invalid");
    }
    return v;
  }

  /** A checked secret access key (never echoed in the error). */
  public static String secretAccessKey(@Nullable String value) {
    String v = value == null ? "" : value.trim();
    if (v.isEmpty()) {
      throw new Invalid(FIELD + ".secret_access_key", "required");
    }
    if (!SECRET_ACCESS_KEY.matcher(v).matches()) {
      throw new Invalid(FIELD + ".secret_access_key", "invalid");
    }
    return v;
  }

  /** A checked role ARN in the region's partition, or null. */
  public static @Nullable String roleArn(@Nullable String value, String region) {
    String v = blankToNull(value);
    if (v == null) {
      return null;
    }
    Matcher m = ROLE_ARN.matcher(v);
    if (!m.matches() || v.length() > 2048) {
      throw new Invalid(FIELD + ".role_arn", "invalid");
    }
    Partition p = partition(region).orElse(null);
    if (p == null || !p.id().equals(m.group(1))) {
      throw new Invalid(FIELD + ".role_arn", "partition_mismatch");
    }
    return v;
  }

  /**
   * A checked external id without the role rule (an AWS account connection keeps its generated
   * external id before a role is given, ADR-0011 C-347), or null.
   */
  public static @Nullable String externalIdFormat(@Nullable String value) {
    String v = blankToNull(value);
    if (v != null && !EXTERNAL_ID.matcher(v).matches()) {
      throw new Invalid(FIELD + ".external_id", "invalid");
    }
    return v;
  }

  /** A checked external id (only with a role), or null. */
  public static @Nullable String externalId(@Nullable String value, @Nullable String roleArn) {
    String v = blankToNull(value);
    if (v == null) {
      return null;
    }
    if (roleArn == null) {
      throw new Invalid(FIELD + ".external_id", "requires_role_arn");
    }
    if (!EXTERNAL_ID.matcher(v).matches()) {
      throw new Invalid(FIELD + ".external_id", "invalid");
    }
    return v;
  }

  /**
   * The instance identifier: the given one (checked, lower case), else the first label of an RDS
   * instance endpoint host.
   *
   * @throws Invalid {@code required} when neither gives one (an Aurora cluster endpoint, a private
   *     DNS name)
   */
  public static String instanceIdentifier(@Nullable String value, String host) {
    String v = blankToNull(value);
    if (v != null) {
      String lower = v.toLowerCase(Locale.ROOT);
      if (!INSTANCE_IDENTIFIER.matcher(lower).matches() || lower.endsWith("-")) {
        throw new Invalid(FIELD + ".instance_identifier", "invalid");
      }
      return lower;
    }
    return instanceFromHost(host)
        .orElseThrow(() -> new Invalid(FIELD + ".instance_identifier", "required"));
  }

  /** The stored identifier form: null when the host gives the same one. */
  public static @Nullable String storedInstanceIdentifier(@Nullable String value, String host) {
    String id = instanceIdentifier(value, host);
    return instanceFromHost(host).filter(id::equals).isPresent() ? null : id;
  }

  /** The DB instance identifier an RDS instance endpoint names, if it is one. */
  public static Optional<String> instanceFromHost(String host) {
    Matcher m = RDS_HOST.matcher(host.toLowerCase(Locale.ROOT));
    if (!m.matches()) {
      return Optional.empty();
    }
    String second = m.group(2);
    if (second.startsWith("cluster-") || second.startsWith("proxy-")) {
      return Optional.empty();
    }
    String id = m.group(1);
    return INSTANCE_IDENTIFIER.matcher(id).matches() && !id.endsWith("-")
        ? Optional.of(id)
        : Optional.empty();
  }

  /** A checked poll interval (null: the default). */
  public static int interval(@Nullable Integer value) {
    if (value == null) {
      return CloudWatchSettings.DEFAULT_INTERVAL_SECONDS;
    }
    if (value < CloudWatchSettings.DEFAULT_INTERVAL_SECONDS
        || value > CloudWatchSettings.MAX_INTERVAL_SECONDS) {
      throw new Invalid(FIELD + ".interval_seconds", "out_of_range");
    }
    return value;
  }

  /** {@code ****************ABCD}: the key id with only its last four characters. */
  public static @Nullable String maskKeyId(@Nullable String keyId) {
    if (keyId == null) {
      return null;
    }
    if (keyId.length() <= 4) {
      return "****";
    }
    return "*".repeat(keyId.length() - 4) + keyId.substring(keyId.length() - 4);
  }

  private static @Nullable String blankToNull(@Nullable String value) {
    if (value == null) {
      return null;
    }
    String v = value.trim();
    return v.isEmpty() ? null : v;
  }
}
