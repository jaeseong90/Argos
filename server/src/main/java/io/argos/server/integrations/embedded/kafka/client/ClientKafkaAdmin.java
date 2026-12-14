/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka.client;

import io.argos.server.integrations.kafka.KafkaAdmin;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.DescribeClusterOptions;
import org.apache.kafka.clients.admin.DescribeClusterResult;
import org.apache.kafka.clients.admin.DescribeConfigsOptions;
import org.apache.kafka.clients.admin.DescribeConfigsResult;
import org.apache.kafka.clients.admin.DescribeConsumerGroupsOptions;
import org.apache.kafka.clients.admin.DescribeConsumerGroupsResult;
import org.apache.kafka.clients.admin.DescribeTopicsOptions;
import org.apache.kafka.clients.admin.DescribeTopicsResult;
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsOptions;
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsResult;
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsSpec;
import org.apache.kafka.clients.admin.ListGroupsOptions;
import org.apache.kafka.clients.admin.ListGroupsResult;
import org.apache.kafka.clients.admin.ListOffsetsOptions;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.GroupState;
import org.apache.kafka.common.KafkaFuture;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;

/**
 * {@link KafkaAdmin} on a Kafka {@link Admin} client: read calls only (SEC-140). Every call waits
 * at most the request timeout; consumer group offsets are read {@value #GROUP_OFFSETS_IN_FLIGHT}
 * groups at a time (docs/27 section 3.2.2).
 */
final class ClientKafkaAdmin implements KafkaAdmin {

  /** Groups whose offsets are read at the same time. */
  static final int GROUP_OFFSETS_IN_FLIGHT = 4;

  /** Groups per describe call. */
  static final int DESCRIBE_GROUPS_BATCH = 50;

  /** Partitions per list offsets call. */
  static final int OFFSETS_BATCH = 5_000;

  private static final long WAIT_MS = ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS + 5_000L;

  private final Admin admin;
  private final boolean awsIam;

  ClientKafkaAdmin(Admin admin, boolean awsIam) {
    this.admin = admin;
    this.awsIam = awsIam;
  }

  @Override
  public ClusterInfo describeCluster() {
    DescribeClusterResult r =
        admin.describeCluster(
            new DescribeClusterOptions().timeoutMs(ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS));
    Collection<Node> nodes = get(r.nodes(), KafkaErrors.Call.CONNECT);
    Node controller = get(r.controller(), KafkaErrors.Call.CONNECT);
    String clusterId = get(r.clusterId(), KafkaErrors.Call.CONNECT);
    List<BrokerInfo> brokers = new ArrayList<>();
    for (Node n : nodes) {
      brokers.add(new BrokerInfo(n.id(), n.host(), n.port(), n.hasRack() ? n.rack() : null));
    }
    int controllerId = controller == null || controller.isEmpty() ? -1 : controller.id();
    return new ClusterInfo(clusterId, controllerId, brokers);
  }

  @Override
  public List<TopicListing> listTopics() {
    Collection<org.apache.kafka.clients.admin.TopicListing> listings =
        get(
            admin
                .listTopics(
                    new ListTopicsOptions()
                        .listInternal(true)
                        .timeoutMs(ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS))
                .listings(),
            KafkaErrors.Call.OTHER);
    List<TopicListing> out = new ArrayList<>(listings.size());
    for (org.apache.kafka.clients.admin.TopicListing t : listings) {
      out.add(new TopicListing(t.name(), t.isInternal()));
    }
    return out;
  }

