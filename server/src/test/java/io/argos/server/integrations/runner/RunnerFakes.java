/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.runner;

import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityUpsert;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.jdbc.FailureClassifier;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.RowReader;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import java.lang.reflect.Proxy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/** Fakes of the runner's collaborators (unit tests of the portable core). */
final class RunnerFakes {
  private RunnerFakes() {}

  static IntegrationTarget target(String name, String host, Placement placement, Instant at) {
    return new IntegrationTarget(
        UUID.randomUUID(),
        name,
        new TargetSpec(
            Vendor.POSTGRESQL, host, 5432, null, null, "mon", TlsMode.VERIFY_FULL, null, null),
        placement,
        "v1:envelope",
        Map.of(),
        true,
        null,
        null,
        at,
        "admin",
        at,
        "admin");
  }

  /** Targets in memory. */
  static final class Source implements TargetSource {
    final List<IntegrationTarget> targets = new CopyOnWriteArrayList<>();
    final Set<UUID> noPassword = ConcurrentHashMap.newKeySet();
    final Map<UUID, String> versions = new ConcurrentHashMap<>();

    @Override
    public List<IntegrationTarget> targets() {
      return List.copyOf(targets);
    }

    @Override
    public String password(IntegrationTarget target) throws CredentialUnavailableException {
      if (noPassword.contains(target.id())) {
        throw new CredentialUnavailableException("no_master_key");
      }
      return "pw-" + target.name();
    }

    @Override
    public void serverVersionSeen(UUID targetId, String version, String versionText) {
      versions.put(targetId, version + "|" + versionText);
    }

    void replace(IntegrationTarget t) {
      targets.removeIf(x -> x.id().equals(t.id()));
      targets.add(t);
    }
  }

  /** A session answering the version query with fixed values. */
  static final class FakeSession implements Connector.Session {
    final String version;
    final String driverId;
    final @Nullable String driverVersion;
    volatile boolean valid = true;
    volatile boolean closed;
    volatile @Nullable SQLException queryFailure;
    final List<String> refused;
    final List<String> unsupported;

    FakeSession(
        String version,
        String driverId,
        @Nullable String driverVersion,
        List<String> refused,
        List<String> unsupported) {
      this.version = version;
      this.driverId = driverId;
      this.driverVersion = driverVersion;
      this.refused = refused;
      this.unsupported = unsupported;
    }

    @Override
    public Vendor vendor() {
      return Vendor.POSTGRESQL;
    }

    @Override
    public <T> List<T> query(FixedSql sql, int maxRows, RowReader<T> reader, Object... parameters)
        throws SQLException {
      SQLException f = queryFailure;
      if (f != null) {
        throw f;
      }
      ResultSet rs =
          (ResultSet)
              Proxy.newProxyInstance(
                  RunnerFakes.class.getClassLoader(),
                  new Class<?>[] {ResultSet.class},
                  (proxy, method, args) -> {
                    if (method.getName().equals("getString")) {
                      int column = (Integer) args[0];
                      return column == 1 ? version : "PostgreSQL " + version + " on x86_64";
                    }
                    throw new UnsupportedOperationException(method.getName());
                  });
      return List.of(reader.read(rs));
    }

    @Override
    public String productVersion() {
      return "16.4";
    }

    @Override
    public String driverId() {
      return driverId;
    }

    @Override
    public @Nullable String driverVersion() {
      return driverVersion;
    }

    @Override
    public List<String> refusedSettings() {
      return refused;
    }

    @Override
    public List<String> unsupportedSettings() {
      return unsupported;
    }

    @Override
    public void deadline(@Nullable Instant deadline) {}

    @Override
    public boolean isValid() {
      return valid && !closed;
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /** A connector whose answer per host is a function; counts opens and concurrency. */
  static final class FakeConnector implements Connector {
    final Map<String, Function<TargetSpec, Object>> byHost = new ConcurrentHashMap<>();
    final AtomicInteger opens = new AtomicInteger();
    final List<FakeSession> sessions = new CopyOnWriteArrayList<>();
    volatile boolean current = true;
    final List<String> passwords = new CopyOnWriteArrayList<>();

    @Override
    public Connector.Session open(
        @Nullable UUID targetId, TargetSpec spec, String password, @Nullable String serverVersion)
        throws OpenFailure {
      opens.incrementAndGet();
      passwords.add(password);
      Object r =
          byHost
              .getOrDefault(
                  spec.host(),
                  s -> new FakeSession("160004", "shipped", "42.7.14", List.of(), List.of()))
              .apply(spec);
      if (r instanceof FailureClassifier.Failure f) {
        throw new OpenFailure(f, "shipped");
      }
      FakeSession s = (FakeSession) r;
      sessions.add(s);
      return s;
    }

    @Override
    public boolean current(
        Connector.Session session, TargetSpec spec, @Nullable String serverVersion) {
      return current;
    }
  }

  /** Records upserts and relations. */
  static final class Registry implements EntityRegistry {
    final List<EntityUpsert> upserts = new CopyOnWriteArrayList<>();
    final List<Relation> relations = new CopyOnWriteArrayList<>();

    @Override
    public long upsert(EntityUpsert upsert) {
      upserts.add(upsert);
      return upsert.id();
    }

    @Override
    public void relate(long fromId, RelationKind relation, long toId, String source) {
      relations.add(new Relation(fromId, relation, toId, source));
    }

    @Override
    public Optional<EntityView> find(long entityId) {
      return Optional.empty();
    }

    @Override
    public Map<Long, EntityView> findAll(Collection<Long> entityIds) {
      return Map.of();
    }

    @Override
    public Set<Long> matching(EntityKind kind, Map<String, List<String>> tagFilters) {
      return Set.of();
    }

    @Override
    public List<Relation> relations(long entityId) {
      return List.copyOf(relations);
    }
  }

  /** Records aliases. */
  static final class Aliases implements EntityAliases {
    final Map<String, Long> aliases = new ConcurrentHashMap<>();

    @Override
    public void addAlias(EntityKind kind, String aliasIdentityKey, long entityId, String source) {
      aliases.put(aliasIdentityKey, entityId);
    }

    @Override
    public void removeAlias(EntityKind kind, String aliasIdentityKey, String source) {
      aliases.remove(aliasIdentityKey);
    }

    @Override
    public long resolve(EntityKind kind, String identityKey) {
      Long id = aliases.get(identityKey);
      return id == null ? 0 : id;
    }

    @Override
    public List<String> aliases(long entityId) {
      List<String> out = new ArrayList<>();
      aliases.forEach(
          (k, v) -> {
            if (v == entityId) {
              out.add(k);
            }
          });
      return out;
    }
  }

  /** Collects points. */
  static final class Sink implements MetricSink {
    final List<MetricPoint> points = new CopyOnWriteArrayList<>();

    @Override
    public WriteResult write(List<MetricPoint> batch) {
      points.addAll(batch);
      return new WriteResult(batch.size(), 0, 0);
    }
  }
}
