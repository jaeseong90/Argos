/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.artifacts;

import io.argos.server.admin.command.CommandRouter;
import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.storage.postgres.heapdump.HeapDumpRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The beans of the heap dumps (ADR-0010 C-282 (3)): the {@link HeapDumpService} hooked into the
 * {@link CommandRouter}, and the {@code argos-artifacts} timer of its retention (every {@value
 * ArtifactTimer#RETENTION_MINUTES} minutes, the first run after one minute) and of the idle check
 * of {@code UploadArtifact} calls.
 */
@Configuration(proxyBeanMethods = false)
public class HeapDumpConfiguration {

  /** The timer, stopped with the context. */
  @Bean(destroyMethod = "close")
  public ArtifactTimer artifactTimer() {
    return new ArtifactTimer();
  }

  /** The service; its retention starts with it. */
  @Bean
  public HeapDumpService heapDumpService(
      HeapDumpRepository repository,
      EnvelopeCipher cipher,
      AuditService audit,
      Clock clock,
      ArgosProperties properties,
      CommandRouter router,
      ArtifactTimer timer,
      MeterRegistry meters) {
    ArgosProperties.Artifacts a = properties.artifacts();
    HeapDumpService service =
        new HeapDumpService(
            repository,
            cipher,
            audit,
            clock,
            Path.of(a.dir()),
            a.maxTotalBytes().toBytes(),
            Duration.ofDays(properties.retention().heapDumpsDays()),
            properties.retention().commandResults(),
            meters);
    service.start();
    router.hooks(service);
    Gauge.builder("argos.artifacts.stored.bytes", service, HeapDumpService::usedBytes)
        .description("Bytes of the stored heap dump files")
        .register(meters);
    timer.start(service);
    return service;
  }

  /** The single thread of the heap dump retention and the upload idle check. */
  public static final class ArtifactTimer implements AutoCloseable {
    /** Minutes between retention runs. */
    static final long RETENTION_MINUTES = 10;

    private static final Logger LOG = LoggerFactory.getLogger(ArtifactTimer.class);

    private final ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "argos-artifacts");
              t.setDaemon(true);
              return t;
            });

    /** The executor (the collector's idle check of upload calls). */
    public ScheduledExecutorService executor() {
      return executor;
    }

    void start(HeapDumpService service) {
      var unused =
          executor.scheduleWithFixedDelay(
              () -> {
                try {
                  service.retention();
                } catch (RuntimeException e) {
                  LOG.warn("The heap dump retention failed: {}", e.getClass().getSimpleName());
                }
              },
              60,
              RETENTION_MINUTES * 60,
              TimeUnit.SECONDS);
    }

    @Override
    public void close() {
      executor.shutdownNow();
    }
  }
}
