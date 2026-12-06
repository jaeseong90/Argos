/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.slo;

import io.argos.server.alert.AlertRuleService;
import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.audit.AuditService;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.teams.TeamDirectory;
import io.argos.server.storage.postgres.slo.SloRepository;
import io.argos.server.storage.postgres.slo.SloRepository.SloRow;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryExecutor;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The SLO beans (ADR-0010 C-285 (9), 12 §5.10): the evaluator with its minute refresh, the service
 * behind {@code /api/v1/slos}, and the binding into the alert engine (the source of {@code
 * slo_burn_rate} and {@code slo_budget_remaining}, the SLO target names) and into the rule service
 * (the {@code slo} target check).
 */
@Configuration(proxyBeanMethods = false)
public class SloConfiguration {

  /** The evaluator ({@code argos-slo}, every minute). */
  @Bean(initMethod = "start", destroyMethod = "stop")
  public SloEvaluator sloEvaluator(SloRepository repository, QueryExecutor executor, Clock clock) {
    return new SloEvaluator(repository, executor, clock);
  }

  /** SLO management and reads (REST). */
  @Bean
  public SloService sloService(
      SloRepository repository,
      SloEvaluator evaluator,
      AppAccessPolicy access,
      TeamDirectory teams,
      DictionaryNames names,
      AlertRuleService rules,
      AuditService audit,
      QueryExecutor executor,
      Clock clock) {
    return new SloService(
        repository, evaluator, access, teams, names, rules, audit, executor, clock);
  }

  /** The SLO metrics, target names and target check of the alert engine and rule service. */
  @Bean
  public SloAlertBinding sloAlertBinding(
      AlertEngine engine,
      AlertRuleService rules,
      SloEvaluator evaluator,
      SloRepository repository) {
    engine.sloSource(
        new SloMetricProvider(evaluator), id -> repository.find(id).map(SloRow::name).orElse(null));
    rules.targetCheck(new SloRuleCheck(repository));
    return new SloAlertBinding();
  }

  /** The marker bean of the binding (created after the engine and the rule service). */
  public static final class SloAlertBinding {}
}
