/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin.command;

import io.argos.proto.v1.ActiveTransaction;
import io.argos.server.admin.AdminPush;
import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.session.AgentSession;
import io.argos.server.session.SessionRegistry;
import io.argos.server.session.api.SessionMessenger;
import io.argos.server.storage.postgres.command.CommandStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The beans of the remote commands (WO-26): the {@link CommandRouter} over the session messenger,
 * the command store, the envelope cipher and the {@code admin} topic, with its {@code
 * argos-command} threads ({@link CommandRouterLifecycle}). {@code AdminSessionWiring} connects it
 * to the session stream (results) and the session registry (session end).
 */
@Configuration(proxyBeanMethods = false)
public class CommandConfiguration {

  /** The router's threads, stopped with the context. */
  @Bean(destroyMethod = "close")
  public CommandRouterLifecycle commandRouterLifecycle() {
    return new CommandRouterLifecycle();
  }

  /** The router; its periodic tasks start with it. */
  @Bean
  public CommandRouter commandRouter(
      CommandStore store,
      SessionMessenger messenger,
      EnvelopeCipher cipher,
      AuditService audit,
      AdminPush push,
      Clock clock,
      ArgosProperties properties,
      CommandRouterLifecycle lifecycle,
      MeterRegistry meters,
      ObjectProvider<SessionRegistry> sessions) {
    ArgosProperties.Commands c = properties.commands();
    CommandRouter router =
        new CommandRouter(
            store,
            messenger,
            cipher,
            audit,
            push,
            clock,
            new CommandRouter.Settings(
                c.ttl(),
                c.resultTimeout(),
                c.maxInflightPerInstance(),
                c.maxPerMinutePerInstance(),
                c.keepPerInstance(),
                properties.retention().commandResults()),
            lifecycle.worker(),
            meters);
    // ADR-0011 C-319, 12 §6.1: active_profile only for a transaction of the latest snapshot.
    router.runningTransactions(
        (instanceId, txId) -> {
          SessionRegistry registry = sessions.getIfAvailable();
          return registry != null && running(registry, instanceId, txId);
        });
    Gauge.builder("argos.commands.inflight", router, CommandRouter::inflightCount)
        .description("Remote commands queued or sent and not finished")
        .register(meters);
    lifecycle.start(router);
    return router;
  }

  /** Whether the latest active snapshot of the instance's live session holds {@code txId}. */
  static boolean running(SessionRegistry registry, int instanceId, long txId) {
    AgentSession session = registry.find(instanceId).orElse(null);
    AgentSession.ActiveSnapshot latest = session == null ? null : session.latestSnapshot();
    if (latest == null) {
      return false;
    }
    for (ActiveTransaction t : latest.snapshot().getItemsList()) {
      if (t.getTxId() == txId) {
        return true;
      }
    }
    return false;
  }
}
