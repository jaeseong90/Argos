/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.network;

import io.argos.server.alert.AlertStatusService;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.entity.api.EntityView;
import io.argos.server.integrations.spi.snmp.NdmTags;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.metrics.InterfaceStatus;
import io.argos.server.ndm.runner.DeviceState;
import io.argos.server.ndm.runner.SnmpRunner;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * What the facility views and the status grid show of network devices (docs/25 sections 3.2 and
 * 4.1): the same state, interface counts, CPU and memory as {@code /network/devices}, and the
 * active alerts naming the device. No visibility check: callers pass the entity ids the user may
 * see.
 */
@Service
public class NetworkStatusSource {

  private static final Logger LOG = LoggerFactory.getLogger(NetworkStatusSource.class);

  private final NdmDeviceRepository devices;
  private final SnmpRunner runner;
  private final NetworkQueries queries;
  private final ObjectProvider<AlertStatusService> alerts;

  public NetworkStatusSource(
      NdmDeviceRepository devices,
      SnmpRunner runner,
      NetworkQueries queries,
      ObjectProvider<AlertStatusService> alerts) {
    this.devices = devices;
    this.runner = runner;
    this.queries = queries;
    this.alerts = alerts;
  }

  /**
   * One network device.
   *
   * @param entityId its NETWORK_DEVICE entity
   * @param name the display name
   * @param namespace the namespace
   * @param address the management address
   * @param deviceType the profile's device type, or null
   * @param state unknown, up, unresponsive, down or disabled
   * @param cpuPercent the last CPU percent, or null
   * @param memoryPercent the last memory percent, or null
   * @param interfacesUp interfaces up
   * @param interfacesTotal interfaces
   * @param openAlerts active alerts naming the device
   * @param teams team names
   * @param tags the entity's tags with the device's own tags
   */
  public record Device(
      long entityId,
      String name,
      String namespace,
      String address,
      @Nullable String deviceType,
      String state,
      @Nullable Double cpuPercent,
      @Nullable Double memoryPercent,
      int interfacesUp,
      int interfacesTotal,
      int openAlerts,
      List<String> teams,
      Map<String, String> tags) {}

  /** The devices of the given entities (absent: not a device). */
  public Map<Long, Device> devices(Collection<Long> entityIds) {
    Map<Long, Device> out = new HashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    Set<Long> wanted = Set.copyOf(entityIds);
    List<NdmDevice> found =
        devices.list().stream().filter(d -> wanted.contains(d.entityId())).toList();
    if (found.isEmpty()) {
      return out;
    }
    Map<Long, EntityView> views = queries.views(found.stream().map(NdmDevice::entityId).toList());
    Map<UUID, String> profileNames = runner.profiles();
    Map<String, Integer> alertsByKey = openAlerts();
    for (NdmDevice d : found) {
      EntityView v = views.get(d.entityId());
      DeviceState mem = runner.memory(d.id());
      int up = 0;
      int total = 0;
      if (mem != null) {
        for (DeviceState.Interface i : mem.interfaces()) {
          total++;
          String s = i.status == null ? i.record.status() : i.status;
          if (InterfaceStatus.UP.key().equals(s)) {
            up++;
          }
        }
      }
      Map<String, String> tags = new HashMap<>();
      if (v != null && v.tags() != null) {
        tags.putAll(v.tags());
      }
      tags.putAll(d.tags());
      int alerts = alertsByKey.getOrDefault(key(d.namespace(), d.displayName()), 0);
      if (d.namespace() != null && !d.namespace().isEmpty()) {
        alerts += alertsByKey.getOrDefault(key(null, d.displayName()), 0);
      }
      out.put(
          d.entityId(),
          new Device(
              d.entityId(),
              d.displayName(),
              d.namespace(),
              AddressRules.text(d.address()),
              queries.deviceType(profileNames.getOrDefault(d.id(), d.profileName())),
              queries.state(d),
              mem == null ? null : NetworkQueries.finite(mem.cpuPercent),
              mem == null ? null : NetworkQueries.finite(mem.memoryPercent),
              up,
              total,
              alerts,
              NetworkQueries.teams(v),
              tags));
    }
    return out;
  }

  /** Active alerts by device namespace and name (a missing namespace label: empty). */
  private Map<String, Integer> openAlerts() {
    AlertStatusService a = alerts.getIfAvailable();
    Map<String, Integer> out = new HashMap<>();
    if (a == null) {
      return out;
    }
    try {
      for (ActiveAlert alert : a.active()) {
        Map<String, String> g = alert.group();
        String device = g == null ? null : g.get(NdmTags.DEVICE);
        if (device != null) {
          out.merge(key(g.get(NdmTags.DEVICE_NAMESPACE), device), 1, Integer::sum);
        }
      }
    } catch (RuntimeException e) {
      LOG.warn("Reading the active alerts of the devices failed: {}", e.getClass().getSimpleName());
    }
    return out;
  }

  private static String key(@Nullable String namespace, String device) {
    return (namespace == null ? "" : namespace) + "\u0000" + device;
  }
}
