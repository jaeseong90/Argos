/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.alert.rule;

import io.argos.server.storage.postgres.alert.maintenance.MaintenanceRepository;
import io.argos.server.storage.postgres.alert.maintenance.MaintenanceRepository.WindowRow;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/**
 * The one-off mutes of {@code /alerts/mutes} (14 §4.13) on top of the maintenance windows of origin
 * {@code mute} (PostgreSQL V025, ADR-0010 C-285 (2): the {@code mutes} table of V007 was migrated
 * into {@code maintenance_windows} and dropped). A mute is a one-off window; its target is the
 * window's single application, environment, instance and rule (null: any).
 */
@Repository
public class MuteRepository {

  /** Mutes a list returns at most. */
  public static final int MAX_LIST = 1_000;

  private final MaintenanceRepository windows;

  public MuteRepository(MaintenanceRepository windows) {
    this.windows = windows;
  }

  /** Deletes a mute; false when it does not exist (or is not a mute). */
  public boolean delete(UUID id) {
    return windows.find(id).filter(w -> "mute".equals(w.origin())).isPresent()
        && windows.delete(id);
  }

  /** The mutes that end after {@code now}, by start, at most {@link #MAX_LIST}. */
  public List<MuteRow> current(Instant now) {
    return windows.byOrigin("mute").stream()
        .filter(w -> "once".equals(w.scheduleKind()) && w.endsAt().isAfter(now))
        .limit(MAX_LIST)
        .map(MuteRepository::of)
        .toList();
  }

  /** The mute {@code id}. */
  public List<MuteRow> find(UUID id) {
    return windows.find(id).filter(w -> "mute".equals(w.origin())).map(MuteRepository::of).stream()
        .toList();
  }

  /** The mute of a window row of origin {@code mute}. */
  public static MuteRow of(WindowRow w) {
    return new MuteRow(
        w.id(),
        single(w.appIds()),
        single(w.envs()),
        single(w.instanceIds()),
        single(w.ruleIds()),
        w.startsAt(),
        w.endsAt(),
        w.reason(),
        w.createdBy(),
        w.createdAt());
  }

  private static <T> T single(List<T> values) {
    return values.size() == 1 ? values.get(0) : null;
  }

  /**
   * One mute; a null target column matches anything.
   *
   * @param id the mute id
   * @param appId the application, or null
   * @param env the environment, or null
   * @param instanceId the instance, or null
   * @param ruleId the rule, or null
   * @param startsAt start
   * @param endsAt end (exclusive)
   * @param reason operator text, or null
   * @param createdBy the user, or null
   * @param createdAt creation time (null before insert)
   */
  public record MuteRow(
      UUID id,
      Integer appId,
      String env,
      Integer instanceId,
      UUID ruleId,
      Instant startsAt,
      Instant endsAt,
      String reason,
      UUID createdBy,
      Instant createdAt) {}
}
