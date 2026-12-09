/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import org.jspecify.annotations.Nullable;

/** Opens the AWS clients of a target. */
public interface AwsGatewayFactory {

  /**
   * The credentials and region a gateway uses. {@link #toString()} never shows the secret.
   *
   * @param region the AWS region of the target
   * @param auth how credentials are obtained
   * @param accessKeyId the access key id ({@link AwsAuth#ACCESS_KEY}), else null
   * @param secretAccessKey the secret access key ({@link AwsAuth#ACCESS_KEY}), else null
   * @param roleArn a role to assume, or null
   * @param externalId the external id of the assume-role call, or null
   */
  record Access(
      String region,
      AwsAuth auth,
      @Nullable String accessKeyId,
      @Nullable String secretAccessKey,
      @Nullable String roleArn,
      @Nullable String externalId) {

    @Override
    public String toString() {
      return "Access[region="
          + region
          + ", auth="
          + auth.key()
          + ", keyId="
          + AwsRules.maskKeyId(accessKeyId)
          + ", role="
          + roleArn
          + "]";
    }
  }

  /**
   * The clients of {@code access}. Nothing is called yet (credentials are resolved by the first
   * call).
   *
   * @throws AwsFailure {@code aws_configuration} for an unsupported region
   */
  AwsGateway open(Access access);
}
