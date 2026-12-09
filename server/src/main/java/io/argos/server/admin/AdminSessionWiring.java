/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.admin;

import io.argos.server.admin.command.CommandRouter;
import io.argos.server.session.HelloService;
import io.argos.server.session.InMemorySessionRegistry;
import io.argos.server.session.InstanceStateTracker;
import io.argos.server.session.SessionHandler;
import io.argos.server.session.api.AgentEventSink;
import io.argos.server.session.api.CommandResultSink;
import io.argos.server.session.api.ConfigApplyResultFilter;
import io.argos.server.session.api.ConfigApplyResultSink;
import io.argos.server.session.api.CrashReportSink;
import io.argos.server.session.api.HelloConfigSource;
import io.argos.server.session.api.SessionEndListener;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * Connects the administration services to the agent sessions once every singleton exists and before
 * the collector listener starts (WO-26): the unique {@link CommandResultSink} bean ({@code
 * CommandRouter}) and the unique {@link ConfigApplyResultSink} bean ({@code ConfigChangeService})
 * receive the session stream's results, every {@link SessionEndListener} bean the end of each
 * session, and the unique {@link HelloConfigSource} bean ({@code ConfigChangeService}) fills the
 * {@code ServerHello.config} of the {@link HelloService}. The unique {@link
 * ConfigApplyResultFilter} bean ({@code ProfilingService}, ADR-0010 C-279 (6)) sees every {@code
 * ConfigApplyResult} first and every {@link AgentEventSink} bean receives the {@code AgentEvent}s;
 * the unique {@link CrashReportSink} bean ({@code CrashReportService}, C-282 (2)) receives the
 * {@code CrashReport}s; the instance states ask the {@code CommandRouter} for a heap dump or GC run
 * in flight (busy evidence E5, ADR-0011 C-320). A missing bean (a context without the
 * administration services) leaves its part unwired.
 */
@Component
public class AdminSessionWiring implements SmartInitializingSingleton {

  private final ObjectProvider<SessionHandler> handler;
  private final ObjectProvider<InMemorySessionRegistry> registry;
  private final ObjectProvider<CommandResultSink> commandResults;
  private final ObjectProvider<ConfigApplyResultSink> configApplyResults;
  private final ObjectProvider<SessionEndListener> endListeners;
  private final ObjectProvider<HelloService> hellos;
  private final ObjectProvider<HelloConfigSource> helloConfig;
  private final ObjectProvider<ConfigApplyResultFilter> resultFilter;
  private final ObjectProvider<AgentEventSink> agentEvents;
  private final ObjectProvider<CrashReportSink> crashReports;
  private final ObjectProvider<InstanceStateTracker> states;
  private final ObjectProvider<CommandRouter> commands;

  public AdminSessionWiring(
      ObjectProvider<SessionHandler> handler,
      ObjectProvider<InMemorySessionRegistry> registry,
      ObjectProvider<CommandResultSink> commandResults,
      ObjectProvider<ConfigApplyResultSink> configApplyResults,
      ObjectProvider<SessionEndListener> endListeners,
      ObjectProvider<HelloService> hellos,
      ObjectProvider<HelloConfigSource> helloConfig,
      ObjectProvider<ConfigApplyResultFilter> resultFilter,
      ObjectProvider<AgentEventSink> agentEvents,
      ObjectProvider<CrashReportSink> crashReports,
      ObjectProvider<InstanceStateTracker> states,
      ObjectProvider<CommandRouter> commands) {
    this.handler = handler;
    this.registry = registry;
    this.commandResults = commandResults;
    this.configApplyResults = configApplyResults;
    this.endListeners = endListeners;
    this.hellos = hellos;
    this.helloConfig = helloConfig;
    this.resultFilter = resultFilter;
    this.agentEvents = agentEvents;
    this.crashReports = crashReports;
    this.states = states;
    this.commands = commands;
  }

  @Override
  public void afterSingletonsInstantiated() {
    SessionHandler h = handler.getIfAvailable();
    if (h != null) {
      CommandResultSink c = commandResults.getIfUnique();
      if (c != null) {
        h.commandResults(c);
      }
      ConfigApplyResultSink a = configApplyResults.getIfUnique();
      ConfigApplyResultFilter f = resultFilter.getIfUnique();
      if (a != null && f != null) {
        h.configApplyResults(
            (instanceId, result) -> {
              if (!f.claim(instanceId, result)) {
                a.onResult(instanceId, result);
              }
            });
      } else if (a != null) {
        h.configApplyResults(a);
      }
      // Every AgentEventSink bean (profiling C-279 (6), JDBC leak events C-310), each on its own.
      List<AgentEventSink> sinks = agentEvents.orderedStream().toList();
      if (sinks.size() == 1) {
        h.agentEvents(sinks.get(0));
      } else if (!sinks.isEmpty()) {
        h.agentEvents(
            (instanceId, event) -> {
              RuntimeException failed = null;
              for (AgentEventSink sink : sinks) {
                try {
                  sink.onEvent(instanceId, event);
                } catch (RuntimeException ex) {
                  failed = ex;
                }
              }
              if (failed != null) {
                throw failed;
              }
            });
      }
      // ADR-0010 C-282 (2): the crash reports of the instances.
      CrashReportSink crash = crashReports.getIfUnique();
      if (crash != null) {
        h.crashReports(crash);
      }
    }
    HelloService hello = hellos.getIfAvailable();
    HelloConfigSource source = helloConfig.getIfUnique();
    if (hello != null && source != null) {
      hello.helloConfig(source);
    }
    // 12 §4.2 busy evidence E5 (ADR-0011 C-320): a heap dump or GC run in flight.
    InstanceStateTracker tracker = states.getIfAvailable();
    CommandRouter router = commands.getIfUnique();
    if (tracker != null && router != null) {
      tracker.pausingCommands(router::pausing);
    }
    InMemorySessionRegistry r = registry.getIfAvailable();
    if (r != null) {
      endListeners.orderedStream().forEach(r::addEndListener);
    }
  }
}
