/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.ItemStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** T-SV-451 (docs/21 section 5.4): AWS error answers become reason codes with hints. */
class AwsFailureTest {

  @Test
  @DisplayName(
      "T-SV-451a AWS error codes map to the collection reasons (throttling, expiry, clock, auth,"
          + " denied, assume role, not found, other)")
  void classify() {
    assertThat(AwsFailure.classify("CloudWatch", 400, "Throttling"))
        .isEqualTo(AwsReasons.THROTTLED);
    assertThat(AwsFailure.classify("Rds", 400, "ThrottlingException"))
        .isEqualTo(AwsReasons.THROTTLED);
    assertThat(AwsFailure.classify("Rds", 429, null)).isEqualTo(AwsReasons.THROTTLED);
    assertThat(AwsFailure.classify("Rds", 400, "ExpiredToken"))
        .isEqualTo(AwsReasons.CREDENTIALS_EXPIRED);
    assertThat(AwsFailure.classify("Sts", 400, "ExpiredTokenException"))
        .isEqualTo(AwsReasons.CREDENTIALS_EXPIRED);
    assertThat(AwsFailure.classify("CloudWatch", 403, "RequestTimeTooSkewed"))
        .isEqualTo(AwsReasons.CLOCK_SKEW);
    assertThat(AwsFailure.classify("Rds", 403, "InvalidClientTokenId"))
        .isEqualTo(AwsReasons.AUTH_FAILED);
    assertThat(AwsFailure.classify("CloudWatch", 403, "SignatureDoesNotMatch"))
        .isEqualTo(AwsReasons.AUTH_FAILED);
    assertThat(AwsFailure.classify("CloudWatch", 403, "AccessDenied"))
        .isEqualTo(AwsReasons.ACCESS_DENIED);
    assertThat(AwsFailure.classify("Rds", 403, "AccessDeniedException"))
        .isEqualTo(AwsReasons.ACCESS_DENIED);
    assertThat(AwsFailure.classify("Sts", 403, "AccessDenied"))
        .isEqualTo(AwsReasons.ASSUME_ROLE_FAILED);
    assertThat(AwsFailure.classify("Rds", 404, "DBInstanceNotFound"))
        .isEqualTo(AwsReasons.INSTANCE_NOT_FOUND);
    assertThat(AwsFailure.classify("Rds", 500, "InternalFailure"))
        .isEqualTo(AwsReasons.SERVICE_ERROR);
    assertThat(AwsFailure.detail("Rds", 403, "AccessDenied"))
        .isEqualTo("Rds HTTP 403 AccessDenied");
  }

  @Test
  @DisplayName(
      "T-SV-451b details are one line, at most 200 characters, with access key ids masked; every"
          + " reason has an English hint and a status")
  void sanitizeAndHints() {
    AwsFailure f =
        new AwsFailure(
            AwsReasons.AUTH_FAILED, "key AKIAIOSFODNN7EXAMPLE\nrejected\t" + "x".repeat(300));
    assertThat(f.detail()).doesNotContain("AKIAIOSFODNN7EXAMPLE").contains("MPLE");
    assertThat(f.detail()).doesNotContain("\n").hasSizeLessThanOrEqualTo(203);
    assertThat(f.getMessage()).isEqualTo(AwsReasons.AUTH_FAILED);
    for (String code : AwsReasons.HINTS.keySet()) {
      assertThat(AwsReasons.hint(code)).as(code).isNotBlank();
    }
    assertThat(AwsReasons.status(AwsReasons.THROTTLED)).isEqualTo(ItemStatus.WARNING);
    assertThat(AwsReasons.status(AwsReasons.NO_DATA)).isEqualTo(ItemStatus.WARNING);
    assertThat(AwsReasons.status(AwsReasons.AUTH_FAILED)).isEqualTo(ItemStatus.CRITICAL);
    assertThat(AwsReasons.hint(AwsReasons.ACCESS_DENIED))
        .contains("cloudwatch:GetMetricData")
        .contains("rds:DescribeDBInstances");
  }
}
