/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.templates;

import io.argos.server.alert.rule.RuleSpec.Condition;
import io.argos.server.alert.rule.RuleSpec.Operator;
import io.argos.server.alert.templates.DefaultTemplates.Template;
import io.argos.server.metricstore.api.Aggregation;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The Host templates over the host_ (host agent, docs/27 section 3.3) metrics (ADR-0011 C-333,
 * docs/27 section 2.3: host_down, host_cpu, host_memory, host_disk_full, host_inodes, host_swap,
 * host_load, host_process_missing, host_network_errors), and the nginx templates over the nginx_
 * metrics the same host agent reads from a local stub_status page (nginx_down,
 * nginx_dropped_connections) and the nginx access log metric of the server (nginx_5xx_rate over
 * {@code nginx_http_5xx_percent}, ADR-0011 C-340: warning only, no incident by default, since a
 * share of 5xx is a symptom of the application behind nginx, whose own alerts open the incident),
 * built with {@link InfraTemplateParts#one}. Owned by the INFRA-HOST lane.
 *
 * <p>The host agent's HTTP checks and its own health (docs/27 section 3.3.12, ADR-0011 C-343 (2),
 * (4)): http_check_down (a local HTTP check failing for two minutes, critical, declares an incident
 * like host_down), host_agent_log_queue_filling (the log exporter's send queue over half full for
 * ten minutes, warning: the server does not take the lines as fast as the host writes them) and
 * host_agent_send_failing (the agent dropping data it could not send, for five minutes, warning).
 * Each is inhibited by host_down (V053).
 *
 * <p>The series labels of disks and network interfaces are {@code fs_device}, {@code disk_device}
 * and {@code net_interface}: {@code device} and {@code interface} are reserved entity tags of
 * network device monitoring ({@code MetricTags.RESERVED}) and cannot be series labels (docs/27
 * section 2.2 note). The presence templates (watched process, nginx) take the largest value of the
 * window, so a single late scrape does not fire them; host_down keeps docs/27's average.
 */
public final class HostTemplates {

  public static final String HOST_DOWN = "host_down";
  public static final String HOST_CPU = "host_cpu";
  public static final String HOST_MEMORY = "host_memory";
  public static final String HOST_DISK_FULL = "host_disk_full";
  public static final String HOST_INODES = "host_inodes";
  public static final String HOST_SWAP = "host_swap";
  public static final String HOST_LOAD = "host_load";
  public static final String HOST_PROCESS_MISSING = "host_process_missing";
  public static final String HOST_NETWORK_ERRORS = "host_network_errors";
  public static final String NGINX_DOWN = "nginx_down";
  public static final String NGINX_DROPPED_CONNECTIONS = "nginx_dropped_connections";
  public static final String NGINX_5XX_RATE = "nginx_5xx_rate";
  public static final String HTTP_CHECK_DOWN = "http_check_down";
  public static final String HOST_AGENT_LOG_QUEUE_FILLING = "host_agent_log_queue_filling";
  public static final String HOST_AGENT_SEND_FAILING = "host_agent_send_failing";

  private static final List<String> HOST = List.of("host");
  private static final List<String> MOUNT = List.of("host", "mountpoint");
  private static final List<String> PROCESS = List.of("host", "process");
  private static final List<String> INTERFACE = List.of("host", "net_interface");
  private static final List<String> NGINX = List.of("host", "nginx");
  private static final List<String> CHECK = List.of("host", "check");
  private static final List<String> EXPORTER = List.of("host", "exporter");
  private static final List<String> SIGNAL = List.of("host", "signal");
  private static final Duration ONE = Duration.ofMinutes(1);
  private static final Duration FIVE = Duration.ofMinutes(5);
  private static final Duration TEN = Duration.ofMinutes(10);

  private HostTemplates() {}

