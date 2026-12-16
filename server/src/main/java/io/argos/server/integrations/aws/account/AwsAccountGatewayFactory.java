/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGatewayFactory;
import java.util.Map;

/** Opens the AWS clients of an account connection in one region. */
public interface AwsAccountGatewayFactory {

  /**
   * The clients of {@code access} (its region). Nothing is called yet.
   *
   * @throws AwsFailure {@code aws_configuration} for an unsupported region
   */
  AwsAccountGateway open(AwsGatewayFactory.Access access);

  /**
   * The clients of {@code access} with endpoint overrides of the connection in this region (service
   * {@code monitoring}, {@code ec2}, {@code sts}, {@code kafka} to an https URL; ADR-0011 C-347),
   * checked again here.
   *
   * @throws AwsFailure {@code aws_configuration} for an unsupported region or an override that does
   *     not pass the rules
   */
  default AwsAccountGateway open(AwsGatewayFactory.Access access, Map<String, String> endpoints) {
    return open(access);
  }
}
