/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import java.util.Locale;
import java.util.Optional;

/** How the CloudWatch runner obtains AWS credentials for a target (docs/21 section 5.4). */
public enum AwsAuth {
  /**
   * An IAM user's long-term access key: the key id is stored as text, the secret access key as a
   * master key envelope (write-only in the API).
   */
  ACCESS_KEY,
  /**
   * The credentials of the host the server runs on: a web identity token file (EKS IRSA), the
   * container credentials endpoint (ECS, EKS Pod Identity) or the EC2 instance profile through
   * IMDSv2. Never the environment's access key variables or the AWS profile files.
   */
  INSTANCE_ROLE;

  /** The API name. */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The mode of an API name. */
  public static Optional<AwsAuth> of(String key) {
    for (AwsAuth a : values()) {
      if (a.key().equals(key)) {
        return Optional.of(a);
      }
    }
    return Optional.empty();
  }
}
