/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.config.ArgosProperties;
import io.argos.server.ndm.NdmEntities;
import io.argos.server.ndm.device.AddressRules;
import io.argos.server.ndm.device.NdmDevice;
import io.argos.server.ops.migration.PostgresMigrationPhase;
import io.argos.server.storage.postgres.ndm.NdmDeviceRepository;
import io.argos.server.storage.postgres.ndm.NdmDiscoveryRepository;
import io.argos.server.testing.ServerTestEnvironment;
import io.argos.server.testing.ServerTestEnvironment.PgAccount;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * T-SV-334b: the discovery lifecycle (docs/24 section 7) on real PostgreSQL (V034 and later,
 * migrated by the server's own Flyway step) as the runtime account {@code argos_app}: devices found
 * by discovery that stay down or unresponsive for 7 days become inactive (polling off), inactive
 * devices are deleted after 90 days, pinned and manually added devices never; a device that answers
 * a discovery run again is polled again.
 */
@Tag("integration")
@Tag("req:C-307")
class DiscoveryLifecycleIT {

  private static ServerTestEnvironment env;
  private static NdmDeviceRepository devices;
  private static NdmDiscoveryRepository discovery;

  @BeforeAll
  static void start() throws Exception {
    env = ServerTestEnvironment.start();
    ArgosProperties argos =
        new Binder(new MapConfigurationPropertySource(env.springProperties()))
            .bindOrCreate("argos", ArgosProperties.class);
    new PostgresMigrationPhase(argos).run();
    DataSource app = new AppDataSource(env);
    devices = new NdmDeviceRepository(app);
    discovery = new NdmDiscoveryRepository(app);
  }

  @AfterAll
  static void stop() {
    if (env != null) {
      env.close();
    }
  }

  @Test
  @DisplayName(
      "T-SV-334b discovered devices down or unresponsive for more than 7 days become inactive"
          + " (polling off), inactive ones are deleted after 90 days, pinned and manually added"
          + " devices are never touched, the pass is idempotent; a device that answers a later run"
          + " is polled again and not made inactive at once, an operator-disabled one stays off")
  void lifecycle() {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    UUID down8 = insert("192.0.2.11", "discovery", false);
    state(down8, "down", now.minus(days(8)));
    UUID unresponsive8 = insert("192.0.2.12", "discovery", false);
    state(unresponsive8, "unresponsive", now.minus(days(8)));
    UUID down6 = insert("192.0.2.13", "discovery", false);
    state(down6, "down", now.minus(days(6)));
    UUID pinnedDown = insert("192.0.2.14", "discovery", true);
    state(pinnedDown, "down", now.minus(days(30)));
    UUID manualDown = insert("192.0.2.15", "manual", false);
    state(manualDown, "down", now.minus(days(30)));
    UUID up = insert("192.0.2.16", "discovery", false);
    state(up, "up", now.minus(days(30)));
    UUID inactive91 = insert("192.0.2.17", "discovery", false);
    inactive(inactive91, now.minus(days(91)));
    UUID inactive89 = insert("192.0.2.18", "discovery", false);
    inactive(inactive89, now.minus(days(89)));
    UUID pinnedInactive = insert("192.0.2.19", "discovery", true);
    inactive(pinnedInactive, now.minus(days(91)));
    UUID manualInactive = insert("192.0.2.20", "manual", false);
    inactive(manualInactive, now.minus(days(91)));
    UUID operatorOff = insert("192.0.2.21", "discovery", false);
    update(
        "UPDATE argos.ndm_devices SET enabled = FALSE, missing_count = 2 WHERE id = ?",
        operatorOff);

    assertThat(discovery.lifecycle(now)).as("deleted").isEqualTo(1);
    assertThat(devices.find(inactive91)).isEmpty();
    for (UUID kept : new UUID[] {inactive89, pinnedInactive, manualInactive}) {
      assertThat(devices.find(kept)).as("kept %s", kept).isPresent();
    }
    for (UUID off : new UUID[] {down8, unresponsive8}) {
      NdmDevice d = devices.find(off).orElseThrow();
      assertThat(d.enabled()).as("polling off").isFalse();
      assertThat(d.inactiveSince()).isEqualTo(now);
    }
    for (UUID on : new UUID[] {down6, pinnedDown, manualDown, up}) {
      NdmDevice d = devices.find(on).orElseThrow();
      assertThat(d.enabled()).as("still polled %s", d.address()).isTrue();
      assertThat(d.inactiveSince()).isNull();
    }
    assertThat(discovery.lifecycle(now)).as("idempotent").isZero();
    assertThat(devices.find(down8).orElseThrow().inactiveSince()).isEqualTo(now);

    // A later run finds the inactive device again: polled again, its stale state counts anew.
    Instant later = now.plus(Duration.ofHours(1));
    discovery.missing(down8, true, later);
    discovery.missing(operatorOff, true, later);
    for (int i = 0; i < 3; i++) {
      discovery.missing(down6, false, later);
    }
    NdmDevice back = devices.find(down8).orElseThrow();
    assertThat(back.enabled()).isTrue();
    assertThat(back.inactiveSince()).isNull();
    assertThat(back.missingCount()).isZero();
    assertThat(back.stateSince()).isEqualTo(later);
    NdmDevice off = devices.find(operatorOff).orElseThrow();
    assertThat(off.enabled()).as("an operator's choice").isFalse();
    assertThat(off.missingCount()).isZero();
    assertThat(devices.find(down6).orElseThrow().missingCount()).isEqualTo(3);
    assertThat(discovery.lifecycle(later)).isZero();
    assertThat(devices.find(down8).orElseThrow().enabled()).as("not inactive at once").isTrue();

    // 91 days on: the devices inactive since today are deleted, the others become inactive.
    Instant end = later.plus(days(91));
    assertThat(discovery.lifecycle(end)).as("deleted").isEqualTo(2);
    assertThat(devices.find(unresponsive8)).isEmpty();
    assertThat(devices.find(inactive89)).isEmpty();
    for (UUID kept : new UUID[] {pinnedInactive, manualInactive, pinnedDown, manualDown, up}) {
      assertThat(devices.find(kept)).as("kept %s", kept).isPresent();
    }
    assertThat(devices.find(down8).orElseThrow().inactiveSince()).isEqualTo(end);
    assertThat(devices.find(down6).orElseThrow().inactiveSince()).isEqualTo(end);
    assertThat(devices.find(up).orElseThrow().enabled()).isTrue();
  }

  private static Duration days(int n) {
    return Duration.ofDays(n);
  }

  private static UUID insert(String address, String source, boolean pinned) {
    InetAddress a = AddressRules.parse(address);
    String identity = AddressRules.identity("default", a, 161);
    UUID id = UUID.randomUUID();
    Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    devices.insert(
        new NdmDevice(
            id,
            NdmEntities.deviceId(identity),
            identity,
            "default",
            a,
            161,
            address,
            null,
            null,
            null,
            Map.of(),
            NdmDevice.PingSettings.DEFAULT,
            NdmDevice.InterfaceRules.DEFAULT,
            Map.of(),
            true,
            source,
            pinned,
            null,
            NdmDevice.Inventory.EMPTY,
            null,
            -1,
            null,
            0,
            0,
            "unknown",
            null,
            null,
            null,
            0,
            null,
            t,
            t),
        null);
    return id;
  }

  private static void state(UUID id, String state, Instant since) {
    update(
        "UPDATE argos.ndm_devices SET state = ?, state_since = ? WHERE id = ?",
        state,
        Timestamp.from(since),
        id);
  }

  private static void inactive(UUID id, Instant since) {
    update(
        "UPDATE argos.ndm_devices SET enabled = FALSE, state = 'down', state_since = ?,"
            + " inactive_since = ? WHERE id = ?",
        Timestamp.from(since.minus(Duration.ofDays(7))),
        Timestamp.from(since),
        id);
  }

  /** One statement as {@code argos_app}. */
  private static void update(String sql, Object... args) {
    try (Connection c = env.connect(PgAccount.APP);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The runtime account {@code argos_app} as a {@link DataSource} without a pool (the server uses
   * HikariCP; the test opens one connection per call).
   */
  private static final class AppDataSource implements DataSource {
    private final ServerTestEnvironment env;

    AppDataSource(ServerTestEnvironment env) {
      this.env = env;
    }

    @Override
    public Connection getConnection() throws SQLException {
      return env.connect(PgAccount.APP);
    }

    @Override
    public Connection getConnection(String username, String password) {
      throw new UnsupportedOperationException();
    }

    @Override
    public PrintWriter getLogWriter() {
      return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {}

    @Override
    public void setLoginTimeout(int seconds) {}

    @Override
    public int getLoginTimeout() {
      return 0;
    }

    @Override
    public Logger getParentLogger() {
      return Logger.getLogger("io.argos.server.ndm");
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
      throw new SQLException("not a wrapper");
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
      return false;
    }
  }
}
