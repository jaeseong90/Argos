/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import io.argos.server.alert.rule.RuleCodec;
import io.argos.server.alert.rule.RuleSpec;
import io.argos.server.alert.rule.RuleSpec.Condition;
import io.argos.server.alert.rule.RuleSpec.Operator;
import io.argos.server.alert.rule.RuleSpec.Recover;
import io.argos.server.alert.templates.DefaultTemplates.Part;
import io.argos.server.alert.templates.DefaultTemplates.Scope;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.metricstore.api.Aggregation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The 17 network device monitoring templates (docs/24 section 10, ADR-0011 C-307 (8)): generic
 * metric monitors over the {@code snmp_*} metrics, manual (offered with the first registered
 * device). Every rule carries the label {@code ndm=<key>}; the default inhibition rules (V036)
 * match it: a down device inhibits the other alerts of the same {@code device}, a link down
 * inhibits the utilisation, error, discard and speed alerts of the same {@code interface}, an
 * unresponsive device inhibits its health and interface alerts. Link-down and flap templates cover
 * critical interfaces only ({@code interface_critical:true}).
 */
public final class NetworkTemplates {

  /** The rule label the inhibition rules match. */
  public static final String LABEL = "ndm";

  public static final String DEVICE_DOWN = "ndm_device_down";
  public static final String SNMP_UNRESPONSIVE = "ndm_snmp_unresponsive";
  public static final String LINK_DOWN = "ndm_link_down";
  public static final String FLAPS = "ndm_flaps";
  public static final String BANDWIDTH = "ndm_bandwidth";
  public static final String ERRORS = "ndm_errors";
  public static final String DISCARDS = "ndm_discards";
  public static final String SPEED_DEGRADED = "ndm_speed_degraded";
  public static final String CPU = "ndm_cpu";
  public static final String MEMORY = "ndm_memory";
  public static final String HARDWARE = "ndm_hardware";
  public static final String REBOOT = "ndm_reboot";
  public static final String BGP_PEER_DOWN = "ndm_bgp_peer_down";
  public static final String HA = "ndm_ha";
  public static final String UPS = "ndm_ups";
  public static final String COLLECTION = "ndm_collection";
  public static final String TRAP = "ndm_trap";

  private static final Map<String, List<String>> CRITICAL =
      Map.of("interface_critical", List.of("true"));

  private NetworkTemplates() {}

