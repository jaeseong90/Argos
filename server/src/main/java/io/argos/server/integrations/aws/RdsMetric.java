/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.aws;

import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * The {@code AWS/RDS} metrics the CloudWatch item requests (docs/21 section 5.4), with their Argos
 * metric names. Instance metrics use the dimension {@code DBInstanceIdentifier} and are written to
 * the instance entity; Aurora cluster metrics use {@code DBClusterIdentifier} and are written to
 * the cluster entity by one member target. A metric is requested only for the engines that publish
 * it: CloudWatch bills every metric requested, data or not.
 *
 * @param cloudWatchName the CloudWatch metric name
 * @param name the Argos metric name
 * @param unit the Argos unit
 * @param scale the factor from the CloudWatch unit to the Argos unit
 * @param stat the statistic of a 60-second period
 * @param scope where it applies
 */
public record RdsMetric(
    String cloudWatchName, String name, String unit, double scale, String stat, Scope scope) {

  /** The CloudWatch namespace. */
  public static final String NAMESPACE = "AWS/RDS";

  /** The period of every query (CloudWatch's resolution of the RDS metrics). */
  public static final int PERIOD_SECONDS = 60;

  /** Where a metric applies. */
  public enum Scope {
    /** Every RDS and Aurora instance. */
    INSTANCE,
    /** RDS instances that are not Aurora (EBS storage). */
    RDS_INSTANCE,
    /** Aurora instances. */
    AURORA_INSTANCE,
    /** PostgreSQL instances, RDS and Aurora. */
    POSTGRES_INSTANCE,
    /** RDS for PostgreSQL instances (not Aurora). */
    RDS_POSTGRES_INSTANCE,
    /** Burstable (db.t*) instances. */
    BURSTABLE_INSTANCE,
    /** The Aurora cluster (cluster storage). */
    AURORA_CLUSTER;

    /** Whether the scope is a cluster metric. */
    public boolean cluster() {
      return this == AURORA_CLUSTER;
    }
  }

  /** Bytes of a GiB. */
  public static final double GIB = 1024.0 * 1024.0 * 1024.0;

  /** The free storage percent of allocated storage (RDS, from FreeStorageSpace). */
  public static final String FREE_STORAGE_PERCENT = "aws_rds_free_storage_space_percent";

  /** The allocated storage (RDS). */
  public static final String STORAGE_TOTAL = "aws_rds_allocated_storage_bytes";

  /** The storage autoscaling limit (RDS, 0 when off). */
  public static final String STORAGE_MAX = "aws_rds_max_allocated_storage_bytes";

  /** The freeable memory percent of the instance class's memory. */
  public static final String FREEABLE_MEMORY_PERCENT = "aws_rds_freeable_memory_percent";

  /** The memory of the instance class. */
  public static final String MEMORY_TOTAL = "aws_rds_memory_total_bytes";

  /** RDS events by category (counter, label {@code category}). */
  public static final String EVENTS = "aws_rds_events";

  /** CPU. */
  public static final String CPU = "aws_rds_cpu_utilization";

  /** Freeable memory. */
  public static final String FREEABLE_MEMORY = "aws_rds_freeable_memory_bytes";

  /** Disk queue depth. */
  public static final String DISK_QUEUE_DEPTH = "aws_rds_disk_queue_depth";

  /** Free storage. */
  public static final String FREE_STORAGE = "aws_rds_free_storage_space_bytes";

  /** Read IOPS. */
  public static final String READ_IOPS = "aws_rds_read_iops";

  /** Write IOPS. */
  public static final String WRITE_IOPS = "aws_rds_write_iops";

  /** Read latency. */
  public static final String READ_LATENCY = "aws_rds_read_latency_seconds";

  /** Write latency. */
  public static final String WRITE_LATENCY = "aws_rds_write_latency_seconds";

  /** Every metric, in request order. */
  public static final List<RdsMetric> ALL =
      List.of(
          m("CPUUtilization", CPU, "percent", 1, "Average", Scope.INSTANCE),
          m("FreeableMemory", FREEABLE_MEMORY, "bytes", 1, "Average", Scope.INSTANCE),
          m("SwapUsage", "aws_rds_swap_usage_bytes", "bytes", 1, "Average", Scope.INSTANCE),
          m("DiskQueueDepth", DISK_QUEUE_DEPTH, "1", 1, "Average", Scope.INSTANCE),
          m("FreeStorageSpace", FREE_STORAGE, "bytes", 1, "Minimum", Scope.RDS_INSTANCE),
          m(
              "FreeLocalStorage",
              "aws_rds_free_local_storage_bytes",
              "bytes",
              1,
              "Minimum",
              Scope.AURORA_INSTANCE),
          m("ReadIOPS", READ_IOPS, "1/s", 1, "Average", Scope.INSTANCE),
          m("WriteIOPS", WRITE_IOPS, "1/s", 1, "Average", Scope.INSTANCE),
          m("ReadLatency", READ_LATENCY, "s", 1, "Average", Scope.INSTANCE),
          m("WriteLatency", WRITE_LATENCY, "s", 1, "Average", Scope.INSTANCE),
          m(
              "ReadThroughput",
              "aws_rds_read_throughput_bytes",
              "bytes/s",
              1,
              "Average",
              Scope.INSTANCE),
          m(
              "WriteThroughput",
              "aws_rds_write_throughput_bytes",
              "bytes/s",
              1,
              "Average",
              Scope.INSTANCE),
          m(
              "NetworkReceiveThroughput",
              "aws_rds_network_receive_bytes",
              "bytes/s",
              1,
              "Average",
              Scope.INSTANCE),
          m(
              "NetworkTransmitThroughput",
              "aws_rds_network_transmit_bytes",
              "bytes/s",
              1,
              "Average",
              Scope.INSTANCE),
          m(
              "DatabaseConnections",
              "aws_rds_database_connections",
              "1",
              1,
              "Average",
              Scope.INSTANCE),
          m("ReplicaLag", "aws_rds_replica_lag_seconds", "s", 1, "Maximum", Scope.RDS_INSTANCE),
          m(
              "AuroraReplicaLag",
              "aws_rds_aurora_replica_lag_seconds",
              "s",
              0.001,
              "Maximum",
              Scope.AURORA_INSTANCE),
          m(
              "BurstBalance",
              "aws_rds_burst_balance_percent",
              "percent",
              1,
              "Minimum",
              Scope.RDS_INSTANCE),
          m(
              "CPUCreditBalance",
              "aws_rds_cpu_credit_balance",
              "1",
              1,
              "Minimum",
              Scope.BURSTABLE_INSTANCE),
          m(
              "MaximumUsedTransactionIDs",
              "aws_rds_maximum_used_transaction_ids",
              "1",
              1,
              "Maximum",
              Scope.POSTGRES_INSTANCE),
          m(
              "TransactionLogsDiskUsage",
              "aws_rds_transaction_logs_disk_usage_bytes",
              "bytes",
              1,
              "Maximum",
              Scope.RDS_POSTGRES_INSTANCE),
          m(
              "OldestReplicationSlotLag",
              "aws_rds_oldest_replication_slot_lag_bytes",
              "bytes",
              1,
              "Maximum",
              Scope.RDS_POSTGRES_INSTANCE),
          m(
              "VolumeBytesUsed",
              "aws_rds_volume_bytes_used",
              "bytes",
              1,
              "Maximum",
              Scope.AURORA_CLUSTER),
          m(
              "AuroraVolumeBytesLeftTotal",
              "aws_rds_volume_bytes_left",
              "bytes",
              1,
              "Minimum",
              Scope.AURORA_CLUSTER));

  private static RdsMetric m(
      String cw, String name, String unit, double scale, String stat, Scope scope) {
    return new RdsMetric(cw, name, unit, scale, stat, scope);
  }

  /**
   * The instance metrics of an instance.
   *
   * @param engine the RDS engine ({@code postgres}, {@code aurora-postgresql}, ...), or null when
   *     unknown (then the target's vendor and variant decide)
   * @param aurora whether it is Aurora
   * @param postgres whether it is PostgreSQL
   * @param instanceClass the class, or null
   */
  public static List<RdsMetric> instanceMetrics(
      @Nullable String engine, boolean aurora, boolean postgres, @Nullable String instanceClass) {
    boolean isAurora = engine == null ? aurora : engine.startsWith("aurora");
    boolean isPostgres = engine == null ? postgres : engine.contains("postgres");
    boolean burstable =
        instanceClass != null && instanceClass.toLowerCase(Locale.ROOT).startsWith("db.t");
    return ALL.stream()
        .filter(
            m ->
                switch (m.scope()) {
                  case INSTANCE -> true;
                  case RDS_INSTANCE -> !isAurora;
                  case AURORA_INSTANCE -> isAurora;
                  case POSTGRES_INSTANCE -> isPostgres;
                  case RDS_POSTGRES_INSTANCE -> isPostgres && !isAurora;
                  case BURSTABLE_INSTANCE -> burstable;
                  case AURORA_CLUSTER -> false;
                })
        .toList();
  }

  /** The Aurora cluster metrics. */
  public static List<RdsMetric> clusterMetrics() {
    return ALL.stream().filter(m -> m.scope().cluster()).toList();
  }

  /**
   * The memory of an RDS instance class in bytes, or null when the class is not known (Aurora
   * Serverless, a new family): {@code db.t*} by size, otherwise GiB per vCPU of the family ({@code
   * m} 4, {@code r}/{@code z} 8, {@code x} 16, {@code c} 2) times the vCPUs of the size.
   */
  public static @Nullable Double classMemoryBytes(@Nullable String instanceClass) {
    if (instanceClass == null) {
      return null;
    }
    String c = instanceClass.toLowerCase(Locale.ROOT);
    if (!c.startsWith("db.")) {
      return null;
    }
    int dot = c.indexOf('.', 3);
    if (dot < 0) {
      return null;
    }
    String family = c.substring(3, dot);
    String size = c.substring(dot + 1);
    if (family.isEmpty()) {
      return null;
    }
    char kind = family.charAt(0);
    if (kind == 't') {
      Integer gib =
          switch (size) {
            case "micro" -> 1;
            case "small" -> 2;
            case "medium" -> 4;
            case "large" -> 8;
            case "xlarge" -> 16;
            case "2xlarge" -> 32;
            default -> null;
          };
      return gib == null ? null : gib * GIB;
    }
    Integer vcpu = vcpus(size);
    if (vcpu == null) {
      return null;
    }
    int perVcpu;
    if (family.startsWith("x")) {
      perVcpu = 16;
    } else if (kind == 'r' || kind == 'z') {
      perVcpu = 8;
    } else if (kind == 'm') {
      perVcpu = 4;
    } else if (kind == 'c') {
      perVcpu = 2;
    } else {
      return null;
    }
    return (double) vcpu * perVcpu * GIB;
  }

  private static @Nullable Integer vcpus(String size) {
    if (size.equals("large")) {
      return 2;
    }
    if (size.equals("xlarge")) {
      return 4;
    }
    if (size.endsWith("xlarge")) {
      String n = size.substring(0, size.length() - "xlarge".length());
      if (n.chars().allMatch(Character::isDigit) && !n.isEmpty() && n.length() <= 3) {
        return Integer.parseInt(n) * 4;
      }
    }
    return null;
  }
}
