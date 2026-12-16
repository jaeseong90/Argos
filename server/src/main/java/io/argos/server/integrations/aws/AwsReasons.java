/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import io.argos.server.integrations.spi.ItemStatus;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The reason codes of the {@code cloudwatch} collection item (docs/21 section 5.4) with their fix
 * hints in English; the screen translates the code ({@code integrations:reason.<code>}) and falls
 * back to the hint. The JDBC item codes are {@link io.argos.server.integrations.Reasons}; the
 * master key code {@code secret_unavailable} is shared with them.
 */
public final class AwsReasons {
  private AwsReasons() {}

  /** The access key id or secret is wrong, or the key was deleted or deactivated. */
  public static final String AUTH_FAILED = "aws_auth_failed";

  /** The credentials are valid but the IAM policy does not allow the call. */
  public static final String ACCESS_DENIED = "aws_access_denied";

  /** AWS throttled the calls; the runner backs off. */
  public static final String THROTTLED = "aws_throttled";

  /** The regional endpoints could not be reached (DNS, connection, proxy, timeout). */
  public static final String REGION_UNREACHABLE = "aws_region_unreachable";

  /** The (assumed-role or host) credentials expired. */
  public static final String CREDENTIALS_EXPIRED = "aws_credentials_expired";

  /** AWS refused the signature time: the server clock is off. */
  public static final String CLOCK_SKEW = "aws_clock_skew";

  /** No DB instance of this identifier in the account and region. */
  public static final String INSTANCE_NOT_FOUND = "aws_instance_not_found";

  /** The host has no credentials (instance role mode outside AWS, IMDS hop limit, ...). */
  public static final String CREDENTIALS_UNAVAILABLE = "aws_credentials_unavailable";

  /** STS refused to assume the role (trust policy, external id, permission). */
  public static final String ASSUME_ROLE_FAILED = "aws_assume_role_failed";

  /** The daily cap of requested metrics was reached; polling resumes the next UTC day. */
  public static final String COST_LIMIT = "aws_cost_limit";

  /** CloudWatch returned no data point in the window (new or stopped instance). */
  public static final String NO_DATA = "aws_no_data";

  /** AWS answered with a server error. */
  public static final String SERVICE_ERROR = "aws_service_error";

  /** The settings cannot be used (no instance identifier, unsupported region). */
  public static final String CONFIGURATION = "aws_configuration";

  /**
   * The CloudWatch agent publishes its metrics without the {@code InstanceId} dimension, so they
   * cannot be put on a host (ADR-0011 C-347).
   */
  public static final String CWAGENT_NO_INSTANCE_ID = "cwagent_no_instance_id";

  /** The extra metrics found more series than an entry or the account may poll (C-347). */
  public static final String EXTRA_METRICS_CAPPED = "extra_metrics_capped";

  /** The master key is missing, so the stored secret cannot be opened. */
  public static final String SECRET_UNAVAILABLE = "secret_unavailable";

  /** Every code with its hint, in display order. */
  public static final Map<String, String> HINTS = hints();

  /** The hint of a code (the service error's hint for a code outside the list). */
  public static String hint(String code) {
    String h = HINTS.get(code);
    return h == null ? HINTS.get(SERVICE_ERROR) : h;
  }

  /** How bad a failure of this code is for the item. */
  public static ItemStatus status(String code) {
    return switch (code) {
      case THROTTLED, COST_LIMIT, NO_DATA, CWAGENT_NO_INSTANCE_ID, EXTRA_METRICS_CAPPED ->
          ItemStatus.WARNING;
      default -> ItemStatus.CRITICAL;
    };
  }

  private static Map<String, String> hints() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put(
        AUTH_FAILED,
        "AWS did not accept the access key. Check that the access key id and secret access key"
            + " belong together and that the key is active in IAM (IAM > Users > Security"
            + " credentials), then enter the secret again.");
    m.put(
        ACCESS_DENIED,
        "The credentials work, but the IAM policy does not allow the call. Attach a read-only"
            + " policy with cloudwatch:GetMetricData, rds:DescribeDBInstances,"
            + " rds:DescribeDBClusters and rds:DescribeEvents (the policy example in the form).");
    m.put(
        THROTTLED,
        "AWS throttled the requests of this account. Argos backs off and retries; if it stays,"
            + " raise the poll interval or check other tools that call the CloudWatch API.");
    m.put(
        REGION_UNREACHABLE,
        "The AWS endpoints of the region could not be reached. Check the region, DNS, the outbound"
            + " HTTPS (443) rules and the proxy settings of the Argos server"
            + " (argos.integrations.cloudwatch.proxy).");
    m.put(
        CREDENTIALS_EXPIRED,
        "The credentials expired. With an assumed role Argos renews them; if this stays, check the"
            + " role's maximum session duration and the host credentials.");
    m.put(
        CLOCK_SKEW,
        "AWS refused the request time. The clock of the Argos server is off by more than five"
            + " minutes: enable time synchronization (NTP or chrony) on the host.");
    m.put(
        INSTANCE_NOT_FOUND,
        "No DB instance with this identifier exists in this account and region. Check the region"
            + " and the instance identifier (RDS console, the DB identifier column).");
    m.put(
        CREDENTIALS_UNAVAILABLE,
        "The server has no AWS credentials of its own. Instance role mode works only on EC2, ECS or"
            + " EKS with a role attached (on EC2 with IMDSv2 and a hop limit of 2 for containers);"
            + " otherwise use an access key.");
    m.put(
        ASSUME_ROLE_FAILED,
        "STS refused to assume the role. Check that the role's trust policy allows these"
            + " credentials, that the external id matches and that they may call sts:AssumeRole.");
    m.put(
        COST_LIMIT,
        "The daily number of CloudWatch metrics requested reached its cap"
            + " (argos.integrations.cloudwatch.max-metrics-per-day). Polling resumes at 00:00 UTC;"
            + " raise the cap or the poll interval.");
    m.put(
        NO_DATA,
        "CloudWatch returned no data points for this instance in the last minutes. A new or"
            + " stopped instance has none; otherwise check the instance identifier.");
    m.put(
        CWAGENT_NO_INSTANCE_ID,
        "The CloudWatch agent publishes its metrics without the InstanceId dimension, so Argos"
            + " cannot tell which host they belong to. Add \"append_dimensions\": {\"InstanceId\":"
            + " \"${aws:InstanceId}\"} to the metrics section of the agent configuration.");
    m.put(
        EXTRA_METRICS_CAPPED,
        "The extra metrics found more series than are polled (500 per entry, 5,000 per"
            + " connection): the first ones in name order are polled. Narrow the entry with"
            + " dimension values.");
    m.put(
        SERVICE_ERROR,
        "AWS answered with an error. Argos retries; the detail shows the AWS error code.");
    m.put(
        CONFIGURATION,
        "The CloudWatch settings cannot be used: enter the DB instance identifier (an Aurora"
            + " cluster endpoint names no instance) and a supported region.");
    m.put(
        SECRET_UNAVAILABLE,
        "The stored secret access key cannot be opened: the server's master key is missing or was"
            + " replaced. Restore the master key file or enter the secret again.");
    return Collections.unmodifiableMap(m);
  }
}