  /** Every template, in docs/24 section 10 order. */
  public static List<Template> all() {
    List<Template> out = new ArrayList<>();
    out.add(
        one(
            DEVICE_DOWN,
            "Network device down",
            "snmp_device_down",
            Map.of(),
            Aggregation.AVG,
            List.of("device"),
            Duration.ofMinutes(1),
            Duration.ofMinutes(1),
            new Condition(Operator.GTE, null, 0.75),
            new Recover(0.0, Duration.ofMinutes(2))));
    out.add(
        one(
            SNMP_UNRESPONSIVE,
            "SNMP not answering",
            "snmp_device_snmp_unresponsive",
            Map.of(),
            Aggregation.MIN,
            List.of("device"),
            Duration.ofMinutes(3),
            Duration.ZERO,
            new Condition(Operator.GTE, 1.0, null),
            null));
    out.add(
        one(
            LINK_DOWN,
            "Network link down",
            "snmp_if_link_down",
            CRITICAL,
            Aggregation.MAX,
            List.of("device", "interface"),
            Duration.ofMinutes(1),
            Duration.ofMinutes(1),
            new Condition(Operator.GT, null, 0.0),
            new Recover(0.0, Duration.ofMinutes(1))));
    out.add(
        one(
            FLAPS,
            "Network link flapping",
            "snmp_if_flaps",
            CRITICAL,
            Aggregation.SUM,
            List.of("device", "interface"),
            Duration.ofMinutes(10),
            Duration.ZERO,
            new Condition(Operator.GTE, 4.0, null),
            new Recover(2.0, Duration.ZERO)));
    out.add(
        one(
            BANDWIDTH,
            "Interface bandwidth utilisation",
            "snmp_if_utilization_percent",
            Map.of(),
            Aggregation.AVG,
            List.of("device", "interface", "direction"),
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GT, 80.0, 90.0),
            new Recover(75.0, Duration.ZERO)));
    out.add(
        one(
            ERRORS,
            "Interface error rate",
            "snmp_if_error_percent",
            Map.of(),
            Aggregation.AVG,
            List.of("device", "interface", "direction"),
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GT, 0.1, 5.0),
            new Recover(0.05, Duration.ZERO)));
    out.add(
        one(
            DISCARDS,
            "Interface discard rate",
            "snmp_if_discard_percent",
            Map.of(),
            Aggregation.AVG,
            List.of("device", "interface", "direction"),
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GT, 0.1, 5.0),
            new Recover(0.05, Duration.ZERO)));
    out.add(
        one(
            SPEED_DEGRADED,
            "Interface speed degraded",
            "snmp_if_speed_degraded",
            Map.of(),
            Aggregation.MIN,
            List.of("device", "interface"),
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GTE, 1.0, null),
            new Recover(0.0, Duration.ZERO)));
    out.add(
        one(
            CPU,
            "Network device CPU",
            "snmp_cpu_utilization_percent",
            Map.of(),
            Aggregation.AVG,
            List.of("device", "cpu"),
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GT, 80.0, 90.0),
            new Recover(75.0, Duration.ZERO)));
    out.add(
        one(
            MEMORY,
            "Network device memory",
            "snmp_memory_utilization_percent",
            Map.of(),
            Aggregation.AVG,
            List.of("device", "pool"),
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GT, 85.0, 95.0),
            new Recover(80.0, Duration.ZERO)));
    out.add(
        new Template(
            HARDWARE,
            "Network device hardware",
            1,
            "manual",
            List.of(
                part(
                    HARDWARE,
                    "Temperature sensor status",
                    "snmp_temperature_status",
                    Map.of(),
                    Aggregation.MAX,
                    List.of("device", "sensor"),
                    Duration.ofMinutes(2),
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 2.0),
                    new Recover(0.0, Duration.ofMinutes(5))),
                part(
                    HARDWARE,
                    "Fan status",
                    "snmp_fan_status",
                    Map.of(),
                    Aggregation.MAX,
                    List.of("device", "fan"),
                    Duration.ofMinutes(2),
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 2.0),
                    new Recover(0.0, Duration.ofMinutes(5))),
                part(
                    HARDWARE,
                    "Power supply status",
                    "snmp_psu_status",
                    Map.of(),
                    Aggregation.MAX,
                    List.of("device", "psu"),
                    Duration.ofMinutes(2),
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 2.0),
                    new Recover(0.0, Duration.ofMinutes(5))),
                part(
                    HARDWARE,
                    "Module status",
                    "snmp_module_status",
                    Map.of(),
                    Aggregation.MAX,
                    List.of("device", "module"),
                    Duration.ofMinutes(2),
                    Duration.ZERO,
                    new Condition(Operator.GTE, null, 2.0),
                    new Recover(0.0, Duration.ofMinutes(5))))));
    out.add(
        one(
            REBOOT,
            "Network device restarted",
            "snmp_device_reboots",
            Map.of(),
            Aggregation.SUM,
            List.of("device"),
            Duration.ofMinutes(5),
            Duration.ZERO,
            new Condition(Operator.GT, 0.0, null),
            null));
    out.add(
        one(
            BGP_PEER_DOWN,
            "BGP peer down",
            "snmp_bgp_peer_down",
            Map.of(),
            Aggregation.MAX,
            List.of("device", "peer"),
            Duration.ofMinutes(1),
            Duration.ofMinutes(1),
            new Condition(Operator.GTE, null, 1.0),
            new Recover(0.0, Duration.ZERO)));
    out.add(
        new Template(
            HA,
            "High availability",
            1,
            "manual",
            List.of(
                part(
                    HA,
                    "High availability failover",
                    "snmp_ha_failovers",
                    Map.of(),
                    Aggregation.SUM,
                    List.of("device"),
                    Duration.ofMinutes(5),
                    Duration.ZERO,
                    new Condition(Operator.GT, 0.0, null),
                    null),
                part(
                    HA,
                    "High availability not in sync",
                    "snmp_ha_sync_ok",
                    Map.of(),
                    Aggregation.MAX,
                    List.of("device"),
                    Duration.ofMinutes(5),
                    Duration.ZERO,
                    new Condition(Operator.LTE, 0.0, null),
                    new Recover(1.0, Duration.ZERO)))));
    out.add(
        new Template(
            UPS,
            "UPS",
            1,
            "manual",
            List.of(
                part(
                    UPS,
                    "UPS on battery",
                    "snmp_ups_on_battery",
                    Map.of(),
                    Aggregation.MIN,
                    List.of("device"),
                    Duration.ofMinutes(1),
                    Duration.ZERO,
                    new Condition(Operator.GTE, 1.0, null),
                    new Recover(0.0, Duration.ZERO)),
                part(
                    UPS,
                    "UPS battery low",
                    "snmp_ups_battery_percent",
                    Map.of(),
                    Aggregation.AVG,
                    List.of("device"),
                    Duration.ofMinutes(1),
                    Duration.ZERO,
                    new Condition(Operator.LT, null, 30.0),
                    new Recover(40.0, Duration.ZERO)))));
    out.add(
        one(
            COLLECTION,
            "Network collection status",
            DefaultTemplates.INTEGRATION_STATUS_METRIC,
            Map.of(
                "item",
                List.of(
                    "snmp_reachability",
                    "ping",
                    "snmp_if_state",
                    "snmp_interfaces",
                    "snmp_health",
                    "snmp_inventory",
                    "snmp_topology")),
            Aggregation.MAX,
            List.of("device", "item"),
            Duration.ofMinutes(10),
            Duration.ZERO,
            new Condition(Operator.GTE, 2.0, null),
            null));
    out.add(
        one(
            TRAP,
            "Selected SNMP trap received",
            "snmp_trap_count",
            Map.of(),
            Aggregation.SUM,
            List.of("device", "trap"),
            Duration.ofMinutes(1),
            Duration.ZERO,
            new Condition(Operator.GT, 0.0, null),
            null));
    return List.copyOf(out);
  }

  private static Template one(
      String key,
      String name,
      String metric,
      Map<String, List<String>> filters,
      Aggregation time,
      List<String> groupBy,
      Duration window,
      Duration forDuration,
      Condition condition,
      @Nullable Recover recover) {
    return new Template(
        key,
        name,
        1,
        "manual",
        List.of(
            part(
                key,
                name,
                metric,
                filters,
                time,
                groupBy,
                window,
                forDuration,
                condition,
                recover)));
  }

  private static Part part(
      String key,
      String name,
      String metric,
      Map<String, List<String>> filters,
      Aggregation time,
      List<String> groupBy,
      Duration window,
      Duration forDuration,
      Condition condition,
      @Nullable Recover recover) {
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
            Map.of(LABEL, key.substring("ndm_".length())),
            null,
            new RuleSpec.MetricQuerySpec(metric, filters, time, Aggregation.MAX, groupBy));
    return new Part(Scope.SERVER, spec);
  }
}
