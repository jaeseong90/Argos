/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import io.argos.server.integrations.kafka.KafkaAdmin.ClusterInfo;
import io.argos.server.integrations.kafka.KafkaAdmin.GroupListing;
import io.argos.server.integrations.kafka.KafkaAdmin.PartitionInfo;
import io.argos.server.integrations.kafka.KafkaAdmin.TopicInfo;
import io.argos.server.integrations.kafka.KafkaAdmin.TopicListing;
import io.argos.server.integrations.kafka.KafkaAdmin.Tp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The connection test of the registration form (docs/27 section 4): the calls of a poll, once, on a
 * few topics and groups, with the answer of each.
 *
 * <ol>
 *   <li>{@code connect}: {@code DescribeCluster}: brokers, controller and cluster id, or why the
 *       brokers cannot be reached or refuse the sign-in;
 *   <li>{@code topics}: the topic list and the partitions of the first {@value #SAMPLE} topics;
 *   <li>{@code offsets}: the end offsets of those partitions;
 *   <li>{@code groups}: the consumer group list and the offsets and members of the first {@value
 *       #SAMPLE} groups;
 *   <li>{@code configs}: the {@code min.insync.replicas} of the first topic.
 * </ol>
 *
 * A failed connect, topics or offsets step fails the test; a denied groups or configs step is a
 * warning (the cluster metrics work without it).
 */
public final class KafkaTester {
  private KafkaTester() {}

  /** Topics and groups the test reads at most. */
  static final int SAMPLE = 5;

  /** The outcome of a step or of the test. */
  public enum StepStatus {
    OK,
    WARNING,
    FAILED,
    SKIPPED;

    /** The API name. */
    public String key() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * One step.
   *
   * @param id {@code connect}, {@code topics}, {@code offsets}, {@code groups} or {@code configs}
   * @param status its outcome
   * @param reason the reason code of a warning or failure, or null
   * @param detail what was found or the error class, or null
   * @param durationMs how long it took
   */
  public record Step(
      String id,
      StepStatus status,
      @Nullable String reason,
      @Nullable String detail,
      long durationMs) {}

  /**
   * The test result.
   *
   * @param status the worst step
   * @param reason the reason of the first failed or warning step, or null
   * @param hint its hint, or null
   * @param steps every step in order
   * @param facts the cluster id and counts found
   * @param durationMs how long the test took
   */
  public record Report(
      StepStatus status,
      @Nullable String reason,
      @Nullable String hint,
      List<Step> steps,
      Map<String, String> facts,
      long durationMs) {}

  private static final List<String> IDS =
      List.of("connect", "topics", "offsets", "groups", "configs");

  /** The report of a test that could not start (no password, settings the client refuses). */
  public static Report failed(String reason, @Nullable String detail) {
    List<Step> steps = new ArrayList<>();
    steps.add(new Step("connect", StepStatus.FAILED, reason, detail, 0));
    for (String id : IDS.subList(1, IDS.size())) {
      steps.add(new Step(id, StepStatus.SKIPPED, null, null, 0));
    }
    return new Report(StepStatus.FAILED, reason, KafkaReasons.hint(reason), steps, Map.of(), 0);
  }

  /** Runs the steps against {@code admin}. */
  public static Report test(KafkaAdmin admin, Clock clock) {
    Instant started = clock.instant();
    List<Step> steps = new ArrayList<>();
    Map<String, String> facts = new LinkedHashMap<>();
    // 1. The cluster.
    Instant t0 = clock.instant();
    try {
      ClusterInfo info = admin.describeCluster();
      if (info.clusterId() != null) {
        facts.put("cluster_id", info.clusterId());
      }
      facts.put("brokers", Integer.toString(info.brokers().size()));
      facts.put(
          "controller", info.controllerId() >= 0 ? Integer.toString(info.controllerId()) : "none");
      steps.add(
          new Step(
              "connect", StepStatus.OK, null, info.brokers().size() + " brokers", ms(t0, clock)));
    } catch (KafkaFailure f) {
      steps.add(new Step("connect", StepStatus.FAILED, f.reason(), f.detail(), ms(t0, clock)));
      for (String id : IDS.subList(1, IDS.size())) {
        steps.add(new Step(id, StepStatus.SKIPPED, null, null, 0));
      }
      return report(steps, facts, started, clock);
    }
    // 2. Topics.
    t0 = clock.instant();
    List<TopicInfo> sample = List.of();
    try {
      List<String> names =
          admin.listTopics().stream()
              .filter(t -> !t.internal())
              .map(TopicListing::name)
              .sorted()
              .toList();
      facts.put("topics", Integer.toString(names.size()));
      sample =
          List.copyOf(
              admin.describeTopics(names.subList(0, Math.min(SAMPLE, names.size()))).values());
      steps.add(new Step("topics", StepStatus.OK, null, names.size() + " topics", ms(t0, clock)));
    } catch (KafkaFailure f) {
      steps.add(new Step("topics", StepStatus.FAILED, f.reason(), f.detail(), ms(t0, clock)));
    }
    // 3. End offsets.
    t0 = clock.instant();
    List<Tp> partitions = new ArrayList<>();
    for (TopicInfo t : sample) {
      for (PartitionInfo p : t.partitions()) {
        if (p.leader() >= 0) {
          partitions.add(new Tp(t.name(), p.partition()));
        }
      }
    }
    if (partitions.isEmpty()) {
      steps.add(new Step("offsets", StepStatus.SKIPPED, null, "no topic partitions", 0));
    } else {
      try {
        int n = admin.endOffsets(partitions).size();
        steps.add(new Step("offsets", StepStatus.OK, null, n + " partitions", ms(t0, clock)));
      } catch (KafkaFailure f) {
        steps.add(new Step("offsets", StepStatus.FAILED, f.reason(), f.detail(), ms(t0, clock)));
      }
    }
    // 4. Consumer groups.
    t0 = clock.instant();
    try {
      List<String> groups =
          admin.listConsumerGroups().stream().map(GroupListing::groupId).sorted().toList();
      facts.put("groups", Integer.toString(groups.size()));
      List<String> few = groups.subList(0, Math.min(SAMPLE, groups.size()));
      if (!few.isEmpty()) {
        KafkaAdmin.GroupOffsets o = admin.groupOffsets(few);
        admin.describeGroups(few);
        if (!o.failed().isEmpty()) {
          throw new KafkaFailure(
              KafkaReasons.GROUPS_NOT_AUTHORIZED, o.failed().size() + " groups not readable");
        }
      }
      steps.add(new Step("groups", StepStatus.OK, null, groups.size() + " groups", ms(t0, clock)));
    } catch (KafkaFailure f) {
      String reason =
          f.reason().equals(KafkaReasons.NOT_AUTHORIZED)
              ? KafkaReasons.GROUPS_NOT_AUTHORIZED
              : f.reason();
      steps.add(new Step("groups", warnOrFail(reason), reason, f.detail(), ms(t0, clock)));
    }
    // 5. Topic configurations.
    t0 = clock.instant();
    if (sample.isEmpty()) {
      steps.add(new Step("configs", StepStatus.SKIPPED, null, "no topics", 0));
    } else {
      try {
        Map<String, Integer> m = admin.minInSyncReplicas(List.of(sample.get(0).name()));
        steps.add(
            new Step(
                "configs",
                StepStatus.OK,
                null,
                m.isEmpty() ? "no value" : "min.insync.replicas " + m.values().iterator().next(),
                ms(t0, clock)));
      } catch (KafkaFailure f) {
        String reason =
            f.reason().equals(KafkaReasons.NOT_AUTHORIZED)
                ? KafkaReasons.CONFIGS_NOT_AUTHORIZED
                : f.reason();
        steps.add(new Step("configs", warnOrFail(reason), reason, f.detail(), ms(t0, clock)));
      }
    }
    return report(steps, facts, started, clock);
  }

  private static StepStatus warnOrFail(String reason) {
    return reason.equals(KafkaReasons.GROUPS_NOT_AUTHORIZED)
            || reason.equals(KafkaReasons.CONFIGS_NOT_AUTHORIZED)
        ? StepStatus.WARNING
        : StepStatus.FAILED;
  }

  private static Report report(
      List<Step> steps, Map<String, String> facts, Instant started, Clock clock) {
    StepStatus overall = StepStatus.OK;
    String reason = null;
    for (Step s : steps) {
      if (s.status() == StepStatus.FAILED) {
        if (overall != StepStatus.FAILED) {
          reason = s.reason();
        }
        overall = StepStatus.FAILED;
      } else if (s.status() == StepStatus.WARNING && overall == StepStatus.OK) {
        overall = StepStatus.WARNING;
        reason = s.reason();
      }
    }
    return new Report(
        overall,
        reason,
        reason == null ? null : KafkaReasons.hint(reason),
        List.copyOf(steps),
        Collections.unmodifiableMap(new LinkedHashMap<>(facts)),
        ms(started, clock));
  }

  private static long ms(Instant from, Clock clock) {
    return Math.max(0, Duration.between(from, clock.instant()).toMillis());
  }
}