  @Override
  public Map<String, TopicInfo> describeTopics(Collection<String> topics) {
    if (topics.isEmpty()) {
      return Map.of();
    }
    DescribeTopicsResult r =
        admin.describeTopics(
            topics,
            new DescribeTopicsOptions().timeoutMs(ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS));
    Map<String, TopicInfo> out = new LinkedHashMap<>();
    Throwable denied = null;
    for (Map.Entry<String, KafkaFuture<TopicDescription>> e : r.topicNameValues().entrySet()) {
      TopicDescription d;
      try {
        d = e.getValue().get(WAIT_MS, TimeUnit.MILLISECONDS);
      } catch (InterruptedException ex) {
        throw KafkaErrors.failure(ex, KafkaErrors.Call.OTHER, awsIam);
      } catch (ExecutionException | TimeoutException ex) {
        Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
        if (cause instanceof UnknownTopicOrPartitionException) {
          continue;
        }
        if (KafkaErrors.authorization(cause)) {
          denied = cause;
          continue;
        }
        throw KafkaErrors.failure(ex, KafkaErrors.Call.OTHER, awsIam);
      }
      List<PartitionInfo> partitions = new ArrayList<>(d.partitions().size());
      for (TopicPartitionInfo p : d.partitions()) {
        Node leader = p.leader();
        partitions.add(
            new PartitionInfo(
                p.partition(),
                leader == null || leader.isEmpty() ? -1 : leader.id(),
                p.replicas().size(),
                p.isr().size()));
      }
      out.put(d.name(), new TopicInfo(d.name(), d.isInternal(), partitions));
    }
    if (out.isEmpty() && denied != null) {
      throw KafkaErrors.failure(denied, KafkaErrors.Call.OTHER, awsIam);
    }
    return out;
  }

  @Override
  public Map<Tp, Long> endOffsets(Collection<Tp> partitions) {
    Map<Tp, Long> out = new HashMap<>();
    List<Tp> all = new ArrayList<>(partitions);
    Throwable last = null;
    for (int i = 0; i < all.size(); i += OFFSETS_BATCH) {
      Map<TopicPartition, OffsetSpec> request = new HashMap<>();
      for (Tp tp : all.subList(i, Math.min(all.size(), i + OFFSETS_BATCH))) {
        request.put(new TopicPartition(tp.topic(), tp.partition()), OffsetSpec.latest());
      }
      ListOffsetsResult r =
          admin.listOffsets(
              request,
              new ListOffsetsOptions().timeoutMs(ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS));
      for (TopicPartition tp : request.keySet()) {
        try {
          long offset = r.partitionResult(tp).get(WAIT_MS, TimeUnit.MILLISECONDS).offset();
          if (offset >= 0) {
            out.put(new Tp(tp.topic(), tp.partition()), offset);
          }
        } catch (InterruptedException ex) {
          throw KafkaErrors.failure(ex, KafkaErrors.Call.OTHER, awsIam);
        } catch (ExecutionException | TimeoutException ex) {
          last = ex;
        }
      }
    }
    if (out.isEmpty() && last != null) {
      throw KafkaErrors.failure(last, KafkaErrors.Call.OTHER, awsIam);
    }
    return out;
  }

  @Override
  public List<GroupListing> listConsumerGroups() {
    ListGroupsResult r =
        admin.listGroups(
            ListGroupsOptions.forConsumerGroups()
                .timeoutMs(ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS));
    Collection<org.apache.kafka.clients.admin.GroupListing> valid =
        get(r.valid(), KafkaErrors.Call.OTHER);
    if (valid.isEmpty()) {
      Collection<Throwable> errors = get(r.errors(), KafkaErrors.Call.OTHER);
      if (!errors.isEmpty()) {
        throw KafkaErrors.failure(errors.iterator().next(), KafkaErrors.Call.OTHER, awsIam);
      }
    }
    List<GroupListing> out = new ArrayList<>(valid.size());
    for (org.apache.kafka.clients.admin.GroupListing g : valid) {
      out.add(new GroupListing(g.groupId(), g.groupState().map(GroupState::toString).orElse(null)));
    }
    return out;
  }

  @Override
  public GroupOffsets groupOffsets(Collection<String> groupIds) {
    Map<String, Map<Tp, Long>> offsets = new HashMap<>();
    Map<String, String> failed = new HashMap<>();
    List<String> ids = new ArrayList<>(groupIds);
    for (int i = 0; i < ids.size(); i += GROUP_OFFSETS_IN_FLIGHT) {
      Map<String, ListConsumerGroupOffsetsSpec> specs = new LinkedHashMap<>();
      for (String id : ids.subList(i, Math.min(ids.size(), i + GROUP_OFFSETS_IN_FLIGHT))) {
        specs.put(id, new ListConsumerGroupOffsetsSpec());
      }
      ListConsumerGroupOffsetsResult r =
          admin.listConsumerGroupOffsets(
              specs,
              new ListConsumerGroupOffsetsOptions()
                  .timeoutMs(ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS));
      for (String id : specs.keySet()) {
        try {
          Map<TopicPartition, OffsetAndMetadata> m =
              r.partitionsToOffsetAndMetadata(id).get(WAIT_MS, TimeUnit.MILLISECONDS);
          Map<Tp, Long> g = new HashMap<>();
          for (Map.Entry<TopicPartition, OffsetAndMetadata> e : m.entrySet()) {
            if (e.getValue() != null && e.getValue().offset() >= 0) {
              g.put(new Tp(e.getKey().topic(), e.getKey().partition()), e.getValue().offset());
            }
          }
          offsets.put(id, g);
        } catch (InterruptedException ex) {
          throw KafkaErrors.failure(ex, KafkaErrors.Call.OTHER, awsIam);
        } catch (ExecutionException | TimeoutException ex) {
          failed.put(id, KafkaErrors.failure(ex, KafkaErrors.Call.OTHER, awsIam).reason());
        }
      }
    }
    return new GroupOffsets(offsets, failed);
  }

