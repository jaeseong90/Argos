/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway;
import io.argos.server.integrations.aws.AwsGatewayFactory;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.AwsRules;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProviderChain;
import software.amazon.awssdk.auth.credentials.ContainerCredentialsProvider;
import software.amazon.awssdk.auth.credentials.InstanceProfileCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.auth.credentials.WebIdentityTokenFileCredentialsProvider;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.ProxyConfiguration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.profiles.ProfileFile;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;

/**
 * The AWS clients of a target on the AWS SDK for Java v2 (docs/21 section 5.4): CloudWatch, RDS and
 * STS of the target's region only, on the JDK's {@code HttpURLConnection}.
 *
 * <ul>
 *   <li>Endpoints are set explicitly ({@link AwsRules#endpoints}); the AWS profile files and {@code
 *       AWS_ENDPOINT_URL*} cannot point the clients elsewhere (an empty profile file is given, and
 *       an explicit endpoint wins over the environment).
 *   <li>Credentials: the stored access key, or the host's role chain (web identity token file,
 *       container credentials, EC2 instance profile through IMDSv2), optionally followed by an STS
 *       AssumeRole with session name {@value #SESSION_NAME}. Never the environment's access key
 *       variables, the system properties or the profile files.
 *   <li>Retries: the SDK's standard strategy (3 attempts, throttling backoff); a call ends after
 *       {@link Options#callTimeout()}.
 *   <li>Proxy: {@code argos.integrations.cloudwatch.proxy} when set, else the JVM's {@code
 *       https.proxyHost} system properties; never the {@code HTTPS_PROXY} environment variable.
 * </ul>
 */
public final class SdkAwsGatewayFactory implements AwsGatewayFactory {

  /** The STS role session name (CloudTrail shows it). */
  public static final String SESSION_NAME = "argos-cloudwatch";

  /** No AWS profile file: settings come from Argos only. */
  private static final ProfileFile EMPTY_PROFILE =
      ProfileFile.builder()
          .content(new ByteArrayInputStream(new byte[0]))
          .type(ProfileFile.Type.CONFIGURATION)
          .build();

  /**
   * Client options.
   *
   * @param connectTimeout TCP and TLS connect
   * @param socketTimeout one read
   * @param callTimeout one API call with its retries
   * @param proxy an HTTPS proxy, or null for the JVM's proxy properties
   * @param testEndpoint a development build's fake AWS endpoint, or null
   */
  public record Options(
      Duration connectTimeout,
      Duration socketTimeout,
      Duration callTimeout,
      @Nullable URI proxy,
      @Nullable URI testEndpoint) {
    public Options {
      Objects.requireNonNull(connectTimeout, "connectTimeout");
      Objects.requireNonNull(socketTimeout, "socketTimeout");
      Objects.requireNonNull(callTimeout, "callTimeout");
    }
  }

  private final Options options;

  public SdkAwsGatewayFactory(Options options) {
    this.options = Objects.requireNonNull(options, "options");
  }

  @Override
  public AwsGateway open(Access access) {
    AwsRules.Endpoints endpoints;
    try {
      endpoints = AwsRules.endpoints(access.region(), options.testEndpoint());
    } catch (TargetRules.Invalid e) {
      throw new AwsFailure(AwsReasons.CONFIGURATION, "region partition not supported");
    }
    SdkHttpClient http = httpClient();
    StsClient sts = null;
    AwsCredentialsProvider base = null;
    AwsCredentialsProvider credentials = null;
    try {
      Region region = Region.of(endpoints.signingRegion());
      ClientOverrideConfiguration override = override();
      base = baseCredentials(access);
      sts =
          StsClient.builder()
              .region(region)
              .endpointOverride(endpoints.sts())
              .httpClient(http)
              .credentialsProvider(base)
              .overrideConfiguration(override)
              .build();
      credentials = base;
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
      CloudWatchClient cloudWatch =
          CloudWatchClient.builder()
              .region(region)
              .endpointOverride(endpoints.monitoring())
              .httpClient(http)
              .credentialsProvider(credentials)
              .overrideConfiguration(override)
              .build();
      RdsClient rds =
          RdsClient.builder()
              .region(region)
              .endpointOverride(endpoints.rds())
              .httpClient(http)
              .credentialsProvider(credentials)
              .overrideConfiguration(override)
              .build();
      return new SdkAwsGateway(http, sts, cloudWatch, rds, base, credentials);
    } catch (RuntimeException e) {
      SdkAwsGateway.closeQuietly(sts);
      SdkAwsGateway.closeQuietly(credentials);
      SdkAwsGateway.closeQuietly(base);
      SdkAwsGateway.closeQuietly(http);
      throw e instanceof AwsFailure f
          ? f
          : new AwsFailure(AwsReasons.CONFIGURATION, e.getClass().getSimpleName());
    }
  }

  private SdkHttpClient httpClient() {
    URI proxy = options.proxy();
    ProxyConfiguration.Builder p =
        ProxyConfiguration.builder().useEnvironmentVariablesValues(false);
    if (proxy != null && options.testEndpoint() == null) {
      p.endpoint(proxy).useSystemPropertyValues(false);
    } else {
      p.useSystemPropertyValues(options.testEndpoint() == null);
    }
    return UrlConnectionHttpClient.builder()
        .connectionTimeout(options.connectTimeout())
        .socketTimeout(options.socketTimeout())
        .proxyConfiguration(p.build())
        .build();
  }

  private ClientOverrideConfiguration override() {
    return ClientOverrideConfiguration.builder()
        .apiCallTimeout(options.callTimeout())
        .apiCallAttemptTimeout(options.socketTimeout().plus(options.connectTimeout()))
        .retryStrategy(AwsRetryStrategy.standardRetryStrategy().toBuilder().maxAttempts(3).build())
        .defaultProfileFile(EMPTY_PROFILE)
        .defaultProfileName("default")
        .build();
  }

  private static AwsCredentialsProvider baseCredentials(Access access) {
    if (access.auth() == AwsAuth.ACCESS_KEY) {
      String id = access.accessKeyId();
      String secret = access.secretAccessKey();
      if (id == null || secret == null) {
        throw new AwsFailure(AwsReasons.AUTH_FAILED, "no access key stored");
      }
      return StaticCredentialsProvider.create(AwsBasicCredentials.create(id, secret));
    }
    return AwsCredentialsProviderChain.builder()
        .reuseLastProviderEnabled(true)
        .credentialsProviders(
            WebIdentityTokenFileCredentialsProvider.create(),
            ContainerCredentialsProvider.builder().build(),
            InstanceProfileCredentialsProvider.builder()
                .profileFile(EMPTY_PROFILE)
                .profileName("default")
                .build())
        .build();
  }
}
