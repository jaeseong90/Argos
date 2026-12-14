/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert;

import io.argos.server.alert.api.AlertTransitionListener;
import io.argos.server.alert.api.AlertUnitEntities;
import io.argos.server.alert.api.NotificationSink;
import io.argos.server.alert.capture.FireCaptureSink;
import io.argos.server.alert.channel.PersonalMail;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.alert.health.AlertHealthService;
import io.argos.server.alert.maintenance.MaintenanceEngineFeed;
import io.argos.server.alert.maintenance.MaintenanceService;
import io.argos.server.alert.metric.AlertSampleIntake;
import io.argos.server.alert.metric.JvmCrashesProvider;
import io.argos.server.alert.routing.Audience;
import io.argos.server.alert.routing.Audiences;
import io.argos.server.alert.routing.RoutingConfig;
import io.argos.server.alert.routing.RoutingConfigs;
import io.argos.server.alert.routing.RoutingService;
import io.argos.server.alert.templates.DefaultTemplates;
import io.argos.server.alert.templates.TemplateService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.crash.CrashReportService;
import io.argos.server.metricstore.api.MetricQueryService;
import io.argos.server.realtime.RealtimeBus;
import io.argos.server.session.SessionRegistry;
import io.argos.server.storage.postgres.alert.audience.AudienceRepository;
import io.argos.server.storage.postgres.alert.channel.ChannelRepository;
import io.argos.server.storage.postgres.alert.maintenance.MaintenanceRepository;
import io.argos.server.storage.postgres.alert.routing.RoutingRepository;
import io.argos.server.storage.postgres.alert.rule.AlertEventRepository;
import io.argos.server.storage.postgres.alert.rule.AlertQueryRepository;
import io.argos.server.storage.postgres.alert.rule.AlertRuleRepository;
import io.argos.server.storage.postgres.alert.rule.AlertSetupRepository;
import io.argos.server.storage.postgres.alert.rule.AlertStateRepository;
import io.argos.server.storage.postgres.alert.rule.MuteRepository;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.lookup.AppDirectory;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The alert engine's beans (12 §5, WO-25): the ingest sample port, the default templates, the
 * engine and the rule and mute services the REST API calls. The delivery side ({@link
 * NotificationSink}) and the channels are separate beans (lane B).
 */
@Configuration(proxyBeanMethods = false)
public class AlertConfiguration {

  /** The ingest end of the alert windows: the only {@code AlertSampleSink} bean. */
  @Bean
  public AlertSampleIntake alertSampleIntake(Clock clock, MeterRegistry meters) {
    return new AlertSampleIntake(clock, meters);
  }

  /** The 14 default templates of 01 Appendix A. */
  @Bean
  public DefaultTemplates defaultTemplates() {
    return DefaultTemplates.standard();
  }

  /** Rules from templates (recommended rules, server rules, batch rule). */
  @Bean
  public TemplateService alertTemplateService(
      AlertRuleRepository rules, AlertSetupRepository setup, DefaultTemplates templates) {
    return new TemplateService(rules, setup, templates);
  }

  /** The engine ({@code argos-alert-eval}). */
  @Bean
  public AlertEngine alertEngine(
      ArgosProperties properties,
      Clock clock,
      MeterRegistry meters,
      AlertRuleRepository rules,
      AlertStateRepository states,
      AlertEventRepository events,
      AppDirectory apps,
      DictionaryNames names,
      SessionRegistry sessions,
      ObjectProvider<QueryExecutor> queries,
      AlertSampleIntake intake,
      TemplateService templates,
      ObjectProvider<NotificationSink> sinks,
      ObjectProvider<RealtimeBus> bus,
      ObjectProvider<RoutingRepository> routing,
      ObjectProvider<CrashReportService> crashes,
      ObjectProvider<AudienceRepository> audience,
      ObjectProvider<MaintenanceRepository> maintenance,
      ObjectProvider<MaintenanceService> maintenanceServices,
      ObjectProvider<AlertTransitionListener> transitionListeners,
      ObjectProvider<FireCaptureSink> captures,
      ObjectProvider<MetricQueryService> metricQueries,
      ObjectProvider<AlertUnitEntities> unitEntities) {
    AlertEngine engine =
        new AlertEngine(
            properties,
            clock,
            meters,
            rules,
            states,
            events,
            apps,
            names,
            sessions,
            queries.getIfAvailable(),
            intake,
            templates,
            sinks.orderedStream().toList(),
            bus,
            routing.getIfAvailable());
    // ADR-0010 C-282 (2): jvm_crashes counts the crash reports of PostgreSQL.
    CrashReportService crashReports = crashes.getIfAvailable();
    if (crashReports != null) {
      engine.crashCounts(new JvmCrashesProvider(crashReports::count));
    }
    // ADR-0010 C-284 (5), (6): teams and personal subscriptions are routing targets.
    AudienceRepository people = audience.getIfAvailable();
    if (people != null) {
      engine.audienceSource(() -> Audiences.load(people));
    }
    // ADR-0010 C-285 (2): maintenance windows hold notifications; C-285: transition listeners and
    // the evidence capture of critical firings.
    MaintenanceRepository windows = maintenance.getIfAvailable();
    MaintenanceService windowService = maintenanceServices.getIfAvailable();
    if (windows != null && windowService != null) {
      engine.maintenanceFeed(new MaintenanceEngineFeed(windows, windowService));
    }
    engine.transitionListeners(() -> transitionListeners.orderedStream().toList());
    // ADR-0011 C-295 (3): metric_query rules read the generic metric store (looked up at each
    // query: the store's beans may start after the engine).
    engine.metricQuerySource(metricQueries::getIfAvailable);
    // ADR-0011 C-337: the entities and owning teams of metric_query units (the entity catalog).
    engine.unitEntities(unitEntities::getIfAvailable);
    engine.captureSink(
        request -> {
          FireCaptureSink sink = captures.getIfAvailable();
          if (sink != null) {
            sink.capture(request);
          }
        });
    return engine;
  }

