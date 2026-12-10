/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.runner.DeviceState;
import io.argos.server.ndm.runner.SnmpRunner;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The network section of an all-applications report (docs/26 section 3.1.7, ADR-0011 C-325): device
 * and critical link availability, the devices with the lowest availability and the most down
 * events, and the most utilised interfaces of the period. Every device counts: an all-applications
 * report is for users that see every application, and those see every device (PD-5). Read from the
 * metric rollups ({@code sql/ndm/top.*}) and {@code ndm_event}; a part that cannot be read is left
 * empty.
 */
@Component
public class NetworkReportSection {

  /** Rows of each list of the section. */
  static final int ROWS = ReportBody.TOP;

  /** Devices or interfaces read per figure at most. */
  static final int MAX_ENTITIES = 10_000;

  private static final Logger LOG = LoggerFactory.getLogger(NetworkReportSection.class);

  private final NdmDeviceRepository devices;
  private final SnmpRunner runner;
  private final ObjectProvider<TimeQueries> time;

  public NetworkReportSection(
      NdmDeviceRepository devices, SnmpRunner runner, ObjectProvider<TimeQueries> time) {
    this.devices = devices;
    this.runner = runner;
    this.time = time;
  }

  /** The section of a period, or null without network devices or ClickHouse. */
  public ReportBody.@Nullable Network build(ReportPeriods.Period period) {
    List<NdmDevice> all = devices.list();
    TimeQueries t = time.getIfAvailable();
    if (all.isEmpty() || t == null) {
      return null;
    }
    Map<Long, NdmDevice> byEntity = new HashMap<>();
    Map<Long, String[]> links = new HashMap<>();
    List<Long> criticalLinks = new ArrayList<>();
    List<Long> monitored = new ArrayList<>();
    for (NdmDevice d : all) {
      byEntity.put(d.entityId(), d);
      DeviceState mem = runner.memory(d.id());
      if (mem == null) {
        continue;
      }
      for (DeviceState.Interface i : mem.interfaces()) {
        Long e = i.record.entityId();
        if (e == null || !i.record.monitored()) {
          continue;
        }
        links.put(e, new String[] {d.displayName(), i.record.displayName()});
        if (monitored.size() < MAX_ENTITIES) {
          monitored.add(e);
        }
        if (i.record.critical() && criticalLinks.size() < MAX_ENTITIES) {
          criticalLinks.add(e);
        }
      }
    }
    List<Long> deviceIds = new ArrayList<>(byEntity.keySet());
    try {
      SourcePlan plan =
          t.sources()
              .plan(
                  period.from(),
                  period.to(),
                  null,
                  Duration.ofDays(31),
                  t.sources().metrics(),
                  null);
      Map<Long, Long> downs = new HashMap<>();
      long downTotal = 0;
      QueryParams dp =
          QueryParams.create()
              .dateTime64("from", period.from())
              .dateTime64("to", period.to())
              .uint64Array("devices", deviceIds)
              .uint32("limit", MAX_ENTITIES);
      for (QueryRow r : t.run("ndm/down_counts", dp)) {
        downs.put(r.getLong("d"), r.getLong("n"));
        downTotal += r.getLong("n");
      }
      List<ReportBody.NetworkDevice> lowest = new ArrayList<>();
      double sum = 0;
      int n = 0;
      for (QueryRow r : top(t, plan, deviceIds, "snmp_device_down", "avg", MAX_ENTITIES)) {
        Double avg = r.getDoubleOrNull("avg_v");
        if (avg == null) {
          continue;
        }
        double availability = Math.max(0, Math.min(1, 1 - avg));
        sum += availability;
        n++;
        NdmDevice d = byEntity.get(r.getLong("e"));
        if (d != null && lowest.size() < ROWS) {
          lowest.add(
              new ReportBody.NetworkDevice(
                  EntityIds.format(d.entityId()),
                  d.displayName(),
                  round(availability),
                  downs.getOrDefault(d.entityId(), 0L)));
        }
      }
      Double linkAvailability = null;
      if (!criticalLinks.isEmpty()) {
        double ls = 0;
        int ln = 0;
        for (QueryRow r : top(t, plan, criticalLinks, "snmp_if_link_down", "avg", MAX_ENTITIES)) {
          Double avg = r.getDoubleOrNull("avg_v");
          if (avg != null) {
            ls += Math.max(0, Math.min(1, 1 - avg));
            ln++;
          }
        }
        linkAvailability = ln == 0 ? null : round(ls / ln);
      }
      List<ReportBody.NetworkLink> utilization = new ArrayList<>();
      if (!monitored.isEmpty()) {
        for (QueryRow r : top(t, plan, monitored, "snmp_if_utilization_percent", "max", ROWS)) {
          long e = r.getLong("e");
          String[] names = links.get(e);
          if (names == null) {
            continue;
          }
          utilization.add(
              new ReportBody.NetworkLink(
                  EntityIds.format(e),
                  names[0],
                  names[1],
                  round2(r.getDoubleOrNull("max_v")),
                  round2(r.getDoubleOrNull("avg_v"))));
        }
      }
      List<ReportBody.NetworkDevice> most = new ArrayList<>();
      downs.entrySet().stream()
          .sorted(
              Map.Entry.<Long, Long>comparingByValue()
                  .reversed()
                  .thenComparing(Map.Entry.comparingByKey()))
          .limit(ROWS)
          .forEach(
              e -> {
                NdmDevice d = byEntity.get(e.getKey());
                if (d != null) {
                  most.add(
                      new ReportBody.NetworkDevice(
                          EntityIds.format(d.entityId()), d.displayName(), null, e.getValue()));
                }
              });
      return new ReportBody.Network(
          all.size(),
          n == 0 ? null : round(sum / n),
          criticalLinks.size(),
          linkAvailability,
          downTotal,
          lowest,
          utilization,
          most);
    } catch (RuntimeException e) {
      LOG.warn(
          "The network section of a report could not be read, it is left out: {}",
          e.getClass().getSimpleName());
      return null;
    }
  }

  private static Iterable<QueryRow> top(
      TimeQueries t, SourcePlan plan, List<Long> entities, String metric, String order, int limit) {
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", entities)
            .string("name", metric)
            .string("order", order)
            .uint32("limit", limit);
    return t.run("ndm/top.outer", "ndm/top", plan, p);
  }

  private static double round(double v) {
    return Math.round(v * 1_000_000d) / 1_000_000d;
  }

  private static @Nullable Double round2(@Nullable Double v) {
    return v == null ? null : Math.round(v * 100d) / 100d;
  }
}
