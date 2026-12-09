/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm;

import io.argos.server.alert.engine.AlertEngine;
import io.argos.server.audit.AuditService;
import io.argos.server.config.ArgosProperties;
import io.argos.server.config.TestingHooks;
import io.argos.server.entity.EntityAdministration;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.integrations.embedded.IntegrationsConfiguration;
import io.argos.server.integrations.spi.snmp.SnmpItem;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.ndm.credentials.CredentialService;
import io.argos.server.ndm.device.DeviceService;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ndm.device.NdmDirectory;
import io.argos.server.ndm.discovery.DiscoveryService;
import io.argos.server.ndm.items.HealthItem;
import io.argos.server.ndm.items.IfStateItem;
import io.argos.server.ndm.items.InterfacesItem;
import io.argos.server.ndm.items.InventoryItem;
import io.argos.server.ndm.items.PingItem;
import io.argos.server.ndm.items.ReachabilityItem;
import io.argos.server.ndm.items.TopologyItem;
import io.argos.server.ndm.poll.SnmpTransport;
import io.argos.server.ndm.profile.ProfileService;
import io.argos.server.ndm.runner.SnmpRunner;
import io.argos.server.ndm.snmp4j.Snmp4jTransport;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmDiscoveryRepository;
import io.argos.server.storage.postgres.ndm.NdmInventoryRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Network device monitoring (ADR-0011 C-307, docs/24): the SNMP engine, the profiles, the items,
 * the runner and the services. The runner starts after the database migrations with the
 * integrations runner ({@link IntegrationsConfiguration#PHASE}) and only when {@code
 * argos.ndm.enabled} (registration and the API work either way).
 */
@Configuration(proxyBeanMethods = false)
public class NdmConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(NdmConfiguration.class);

  @Bean(destroyMethod = "close")
  public SnmpTransport ndmTransport(ArgosProperties properties, Clock clock) {
    ArgosProperties.Ndm ndm = properties.ndm();
    return new Snmp4jTransport(
        new Snmp4jTransport.Settings(ndm.sockets(), ndm.receiveBufferBytes(), 20, clock));
  }

  @Bean
  public ProfileService ndmProfiles(ArgosProperties properties, AuditService audit) {
    ProfileService p = new ProfileService(Path.of(properties.ndm().profileDir()), audit);
    p.load();
    return p;
  }

  /** The ClickHouse writer of {@code ndm_event} (CH V010, docs/24 section 9.3). */
  @Bean(initMethod = "start", destroyMethod = "close")
  public NdmEventWriter ndmEventWriter(ArgosProperties properties, MeterRegistry meters) {
    return new NdmEventWriter(properties.clickhouse(), meters);
  }

  @Bean
  public NdmEventStore ndmEvents(NdmEventWriter writer) {
    return new NdmEventStore(writer);
  }

  @Bean
  public NdmEntities ndmEntities(ObjectProvider<EntityRegistry> registry) {
    return new NdmEntities(registry.getIfAvailable());
  }

  /** Whether the development-build loopback key is on (release builds ignore it). */
  static boolean allowLoopback(ObjectProvider<TestingHooks> hooks) {
    TestingHooks h = hooks.getIfAvailable();
    return h != null && h.active().map(ArgosProperties.Testing::ndmAllowLoopback).orElse(false);
  }

  @Bean(destroyMethod = "close")
  public SnmpRunner ndmRunner(
      ArgosProperties properties,
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      CredentialService credentials,
      SnmpTransport transport,
      ProfileService profiles,
      ObjectProvider<MetricSink> metrics,
      NdmEventStore events,
      NdmEntities entities,
      NdmDirectory directory,
      NdmPrivacy privacy,
      ObjectProvider<TestingHooks> hooks,
      ObjectProvider<MeterRegistry> meters,
      Clock clock) {
    LongAdder clamped = new LongAdder();
    LongAdder resets = new LongAdder();
    List<SnmpItem> items =
        List.of(
            new ReachabilityItem(),
            new PingItem(PingItem.TCP),
            new IfStateItem(inventory),
            new InterfacesItem(clamped, resets),
            new HealthItem(),
            new InventoryItem(
                devices,
                inventory,
                entities,
                privacy,
                profiles::catalog,
                profiles::vendors,
                () -> {
                  Set<UUID> ids = new HashSet<>();
                  directory.all().forEach(r -> ids.add(r.deviceId()));
                  return ids;
                }),
            new TopologyItem(inventory, directory, entities, privacy, () -> sysNames(devices)));
    boolean loopback = allowLoopback(hooks);
    if (loopback) {
      LOG.warn(
          "argos.testing.ndm-allow-loopback: network devices on loopback addresses are polled");
    }
    SnmpRunner runner =
        new SnmpRunner(
            devices,
            credentials,
            transport,
            items,
            profiles::catalog,
            metrics.getIfAvailable(),
            events,
            entities,
            directory,
            clock,
            properties.ndm().workers(),
            loopback,
            new SecureRandom());
    runner.listener(new NdmMetrics(meters.getIfAvailable(), runner, transport, clamped, resets));
    return runner;
  }

  private static Map<String, UUID> sysNames(NdmDeviceRepository devices) {
    Map<String, UUID> out = new HashMap<>();
    for (NdmDevice d : devices.list()) {
      String n = d.inventory().sysName();
      if (n != null && !n.isBlank()) {
        out.putIfAbsent(n.toLowerCase(Locale.ROOT), d.id());
      }
    }
    return out;
  }

  @Bean
  public DeviceService ndmDevices(
      ArgosProperties properties,
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      CredentialService credentials,
      ProfileService profiles,
      SnmpTransport transport,
      SnmpRunner runner,
      NdmEntities entities,
      NdmDirectory directory,
      EntityAdministration teams,
      AuditService audit,
      ObjectProvider<TestingHooks> hooks,
      Clock clock) {
    return new DeviceService(
        devices,
        inventory,
        credentials,
        profiles,
        transport,
        runner,
        entities,
        directory,
        teams,
        audit,
        clock,
        allowLoopback(hooks),
        properties.ndm().maxDevices());
  }

  @Bean(destroyMethod = "close")
  public DiscoveryService ndmDiscovery(
      NdmDiscoveryRepository repository,
      NdmDeviceRepository devices,
      CredentialService credentials,
      DeviceService deviceService,
      NdmDirectory directory,
      SnmpTransport transport,
      NdmEventStore events,
      AuditService audit,
      SnmpRunner runner,
      ObjectProvider<TestingHooks> hooks,
      Clock clock) {
    return new DiscoveryService(
        repository,
        devices,
        credentials,
        deviceService,
        directory,
        transport,
        events,
        audit,
        clock,
        runner.listener() instanceof NdmMetrics m ? m : null,
        allowLoopback(hooks));
  }

  // The trap listener (docs/24 sections 6.5, 8.4, 8.6) injects SnmpPollTrigger and DeviceDirectory
  // by interface: ndmRunner (SnmpRunner) and the NdmDirectory component implement them. No alias
  // @Bean returning the same object: Spring types a singleton by its runtime class, so an alias is
  // a second SnmpRunner / NdmDirectory bean and every injection of those classes fails as
  // ambiguous (the server did not start, PM 2026-12-08).

  /**
   * The device dependencies of the topology inhibition (docs/24 section 10, PD-4), handed to the
   * alert engine.
   */
  @Bean
  public NdmTopology ndmTopology(
      NdmDeviceRepository devices,
      NdmInventoryRepository inventory,
      ObjectProvider<AlertEngine> engine) {
    NdmTopology topology = new NdmTopology(devices, inventory);
    engine.ifAvailable(e -> e.useDeviceRelation(topology));
    return topology;
  }

  @Bean
  public SmartLifecycle ndmRunnerLifecycle(
      SnmpRunner runner,
      DiscoveryService discovery,
      NdmTopology topology,
      ArgosProperties properties) {
    boolean enabled = properties.ndm().enabled();
    return new SmartLifecycle() {
      private volatile boolean started;
      private @Nullable ScheduledExecutorService discoveryTimer;

      @Override
      public void start() {
        started = true;
        try {
          runner.reload();
          discovery.recover();
        } catch (RuntimeException e) {
          LOG.warn("Reading the network devices failed: {}", e.getClass().getSimpleName());
        }
        topology.refreshQuietly();
        if (enabled) {
          runner.start();
          ScheduledExecutorService t =
              Executors.newSingleThreadScheduledExecutor(
                  r -> {
                    Thread th = new Thread(r, "argos-ndm-discovery-timer");
                    th.setDaemon(true);
                    return th;
                  });
          discoveryTimer = t;
          var unused = t.scheduleWithFixedDelay(discovery::tick, 1, 1, TimeUnit.MINUTES);
          var unusedTopology =
              t.scheduleWithFixedDelay(
                  topology::refreshQuietly,
                  NdmTopology.REFRESH_SECONDS,
                  NdmTopology.REFRESH_SECONDS,
                  TimeUnit.SECONDS);
        } else {
          LOG.info("Network device polling is turned off (argos.ndm.enabled=false)");
        }
      }

      @Override
      public void stop() {
        started = false;
        ScheduledExecutorService t = discoveryTimer;
        if (t != null) {
          t.shutdownNow();
        }
        runner.close();
      }

      @Override
      public boolean isRunning() {
        return started;
      }

      @Override
      public int getPhase() {
        return IntegrationsConfiguration.PHASE;
      }
    };
  }
}
