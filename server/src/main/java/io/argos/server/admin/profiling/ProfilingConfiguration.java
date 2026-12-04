/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.profiling;

import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.session.SessionRegistry;
import io.argos.server.session.api.SessionMessenger;
import io.argos.server.storage.postgres.profiling.ProfilingRepository;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryExecutor;
import java.time.Clock;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The beans of the profiling sessions (F-A18, ADR-0010 C-279 (6)): the {@link ProfilingService} and
 * its one {@code argos-profiling} thread, which runs the agent answers, the periodic check every
 * {@value #TICK_SECONDS} seconds and the hourly retention. {@code AdminSessionWiring} hands it the
 * {@code ConfigApplyResult}s first and the {@code AgentEvent}s.
 */
@Configuration(proxyBeanMethods = false)
public class ProfilingConfiguration {

  /** Seconds between the checks of live sessions. */
  static final long TICK_SECONDS = 5;

  /** Tasks the thread queues at most (agent answers are rare: one per start or stop). */
  static final int QUEUE = 256;

  /** The thread of the service, stopped with the context. */
  @Bean(destroyMethod = "shutdownNow")
  public ScheduledThreadPoolExecutor profilingExecutor() {
    ScheduledThreadPoolExecutor executor =
        new ScheduledThreadPoolExecutor(
            1,
            r -> {
              Thread t = new Thread(r, "argos-profiling");
              t.setDaemon(true);
              return t;
            },
            new ThreadPoolExecutor.DiscardPolicy());
    executor.setRemoveOnCancelPolicy(true);
    return executor;
  }

  /** The service; its periodic tasks start with it. */
  @Bean
  public ProfilingService profilingService(
      ProfilingRepository repository,
      SessionMessenger messenger,
      SessionRegistry sessions,
      AuditService audit,
      QueryExecutor queries,
      DictionaryNames dictionary,
      Clock clock,
      ArgosProperties properties,
      ScheduledThreadPoolExecutor profilingExecutor) {
    ScheduledThreadPoolExecutor executor = profilingExecutor;
    ProfilingService service =
        new ProfilingService(
            repository,
            messenger,
            sessions,
            audit,
            queries,
            dictionary,
            clock,
            properties.retention().commandResults(),
            task -> {
              if (executor.getQueue().size() < QUEUE) {
                executor.execute(task);
              }
            });
    var unusedTick =
        executor.scheduleWithFixedDelay(
            () -> run(service::tick), TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
    var unusedRetention =
        executor.scheduleWithFixedDelay(() -> run(service::retention), 15, 60, TimeUnit.MINUTES);
    return service;
  }

  private static void run(Runnable task) {
    try {
      task.run();
    } catch (RuntimeException e) {
      // The next period runs it again.
    }
  }
}
