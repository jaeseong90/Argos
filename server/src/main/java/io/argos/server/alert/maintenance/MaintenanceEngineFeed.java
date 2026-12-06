/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.maintenance;

import io.argos.server.storage.postgres.alert.maintenance.MaintenanceRepository;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The maintenance windows as the alert engine reads them (ADR-0010 C-285 (2)): every window at
 * every evaluation, the {@code maintenance} start and end events of each occurrence (once, recorded
 * in {@code start_event_for} and {@code end_event_for}) and the clean-up of finished windows at
 * most once an hour.
 */
public class MaintenanceEngineFeed implements MaintenanceFeed {

  private static final Logger LOG = LoggerFactory.getLogger(MaintenanceEngineFeed.class);

  /** The clean-up runs at most this often. */
  static final long HOUSEKEEPING_MS = 3_600_000L;

  private final MaintenanceRepository store;
  private final MaintenanceService service;
  private long lastHousekeepingMs = Long.MIN_VALUE / 2;

  public MaintenanceEngineFeed(MaintenanceRepository store, MaintenanceService service) {
    this.store = store;
    this.service = service;
  }

  @Override
  public List<MaintenanceWindow> windows() {
    return store.all().stream().map(MaintenanceService::window).toList();
  }

  @Override
  public void started(MaintenanceWindow window, Instant occurrenceStart) {
    store.insertEvents(service.events(window, "start", occurrenceStart));
    store.markStartEvents(window.id(), occurrenceStart);
  }

  @Override
  public void ended(MaintenanceWindow window, Instant occurrenceStart, Instant endedAt) {
    store.insertEvents(service.events(window, "end", endedAt));
    store.markEndEvents(window.id(), occurrenceStart);
  }

  @Override
  public void housekeeping() {
    long now = service.now().toEpochMilli();
    if (now - lastHousekeepingMs < HOUSEKEEPING_MS) {
      return;
    }
    lastHousekeepingMs = now;
    int n = service.housekeeping();
    if (n > 0) {
      LOG.info("Deleted {} maintenance windows that finished more than 30 days ago", n);
    }
  }
}
