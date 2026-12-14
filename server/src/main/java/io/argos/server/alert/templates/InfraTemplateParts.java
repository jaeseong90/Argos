/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.Condition;
import io.argos.server.alert.rule.RuleSpec.Recover;
import io.argos.server.alert.templates.DefaultTemplates.Part;
import io.argos.server.alert.templates.DefaultTemplates.Scope;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.metricstore.api.Aggregation;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The shape of every host, EC2, MSK and Kafka template (ADR-0011 C-333, docs/27 section 2.3): one
 * manual {@code metric_query} part at server scope with the rule label {@code infra=<key>}; an
 * outage template (marked in docs/27) declares an incident on a critical firing.
 */
final class InfraTemplateParts {

  /** The rule label of the infrastructure templates (docs/27 section 2.3). */
  static final String LABEL = "infra";

  private InfraTemplateParts() {}

  /**
   * One template.
   *
   * @param key the template key (docs/27 section 2.3)
   * @param name the English rule name
   * @param metric the metric of the query
   * @param filters tag filters of the query
   * @param time the time aggregation of each series over the window
   * @param space the aggregation across the series of a group
   * @param groupBy the group-by keys
   * @param window the evaluation window
   * @param forDuration how long the condition must hold
   * @param condition the warn and critical thresholds
   * @param recover the recovery threshold, or null
   * @param outage whether a critical firing declares an incident ({@code declare_incident})
   */
  static Template one(
      String key,
      String name,
      String metric,
      Map<String, List<String>> filters,
      Aggregation time,
      Aggregation space,
      List<String> groupBy,
      Duration window,
      Duration forDuration,
      Condition condition,
      @Nullable Recover recover,
      boolean outage) {
    RuleSpec spec =
        new RuleSpec(
            name,
            true,
            null,
            null,
            new RuleSpec.Target(null, null, RuleSpec.TargetType.METRIC, List.of()),
            RuleSpec.Kind.HTTP,
            "metric_query",
            window,
            forDuration,
            RuleSpec.EvaluationUnit.APP,
            condition,
            recover,
            0,
            RuleSpec.NoData.IGNORE,
            RuleCodec.DEFAULT_WARMUP,
            List.of(),
            List.of(),
            RuleSpec.Channels.NONE,
            RuleCodec.DEFAULT_RENOTIFY,
            null,
            null,
            Map.of(LABEL, key),
            outage
                ? new RuleSpec.Options(
                    0, RuleSpec.Capture.NONE, RuleSpec.DeclareIncident.ON_CRITICAL)
                : null,
            new RuleSpec.MetricQuerySpec(metric, filters, time, space, groupBy));
    return new Template(key, name, 1, "manual", List.of(new Part(Scope.SERVER, spec)));
  }
}