  @Override
  public Map<String, GroupDescription> describeGroups(Collection<String> groupIds) {
    Map<String, GroupDescription> out = new HashMap<>();
    List<String> ids = new ArrayList<>(groupIds);
    Throwable last = null;
    for (int i = 0; i < ids.size(); i += DESCRIBE_GROUPS_BATCH) {
      DescribeConsumerGroupsResult r =
          admin.describeConsumerGroups(
              ids.subList(i, Math.min(ids.size(), i + DESCRIBE_GROUPS_BATCH)),
              new DescribeConsumerGroupsOptions()
                  .timeoutMs(ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS));
      for (Map.Entry<String, KafkaFuture<ConsumerGroupDescription>> e :
          r.describedGroups().entrySet()) {
        try {
          ConsumerGroupDescription d = e.getValue().get(WAIT_MS, TimeUnit.MILLISECONDS);
          GroupState state = d.groupState();
          out.put(
              e.getKey(),
              new GroupDescription(
                  e.getKey(), state == null ? "Unknown" : state.toString(), d.members().size()));
        } catch (InterruptedException ex) {
          throw KafkaErrors.failure(ex, KafkaErrors.Call.OTHER, awsIam);
        } catch (ExecutionException | TimeoutException ex) {
          last = ex;
        }
      }
    }
    if (out.isEmpty() && last != null) {
      throw KafkaErrors.failure(last, KafkaErrors.Call.OTHER, awsIam);
    }
    return out;
  }

  @Override
  public Map<String, Integer> minInSyncReplicas(Collection<String> topics) {
    if (topics.isEmpty()) {
      return Map.of();
    }
    List<ConfigResource> resources = new ArrayList<>();
    for (String t : topics) {
      resources.add(new ConfigResource(ConfigResource.Type.TOPIC, t));
    }
    DescribeConfigsResult r =
        admin.describeConfigs(
            resources,
            new DescribeConfigsOptions()
                .includeSynonyms(false)
                .includeDocumentation(false)
                .timeoutMs(ClientKafkaAdminFactory.REQUEST_TIMEOUT_MS));
    Map<String, Integer> out = new HashMap<>();
    Throwable last = null;
    for (Map.Entry<ConfigResource, KafkaFuture<Config>> e : r.values().entrySet()) {
      try {
        ConfigEntry entry =
            e.getValue().get(WAIT_MS, TimeUnit.MILLISECONDS).get("min.insync.replicas");
        if (entry != null && entry.value() != null) {
          out.put(e.getKey().name(), Integer.parseInt(entry.value().strip()));
        }
      } catch (NumberFormatException ex) {
        // An unreadable value counts as unknown.
      } catch (InterruptedException ex) {
        throw KafkaErrors.failure(ex, KafkaErrors.Call.OTHER, awsIam);
      } catch (ExecutionException | TimeoutException ex) {
        last = ex;
      }
    }
    if (out.isEmpty() && last != null) {
      throw KafkaErrors.failure(last, KafkaErrors.Call.OTHER, awsIam);
    }
    return out;
  }

  @Override
  public void close() {
    try {
      admin.close(Duration.ofSeconds(5));
    } catch (RuntimeException e) {
      // Closing never fails the caller.
    }
  }

  private <T> T get(KafkaFuture<T> future, KafkaErrors.Call call) {
    try {
      return future.get(WAIT_MS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException | ExecutionException | TimeoutException e) {
      throw KafkaErrors.failure(e, call, awsIam);
    }
  }
}
