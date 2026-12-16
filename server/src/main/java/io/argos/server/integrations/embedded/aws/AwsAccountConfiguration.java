/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.TestingHooks;
import io.argos.server.entity.EntityAdministration;
import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.integrations.aws.account.AwsAccountGatewayFactory;
import io.argos.server.integrations.aws.account.AwsAccountRunner;
import io.argos.server.integrations.embedded.IntegrationsConfiguration;
import io.argos.server.metricstore.api.MetricLastPoints;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.storage.postgres.aws.AwsAccountRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the AWS account connections of the EC2 and MSK collection (docs/27 section 3.1, ADR-0011
 * C-334): the SDK clients factory (the same HTTP stack, timeouts and proxy as the CloudWatch
 * collection of databases), the service behind the admin API, the runner on the entity catalog and
 * the metric store, the self metrics {@value #REQUESTED} (Prometheus {@code
 * argos_aws_cloudwatch_metrics_requested_total}) and {@value #COST_LIMITED} (Prometheus {@code
 * argos_aws_cost_limited{account}}, 1 while an account's CloudWatch requests are trimmed to its
 * monthly cap, docs/27 section 3.1.5), and the lifecycle that starts the runner when both {@code
 * argos.integrations.enabled} and {@code argos.integrations.cloudwatch.enabled} (the switch of
 * every AWS call) are true. Connections can be managed and tested either way.
 */
@Configuration(proxyBeanMethods = false)
public class AwsAccountConfiguration {

  /** The Micrometer name of the metrics requested from CloudWatch by the account runner. */
  public static final String REQUESTED = "argos.aws.cloudwatch.metrics.requested";

  /** The Micrometer name of the per-account gauge: 1 while the cap trims CloudWatch requests. */
  public static final String COST_LIMITED = "argos.aws.cost.limited";

  private static final Logger LOG = LoggerFactory.getLogger(AwsAccountConfiguration.class);

  @Bean
  public AwsAccountGatewayFactory awsAccountGatewayFactory(
      ArgosProperties properties, TestingHooks hooks) {
    ArgosProperties.Cloudwatch c = properties.integrations().cloudwatch();
    URI test =
        hooks.active().map(ArgosProperties.Testing::awsEndpoint).map(URI::create).orElse(null);
    if (test != null) {
      LOG.warn("AWS account connection calls go to the test endpoint {}", test);
    }
    Duration read = c.requestTimeout().dividedBy(3);
    if (read.compareTo(Duration.ofSeconds(5)) < 0) {
      read = Duration.ofSeconds(5);
    }
    return new SdkAwsAccountGatewayFactory(
        new SdkAwsGatewayFactory.Options(
            c.connectTimeout(),
            read,
            c.requestTimeout(),
            CloudWatchConfiguration.proxy(c.proxy()),
            test));
  }

  @Bean
  public AwsAccountService awsAccountService(
      AwsAccountRepository repository,
      EnvelopeCipher cipher,
      AwsAccountGatewayFactory factory,
      AuditService audit,
      Clock clock,
      ObjectProvider<EntityAdministration> entities,
      ObjectProvider<AwsAccountRunner> runner) {
    return new AwsAccountService(
        repository,
        cipher,
        factory,
        audit,
        clock,
        entities.getIfAvailable(),
        runner::getIfAvailable);
  }

  @Bean(destroyMethod = "close")
  public AwsAccountRunner awsAccountRunner(
      AwsAccountService source,
      AwsAccountGatewayFactory factory,
      ObjectProvider<EntityRegistry> entities,
      ObjectProvider<EntityAliases> aliases,
      ObjectProvider<MetricSink> metrics,
      ObjectProvider<MeterRegistry> meters,
      ObjectProvider<MetricLastPoints> lastPoints,
      Clock clock) {
    MeterRegistry registry = meters.getIfAvailable();
    LongConsumer requested;
    if (registry == null) {
      requested = n -> {};
    } else {
      Counter counter =
          Counter.builder(REQUESTED)
              .description(
                  "Metrics the AWS account connections requested from CloudWatch (GetMetricData"
                      + " bills per metric)")
              .register(registry);
      requested = counter::increment;
    }
    AwsAccountRunner runner =
        new AwsAccountRunner(
            source,
            factory,
            entities.getObject(),
            aliases.getObject(),
            metrics.getIfAvailable(),
            clock,
            requested,
            lastPoints.getIfAvailable());
    if (registry != null) {
      runner.costListener(new CostGauges(registry));
    }
    return runner;
  }

  /** The gauge {@value #COST_LIMITED} of every account with a cost plan. */
  static final class CostGauges implements AwsAccountRunner.CostListener {
    private final MeterRegistry registry;
    private final Map<UUID, AtomicInteger> values = new ConcurrentHashMap<>();
    private final Map<UUID, Gauge> gauges = new ConcurrentHashMap<>();

    CostGauges(MeterRegistry registry) {
      this.registry = registry;
    }

    @Override
    public void changed(UUID accountId, AwsAccountRunner.@Nullable CostPlan plan) {
      if (plan == null) {
        values.remove(accountId);
        Gauge g = gauges.remove(accountId);
        if (g != null) {
          registry.remove(g);
        }
        return;
      }
      AtomicInteger v =
          values.computeIfAbsent(
              accountId,
              id -> {
                AtomicInteger holder = new AtomicInteger();
                gauges.put(
                    id,
                    Gauge.builder(COST_LIMITED, holder, AtomicInteger::get)
                        .description(
                            "1 while the monthly cost cap of an AWS account connection trims its"
                                + " CloudWatch requests")
                        .tag("account", id.toString())
                        .register(registry));
                return holder;
              });
      v.set(plan.limited() ? 1 : 0);
    }
  }

  @Bean
  public SmartLifecycle awsAccountRunnerLifecycle(
      AwsAccountRunner runner, ArgosProperties properties) {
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
              "AWS account collection is turned off (argos.integrations.enabled or"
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
