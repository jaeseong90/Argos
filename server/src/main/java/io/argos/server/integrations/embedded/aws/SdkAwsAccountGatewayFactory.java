/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.AwsRules;
import io.argos.server.integrations.aws.account.AwsAccountGateway;
import io.argos.server.integrations.aws.account.AwsAccountGatewayFactory;
import java.util.Map;
import java.util.Objects;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.kafka.KafkaClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;

/**
 * The AWS clients of an account connection in one region (docs/27 section 3.1): CloudWatch, EC2,
 * MSK and STS of that region only, with the same HTTP stack, credentials rules, retries and proxy
 * as {@link SdkAwsGatewayFactory} (whose options it shares). The STS role session name is {@value
 * #SESSION_NAME}.
 */
public final class SdkAwsAccountGatewayFactory implements AwsAccountGatewayFactory {

  /** The STS role session name (CloudTrail shows it). */
  public static final String SESSION_NAME = "argos-aws-account";

  private final SdkAwsGatewayFactory base;
  private final SdkAwsGatewayFactory.Options options;

  public SdkAwsAccountGatewayFactory(SdkAwsGatewayFactory.Options options) {
    this.options = Objects.requireNonNull(options, "options");
    this.base = new SdkAwsGatewayFactory(options);
  }

  @Override
  public AwsAccountGateway open(Access access) {
    return open(access, Map.of());
  }

  @Override
  public AwsAccountGateway open(Access access, Map<String, String> overrides) {
    AwsRules.AccountEndpoints endpoints;
    try {
      endpoints = AwsRules.accountEndpoints(access.region(), options.testEndpoint(), overrides);
    } catch (TargetRules.Invalid e) {
      throw new AwsFailure(
          AwsReasons.CONFIGURATION,
          "endpoints".equals(e.field())
              ? "endpoint override not allowed: " + e.code()
              : "region partition not supported");
    }
    SdkHttpClient http = base.httpClient();
    StsClient sts = null;
    AwsCredentialsProvider baseCredentials = null;
    AwsCredentialsProvider credentials = null;
    CloudWatchClient cloudWatch = null;
    Ec2Client ec2 = null;
    try {
      Region region = Region.of(endpoints.signingRegion());
      ClientOverrideConfiguration override = base.override();
      baseCredentials = SdkAwsGatewayFactory.baseCredentials(access);
      sts =
          StsClient.builder()
              .region(region)
              .endpointOverride(endpoints.sts())
              .httpClient(http)
              .credentialsProvider(baseCredentials)
              .overrideConfiguration(override)
              .build();
      credentials = baseCredentials;
      if (access.roleArn() != null) {
        AssumeRoleRequest.Builder request =
            AssumeRoleRequest.builder()
                .roleArn(access.roleArn())
                .roleSessionName(SESSION_NAME)
                .durationSeconds(3600);
        if (access.externalId() != null) {
          request.externalId(access.externalId());
        }
        credentials =
            StsAssumeRoleCredentialsProvider.builder()
                .stsClient(sts)
                .refreshRequest(request.build())
                .asyncCredentialUpdateEnabled(false)
                .build();
      }
      cloudWatch =
          CloudWatchClient.builder()
              .region(region)
              .endpointOverride(endpoints.monitoring())
              .httpClient(http)
              .credentialsProvider(credentials)
              .overrideConfiguration(override)
              .build();
      ec2 =
          Ec2Client.builder()
              .region(region)
              .endpointOverride(endpoints.ec2())
              .httpClient(http)
              .credentialsProvider(credentials)
              .overrideConfiguration(override)
              .build();
      KafkaClient kafka =
          KafkaClient.builder()
              .region(region)
              .endpointOverride(endpoints.kafka())
              .httpClient(http)
              .credentialsProvider(credentials)
              .overrideConfiguration(override)
              .build();
      SdkAwsGateway calls =
          new SdkAwsGateway(http, sts, cloudWatch, null, baseCredentials, credentials);
      return new SdkAwsAccountGateway(calls, cloudWatch, ec2, kafka);
    } catch (RuntimeException e) {
      SdkAwsGateway.closeQuietly(ec2);
      SdkAwsGateway.closeQuietly(cloudWatch);
      SdkAwsGateway.closeQuietly(sts);
      SdkAwsGateway.closeQuietly(credentials);
      SdkAwsGateway.closeQuietly(baseCredentials);
      SdkAwsGateway.closeQuietly(http);
      throw e instanceof AwsFailure f
          ? f
          : new AwsFailure(AwsReasons.CONFIGURATION, e.getClass().getSimpleName());
    }
  }
}
