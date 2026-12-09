/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.config.ArgosProperties;
import io.argos.server.config.TestingHooks;
import io.argos.server.integrations.aws.AwsGatewayFactory;
import io.argos.server.integrations.aws.CloudWatchRunner;
import io.argos.server.integrations.embedded.IntegrationsConfiguration;
import io.argos.server.metricstore.api.MetricSink;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the CloudWatch collection (docs/21 section 5.4): the AWS SDK clients factory, the runner on
 * the metric store, and the lifecycle that starts it when both {@code argos.integrations.enabled}
 * and {@code argos.integrations.cloudwatch.enabled} are true. A development build's {@code
 * argos.testing.aws-endpoint} sends every AWS call to the fake endpoint of the tests.
 */
@Configuration(proxyBeanMethods = false)
public class CloudWatchConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(CloudWatchConfiguration.class);

  @Bean
  public AwsGatewayFactory awsGatewayFactory(ArgosProperties properties, TestingHooks hooks) {
    ArgosProperties.Cloudwatch c = properties.integrations().cloudwatch();
    URI test =
        hooks.active().map(ArgosProperties.Testing::awsEndpoint).map(URI::create).orElse(null);
    if (test != null) {
      LOG.warn("CloudWatch, RDS and STS calls go to the test endpoint {}", test);
    }
    // One read may take a third of the call (the SDK retries within the call), at least 5 s.
    Duration read = c.requestTimeout().dividedBy(3);
    if (read.compareTo(Duration.ofSeconds(5)) < 0) {
      read = Duration.ofSeconds(5);
    }
    return new SdkAwsGatewayFactory(
        new SdkAwsGatewayFactory.Options(
            c.connectTimeout(), read, c.requestTimeout(), proxy(c.proxy()), test));
  }

  /** The proxy URL without credentials (they are not supported), or null. */
  static @Nullable URI proxy(@Nullable String value) {
    if (value == null) {
      return null;
    }
    try {
      URI u = new URI(value.trim());
      if (u.getHost() == null || u.getPort() < 1) {
        LOG.warn("argos.integrations.cloudwatch.proxy is not http://host:port; it is ignored");
        return null;
      }
      if (u.getUserInfo() != null) {
        LOG.warn(
            "argos.integrations.cloudwatch.proxy holds credentials, which are not supported; the"
                + " proxy is used without them");
      }
      String scheme = u.getScheme() == null ? "http" : u.getScheme();
      return new URI(scheme, null, u.getHost(), u.getPort(), null, null, null);
    } catch (URISyntaxException e) {
      LOG.warn("argos.integrations.cloudwatch.proxy is not a URL; it is ignored");
      return null;
    }
  }

  @Bean(destroyMethod = "close")
  public CloudWatchRunner cloudWatchRunner(
      PostgresCloudWatchSource source,
      AwsGatewayFactory factory,
      ArgosProperties properties,
      Clock clock,
      ObjectProvider<MetricSink> metrics) {
    ArgosProperties.Cloudwatch c = properties.integrations().cloudwatch();
    return new CloudWatchRunner(
        source,
        factory,
        metrics.getIfAvailable(),
        clock,
        new CloudWatchRunner.Limits(c.maxMetricsPerDay(), c.maxMetricsPerTargetPerDay()),
        new SecureRandom());
  }

  @Bean
  public SmartLifecycle cloudWatchRunnerLifecycle(
      CloudWatchRunner runner, ArgosProperties properties) {
    boolean enabled =
        properties.integrations().enabled() && properties.integrations().cloudwatch().enabled();
    return new SmartLifecycle() {
      private volatile boolean started;

      @Override
      public void start() {
        started = true;
        if (enabled) {
          runner.start();
        } else {
          LOG.info(
              "CloudWatch collection is turned off (argos.integrations.enabled or"
                  + " argos.integrations.cloudwatch.enabled is false)");
        }
      }

      @Override
      public void stop() {
        started = false;
        runner.close();
      }

      @Override
      public boolean isRunning() {
        return started;
      }

      @Override
      public int getPhase() {
        return IntegrationsConfiguration.PHASE;
      }
    };
  }
}
