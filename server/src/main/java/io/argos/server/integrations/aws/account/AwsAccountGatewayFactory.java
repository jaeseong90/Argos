/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws.account;

import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGatewayFactory;

/** Opens the AWS clients of an account connection in one region. */
public interface AwsAccountGatewayFactory {

  /**
   * The clients of {@code access} (its region). Nothing is called yet.
   *
   * @throws AwsFailure {@code aws_configuration} for an unsupported region
   */
  AwsAccountGateway open(AwsGatewayFactory.Access access);
}