  /**
   * Every template, in docs/27 section 2.3 order (the nginx ones, then the HTTP check and the agent
   * health ones last).
   */
  public static List<Template> all() {
    return List.of(
        InfraTemplateParts.one(
            HOST_DOWN,
            "Host not reporting",
            "host_agent_up",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MIN,
            HOST,
            ONE,
            ONE,
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            HOST_CPU,
            "Host CPU high",
            "host_cpu_utilization",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MAX,
            HOST,
            FIVE,
            TEN,
            new Condition(Operator.GTE, 90.0, 95.0),
            null,
            false),
        InfraTemplateParts.one(
            HOST_MEMORY,
            "Host memory high",
            "host_memory_utilization",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MAX,
            HOST,
            FIVE,
            TEN,
            new Condition(Operator.GTE, 90.0, 95.0),
            null,
            false),
        InfraTemplateParts.one(
            HOST_DISK_FULL,
            "Disk almost full",
            "host_filesystem_utilization",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            MOUNT,
            FIVE,
            FIVE,
            new Condition(Operator.GTE, 85.0, 95.0),
            null,
            true),
        InfraTemplateParts.one(
            HOST_INODES,
            "Inodes almost exhausted",
            "host_filesystem_inodes_utilization",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MAX,
            MOUNT,
            FIVE,
            FIVE,
            new Condition(Operator.GTE, 85.0, 95.0),
            null,
            false),
        InfraTemplateParts.one(
            HOST_SWAP,
            "Swap in use",
            "host_swap_utilization",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MAX,
            HOST,
            FIVE,
            TEN,
            new Condition(Operator.GTE, 50.0, 80.0),
            null,
            false),
        InfraTemplateParts.one(
            HOST_LOAD,
            "Load high",
            "host_load_5m_per_cpu",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MAX,
            HOST,
            FIVE,
            TEN,
            new Condition(Operator.GTE, 2.0, 4.0),
            null,
            false),
        InfraTemplateParts.one(
            HOST_PROCESS_MISSING,
            "Watched process not running",
            "host_process_count",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MIN,
            PROCESS,
            ONE,
            ONE,
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            HOST_NETWORK_ERRORS,
            "Network errors",
            "host_network_errors",
            Map.of(),
            Aggregation.SUM,
            Aggregation.SUM,
            INTERFACE,
            FIVE,
            FIVE,
            new Condition(Operator.GT, 0.0, null),
            null,
            false),
        InfraTemplateParts.one(
            NGINX_DOWN,
            "nginx not responding",
            "nginx_up",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MIN,
            NGINX,
            ONE,
            ONE,
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            NGINX_DROPPED_CONNECTIONS,
            "nginx dropping connections",
            "nginx_connections_dropped",
            Map.of(),
            Aggregation.SUM,
            Aggregation.SUM,
            NGINX,
            FIVE,
            FIVE,
            new Condition(Operator.GT, 0.0, null),
            null,
            false),
        InfraTemplateParts.one(
            NGINX_5XX_RATE,
            "nginx 5xx responses",
            "nginx_http_5xx_percent",
            Map.of(),
            Aggregation.AVG,
            Aggregation.MAX,
            HOST,
            FIVE,
            FIVE,
            new Condition(Operator.GTE, 5.0, null),
            null,
            false),
        InfraTemplateParts.one(
            HTTP_CHECK_DOWN,
            "HTTP check failing",
            "host_http_check_up",
            Map.of(),
            Aggregation.MAX,
            Aggregation.MIN,
            CHECK,
            ONE,
            ONE,
            new Condition(Operator.LT, null, 1.0),
            null,
            true),
        InfraTemplateParts.one(
            HOST_AGENT_LOG_QUEUE_FILLING,
            "Host agent log queue filling",
            "host_agent_queue_percent",
            Map.of("signal", List.of("logs")),
            Aggregation.MIN,
            Aggregation.MAX,
            EXPORTER,
            ONE,
            TEN,
            new Condition(Operator.GT, 50.0, null),
            null,
            false),
        InfraTemplateParts.one(
            HOST_AGENT_SEND_FAILING,
            "Host agent failing to send",
            "host_agent_send_failed",
            Map.of(),
            Aggregation.SUM,
            Aggregation.SUM,
            SIGNAL,
            FIVE,
            FIVE,
            new Condition(Operator.GT, 0.0, null),
            null,
            false));
  }
}