  /** The alert setup health check (ADR-0010 C-285 (5), REST). */
  @Bean
  public AlertHealthService alertHealthService(
      AlertRuleRepository rules,
      AlertEngine engine,
      ObjectProvider<RoutingRepository> routing,
      ObjectProvider<AudienceRepository> audience,
      ChannelRepository channels,
      ObjectProvider<PersonalMail> mail,
      MaintenanceService windows,
      MaintenanceRepository windowStore,
      AppDirectory apps,
      Clock clock) {
    return new AlertHealthService(
        new AlertHealthService.Sources(
            rules::listLive,
            engine::ruleHealth,
            engine::activeAlerts,
            () -> {
              RoutingRepository r = routing.getIfAvailable();
              return r == null ? RoutingConfig.EMPTY : RoutingConfigs.load(r);
            },
            () -> {
              AudienceRepository people = audience.getIfAvailable();
              return people == null ? Audience.EMPTY : Audiences.load(people);
            },
            () -> channels.list(clock.instant(), 1_000),
            id ->
                channels.referencedByRule(id)
                    || channels.referencedByPolicy(id)
                    || channels.referencedByTeam(id),
            () -> {
              PersonalMail m = mail.getIfAvailable();
              return m != null && m.smtpConfigured();
            },
            windows::list,
            () -> List.copyOf(apps.apps(windowStore.allAppIds(5_000)).values()),
            id -> {
              AudienceRepository people = audience.getIfAvailable();
              if (people == null) {
                return null;
              }
              var c = people.memberCounts(id);
              return new int[] {c.members(), c.withEmail()};
            }),
        clock,
        windows.zone());
  }

  /** Maintenance windows (ADR-0010 C-285 (2), REST and the engine). */
  @Bean
  public MaintenanceService maintenanceService(
      MaintenanceRepository windows,
      AlertRuleRepository rules,
      Clock clock,
      ArgosProperties properties,
      ObjectProvider<AudienceRepository> audience) {
    ZoneId zone = properties.server() == null ? ZoneId.of("UTC") : properties.server().timezone();
    return new MaintenanceService(
        windows,
        rules,
        clock,
        zone,
        () -> {
          AudienceRepository people = audience.getIfAvailable();
          return people == null ? Audience.EMPTY : Audiences.load(people);
        });
  }

  /** Notification policies, inhibition rules and the routing preview (ADR-0010 C-274, REST). */
  @Bean
  public RoutingService alertRoutingService(
      RoutingRepository routing,
      AppDirectory apps,
      AlertEngine engine,
      ObjectProvider<AudienceRepository> audience) {
    return new RoutingService(routing, apps, engine, audience.getIfAvailable());
  }

  /** Rule management (REST, step A2). */
  @Bean
  public AlertRuleService alertRuleService(
      AlertRuleRepository rules, TemplateService templates, AlertEngine engine) {
    return new AlertRuleService(rules, templates, engine);
  }

  /** One-off mutes (REST): one-off maintenance windows of origin mute (ADR-0010 C-285 (2)). */
  @Bean
  public MuteService muteService(
      MuteRepository mutes,
      AlertRuleRepository rules,
      MaintenanceService windows,
      CatalogRepository catalog,
      Clock clock) {
    return new MuteService(
        mutes, rules, windows, id -> catalog.instance(id).map(i -> i.appId()), clock);
  }

  /** The read side: active alerts, event history, statistics, failed deliveries (REST). */
  @Bean
  public AlertStatusService alertStatusService(
      AlertEngine engine, AlertQueryRepository queries, Clock clock, ArgosProperties properties) {
    return new AlertStatusService(
        engine, queries, clock, properties.web() == null ? null : properties.web().publicUrl());
  }

  /** Rule previews over the minute rollups (REST, heavy bucket). */
  @Bean
  public RulePreviewService rulePreviewService(
      ObjectProvider<QueryExecutor> queries,
      Clock clock,
      ObjectProvider<MetricQueryService> metricQueries) {
    return new RulePreviewService(queries::getIfAvailable, clock, metricQueries::getIfAvailable);
  }
}
