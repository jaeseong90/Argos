/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.entity.api.EntityKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * An {@link EntityStore} in memory for the unit tests: the context and the db_target rows are set
 * by the test, every write is recorded, and {@link #failWrites} makes {@link #apply} fail.
 */
final class FakeEntityStore implements EntityStore {

  volatile Context context = Context.EMPTY;
  volatile Catalog catalog =
      new Catalog(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  final List<DbTargetEntry> dbTargets = new ArrayList<>();
  final List<Writes> applied = new ArrayList<>();
  final List<String> calls = new ArrayList<>();
  final AtomicInteger failWrites = new AtomicInteger();
  boolean teamExists = true;

  @Override
  public Catalog loadCatalog() {
    return catalog;
  }

  @Override
  public Context loadContext() {
    return context;
  }

  @Override
  public List<DbTargetEntry> dbTargets(int max) {
    return List.copyOf(dbTargets.subList(0, Math.min(max, dbTargets.size())));
  }

  @Override
  public void apply(Writes writes) {
    if (failWrites.get() > 0) {
      failWrites.decrementAndGet();
      throw new IllegalStateException("PostgreSQL is down");
    }
    applied.add(writes);
  }

  @Override
  public void replaceAdminTags(long entityId, Map<String, String> tags, Instant now) {
    calls.add("tags " + entityId + " " + tags);
  }

  @Override
  public boolean replaceTeamEntities(
      UUID teamId,
      io.argos.server.entity.api.EntityKind kind,
      Set<Long> entityIds,
      @Nullable UUID actor) {
    calls.add(
        (kind == io.argos.server.entity.api.EntityKind.DATABASE ? "team " : "team " + kind + " ")
            + teamId
            + " "
            + entityIds);
    return teamExists;
  }

  @Override
  public Set<UUID> replaceEntityTeams(long entityId, Set<UUID> teamIds, @Nullable UUID actor) {
    Set<UUID> known = new java.util.HashSet<>();
    for (TeamInfo t : context.teams()) {
      known.add(t.id());
    }
    Set<UUID> missing = new java.util.TreeSet<>(teamIds);
    missing.removeAll(known);
    if (missing.isEmpty()) {
      calls.add("entity-teams " + entityId + " " + new java.util.TreeSet<>(teamIds));
    }
    return missing;
  }

  @Override
  public List<TeamInfo> teams(int max) {
    List<TeamInfo> out = new ArrayList<>(context.teams());
    return List.copyOf(out.subList(0, Math.min(max, out.size())));
  }

  @Override
  public void addAlias(
      EntityKind kind,
      String aliasKey,
      long entityId,
      String source,
      @Nullable Long merged,
      @Nullable UUID actor,
      Instant now) {
    calls.add(
        "alias+ "
            + kind.key()
            + " "
            + aliasKey
            + " -> "
            + entityId
            + " "
            + source
            + " merged "
            + merged);
  }

  @Override
  public boolean removeAlias(EntityKind kind, String aliasKey, String source) {
    calls.add("alias- " + kind.key() + " " + aliasKey + " " + source);
    return true;
  }
}
