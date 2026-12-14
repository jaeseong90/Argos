/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.kafka;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.Sensitive;
import io.argos.server.entity.EntityAdministration;
import io.argos.server.integrations.CaBundle;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.kafka.KafkaAdmin;
import io.argos.server.integrations.kafka.KafkaAdminFactory;
import io.argos.server.integrations.kafka.KafkaCluster;
import io.argos.server.integrations.kafka.KafkaFailure;
import io.argos.server.integrations.kafka.KafkaReasons;
import io.argos.server.integrations.kafka.KafkaRules;
import io.argos.server.integrations.kafka.KafkaRunner;
import io.argos.server.integrations.kafka.KafkaSettings;
import io.argos.server.integrations.kafka.KafkaSettings.SaslMechanism;
import io.argos.server.integrations.kafka.KafkaSettings.Security;
import io.argos.server.integrations.kafka.KafkaSnapshot;
import io.argos.server.integrations.kafka.KafkaTester;
import io.argos.server.integrations.runner.TargetHealth.ItemHealth;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.integrations.KafkaClusterRepository;
import io.argos.server.storage.postgres.integrations.KafkaClusterRepository.Row;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

/**
 * Registration, change, deletion and dry tests of Kafka clusters (docs/27 section 3.2.1, ADR-0011
 * C-335, SEC-141). The SASL password is write-only: stored as a master key envelope, never
 * returned, kept on update only for the same destination (bootstrap servers, mechanism, user, CA
 * bundle and no weaker TLS). Every change is audited ({@code KAFKA_CLUSTER_*}) without the
 * password.
 */
@Service
public class KafkaClusterService implements DisposableBean {

  /** Longest connection test. */
  public static final int TEST_TIMEOUT_SECONDS = 60;

  /** Concurrent connection tests at most. */
  public static final int MAX_CONCURRENT_TESTS = 2;

  private final KafkaClusterRepository repository;
  private final KafkaVault vault;
  private final KafkaRunner runner;
  private final KafkaAdminFactory factory;
  private final PostgresKafkaSource source;
  private final EntityAdministration entities;
  private final AuditService audit;
  private final Clock clock;
  private final ThreadPoolExecutor tests;

  public KafkaClusterService(
      KafkaClusterRepository repository,
      KafkaVault vault,
      KafkaRunner runner,
      KafkaAdminFactory factory,
      PostgresKafkaSource source,
      EntityAdministration entities,
      AuditService audit,
      Clock clock) {
    this.repository = repository;
    this.vault = vault;
    this.runner = runner;
    this.factory = factory;
    this.source = source;
    this.entities = entities;
    this.audit = audit;
    this.clock = clock;
    AtomicInteger n = new AtomicInteger();
    this.tests =
        new ThreadPoolExecutor(
            MAX_CONCURRENT_TESTS,
            MAX_CONCURRENT_TESTS,
            60,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            r -> {
              Thread t = new Thread(r, "argos-kafka-test-" + n.incrementAndGet());
              t.setDaemon(true);
              return t;
            });
  }

  /**
   * The fields of a cluster as the API gives them.
   *
   * @param password write-only; on update null or empty keeps the stored one (same destination)
   * @param caBundle PEM; on update null keeps the stored one and an empty text removes it
   * @param teamIds the teams; on update null keeps the stored ones
   */
  public record Command(
      @Nullable String name,
      @Nullable String env,
      @Nullable List<String> bootstrapServers,
      @Nullable String securityProtocol,
      @Nullable String saslMechanism,
      @Nullable String username,
      @Sensitive @Nullable String password,
      @Nullable String caBundle,
      @Nullable Boolean verifyHostname,
      @Nullable String mskClusterArn,
      @Nullable String awsRoleArn,
      @Nullable Integer intervalSeconds,
      @Nullable String groupInclude,
      @Nullable String groupExclude,
      @Nullable String topicInclude,
      @Nullable String topicExclude,
      @Nullable List<KafkaRules.WatchedInput> watchedTopics,
      @Nullable Integer stallWindowSeconds,
      @Nullable Integer expectedBrokers,
      @Nullable Boolean enabled,
      @Nullable Set<UUID> teamIds) {

    /** Never the password. */
    @Override
    public String toString() {
      return "Command[" + name + ", " + bootstrapServers + "]";
    }
  }

  /**
   * A cluster with its collection state.
   *
   * @param row the stored cluster
   * @param health the last poll's outcome, or null before the first or when disabled
   * @param snapshot the last successful poll, or null
   */
  public record View(Row row, @Nullable ItemHealth health, @Nullable KafkaSnapshot snapshot) {

    /** The cluster. */
    public KafkaCluster cluster() {
      return row.cluster();
    }
  }

  /** Every cluster with its health. */
  public List<View> list() {
    List<View> out = new ArrayList<>();
    for (Row r : repository.list(KafkaRules.MAX_CLUSTERS + 1)) {
      out.add(view(r));
    }
    return out;
  }

  /** One cluster. */
  public View get(UUID id) {
    return view(find(id));
  }

  /** The command that repeats a saved cluster's values (no password: the stored one is used). */
  public Command savedCommand(UUID id) {
    KafkaSettings s = find(id).cluster().settings();
    List<KafkaRules.WatchedInput> watched = new ArrayList<>();
    for (KafkaSettings.WatchedTopic w : s.watchedTopics()) {
      watched.add(
          new KafkaRules.WatchedInput(
              w.regex() ? null : w.pattern(), w.regex() ? w.pattern() : null, w.maxIdleSeconds()));
    }
    return new Command(
        s.name(),
        s.env(),
        s.bootstrapServers(),
        s.security().key(),
        s.saslMechanism() == null ? null : s.saslMechanism().key(),
        s.username(),
        null,
        null,
        s.verifyHostname(),
        s.mskClusterArn(),
        s.awsRoleArn(),
        s.intervalSeconds(),
        s.groupInclude(),
        s.groupExclude(),
        s.topicInclude(),
        s.topicExclude(),
        watched,
        s.stallWindowSeconds(),
        s.expectedBrokers(),
        s.enabled(),
        null);
  }

  /** The registered cluster whose entity is {@code entityId}, if any. */
  public Optional<View> ofEntity(long entityId) {
    Optional<UUID> id = runner.clusterOfEntity(entityId);
    if (id.isPresent()) {
      return repository.find(id.get()).map(this::view);
    }
    for (Row r : repository.list(KafkaRules.MAX_CLUSTERS + 1)) {
      Long e = r.cluster().entityId();
      if (e != null && e == entityId) {
        return Optional.of(view(r));
      }
    }
    return Optional.empty();
  }

  /** Registers a cluster. */
  public View create(Command c, Actor actor, @Nullable UUID userId) {
    KafkaSettings s = settings(c, null);
    String password = null;
    if (s.needsPassword()) {
      password = valid(() -> KafkaRules.password(c.password(), s.saslMechanism()));
    } else if (c.password() != null && !c.password().isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("password", "not_applicable");
    }
    if (repository.count() >= KafkaRules.MAX_CLUSTERS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 50 Kafka clusters")
          .detail("clusters", "max_" + KafkaRules.MAX_CLUSTERS);
    }
    entities.requireTeams(s.teamIds());
    UUID id = UUID.randomUUID();
    String envelope = password == null ? null : vault.seal(id, password);
    try {
      repository.insert(id, s, envelope, userId, clock.instant());
    } catch (KafkaClusterRepository.NameConflict e) {
      throw nameConflict();
    }
    runner.refresh(id);
    View created = get(id);
    audit.record(
        AuditEvent.KAFKA_CLUSTER_CREATED,
        actor,
        target(created.cluster()),
        AuditResult.success(),
        null,
        fields(created.cluster()));
    return created;
  }

  /** Replaces a cluster's fields. */
  public View update(UUID id, Command c, Actor actor, @Nullable UUID userId) {
    KafkaCluster before = find(id).cluster();
    KafkaSettings s = settings(c, before);
    boolean keep = false;
    String envelope = null;
    boolean newPassword = c.password() != null && !c.password().isEmpty();
    if (s.needsPassword()) {
      if (newPassword) {
        String p = valid(() -> KafkaRules.password(c.password(), s.saslMechanism()));
        envelope = vault.seal(id, p);
      } else if (before.passwordSet() && s.sameDestination(before.settings())) {
        keep = true;
      } else if (before.passwordSet()) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST, "Enter the password again for the new destination")
            .detail("password", "required_for_destination_change");
      } else {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("password", "required");
      }
    } else if (newPassword) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("password", "not_applicable");
    }
    entities.requireTeams(s.teamIds());
    boolean otherCluster =
        !s.bootstrapServers().equals(before.settings().bootstrapServers())
            || !Objects.equals(s.mskClusterArn(), before.settings().mskClusterArn());
    try {
      if (!repository.update(id, s, keep, envelope, otherCluster, userId, clock.instant())) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
    } catch (KafkaClusterRepository.NameConflict e) {
      throw nameConflict();
    }
    source.forget(id);
    runner.refresh(id);
    View updated = get(id);
    Map<String, Object> b = fields(before);
    Map<String, Object> a = fields(updated.cluster());
    Map<String, Object> changedBefore = new LinkedHashMap<>();
    Map<String, Object> changedAfter = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : a.entrySet()) {
      if (!Objects.equals(b.get(e.getKey()), e.getValue())) {
        changedBefore.put(e.getKey(), b.get(e.getKey()));
        changedAfter.put(e.getKey(), e.getValue());
      }
    }
    changedAfter.put("password_changed", envelope != null || (before.passwordSet() && !keep));
    audit.record(
        AuditEvent.KAFKA_CLUSTER_UPDATED,
        actor,
        target(updated.cluster()),
        AuditResult.success(),
        changedBefore,
        changedAfter);
    return updated;
  }

  /** Deletes a cluster (its encrypted password goes with the row; its entities stay). */
  public void delete(UUID id, Actor actor) {
    KafkaCluster before = find(id).cluster();
    if (!repository.delete(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    source.forget(id);
    runner.refresh(null);
    audit.record(
        AuditEvent.KAFKA_CLUSTER_DELETED,
        actor,
        target(before),
        AuditResult.success(),
        fields(before),
        null);
  }

  /**
   * A dry connection test of unsaved values (read-only Admin calls only, SEC-140). With {@code
   * clusterId} and no password, the stored password of that cluster is used, only for its
   * destination.
   */
  public KafkaTester.Report test(Command c, @Nullable UUID clusterId, Actor actor) {
    KafkaCluster stored = clusterId == null ? null : find(clusterId).cluster();
    KafkaSettings s = settings(c, stored);
    String password = null;
    boolean newPassword = c.password() != null && !c.password().isEmpty();
    if (s.needsPassword()) {
      if (newPassword) {
        password = valid(() -> KafkaRules.password(c.password(), s.saslMechanism()));
      } else if (stored != null && stored.passwordSet()) {
        if (!s.sameDestination(stored.settings())) {
          throw new ApiException(
                  ErrorCode.INVALID_REQUEST, "Enter the password again for the new destination")
              .detail("password", "required_for_destination_change");
        }
        try {
          password = vault.open(stored.id(), Objects.requireNonNull(stored.passwordEnvelope()));
        } catch (SecretUnavailableException e) {
          audit.record(
              AuditEvent.KAFKA_CLUSTER_TESTED,
              actor,
              testTarget(s, clusterId),
              AuditResult.failure("secret_unavailable"));
          throw e;
        }
      } else {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("password", "required");
      }
    } else if (newPassword) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("password", "not_applicable");
    }
    KafkaAdminFactory.Connection base =
        KafkaRunner.connection(clusterId == null ? UUID.randomUUID() : clusterId, s, password);
    // A client id of its own: the test may run while the runner polls the same cluster.
    KafkaAdminFactory.Connection connection =
        new KafkaAdminFactory.Connection(
            base.clientId() + "-test-" + UUID.randomUUID().toString().substring(0, 4),
            base.bootstrapServers(),
            base.security(),
            base.saslMechanism(),
            base.username(),
            base.password(),
            base.caPem(),
            base.verifyHostname(),
            base.awsRoleArn(),
            base.awsRegion());
    Future<KafkaTester.Report> future;
    try {
      future = tests.submit(() -> run(connection));
    } catch (RejectedExecutionException e) {
      throw new ApiException(ErrorCode.RATE_LIMITED, "Two connection tests are running already")
          .detail("test", "busy");
    }
    KafkaTester.Report report;
    try {
      report = future.get(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      report = KafkaTester.failed(KafkaReasons.TIMEOUT, null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ApiException(ErrorCode.INTERNAL);
    } catch (ExecutionException e) {
      throw new ApiException(ErrorCode.INTERNAL);
    }
    audit.record(
        AuditEvent.KAFKA_CLUSTER_TESTED,
        actor,
        testTarget(s, clusterId),
        report.status() == KafkaTester.StepStatus.FAILED
            ? AuditResult.failure(String.valueOf(report.reason()))
            : AuditResult.success(
                report.status().key() + (report.reason() == null ? "" : ":" + report.reason())));
    return report;
  }

  private KafkaTester.Report run(KafkaAdminFactory.Connection connection) {
    KafkaAdmin admin;
    try {
      admin = factory.open(connection);
    } catch (KafkaFailure f) {
      return KafkaTester.failed(f.reason(), f.detail());
    }
    try {
      return KafkaTester.test(admin, clock);
    } finally {
      try {
        admin.close();
      } catch (RuntimeException e) {
        // Closing a client that failed to connect may throw; the test result stands.
      }
    }
  }

  @Override
  public void destroy() {
    tests.shutdownNow();
  }

  private View view(Row r) {
    UUID id = r.cluster().id();
    return new View(r, runner.health(id).orElse(null), runner.snapshot(id).orElse(null));
  }

  private Row find(UUID id) {
    return repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  /** The validated settings of a command; on update, absent CA bundle and teams keep the stored. */
  private static KafkaSettings settings(Command c, @Nullable KafkaCluster stored) {
    return valid(
        () -> {
          String name = KafkaRules.name(c.name());
          String env = KafkaRules.env(c.env());
          List<String> bootstrap = KafkaRules.bootstrap(c.bootstrapServers());
          Security security = KafkaRules.security(c.securityProtocol());
          SaslMechanism mechanism = KafkaRules.mechanism(c.saslMechanism(), security);
          String username = KafkaRules.username(c.username(), mechanism);
          CaBundle ca;
          if (c.caBundle() == null && stored != null) {
            ca = stored.settings().caBundle();
            if (ca != null && security != Security.SSL && security != Security.SASL_SSL) {
              throw new TargetRules.Invalid("ca_bundle", "requires_tls");
            }
          } else {
            ca = KafkaRules.caBundle(c.caBundle(), security);
          }
          boolean verify = KafkaRules.verifyHostname(c.verifyHostname(), security);
          String arn = KafkaRules.mskArn(c.mskClusterArn());
          String role = KafkaRules.roleArn(c.awsRoleArn(), mechanism);
          Set<UUID> teams;
          if (c.teamIds() == null) {
            teams = stored == null ? Set.of() : stored.settings().teamIds();
          } else {
            if (c.teamIds().size() > KafkaRules.MAX_TEAMS) {
              throw new TargetRules.Invalid("team_ids", "max_" + KafkaRules.MAX_TEAMS);
            }
            teams = new LinkedHashSet<>(c.teamIds());
            if (teams.contains(null)) {
              throw new TargetRules.Invalid("team_ids", "invalid");
            }
          }
          boolean enabled =
              c.enabled() == null ? stored == null || stored.settings().enabled() : c.enabled();
          return new KafkaSettings(
              name,
              env,
              bootstrap,
              security,
              mechanism,
              username,
              ca,
              verify,
              arn,
              role,
              KafkaRules.interval(c.intervalSeconds()),
              KafkaRules.regex("group_include", c.groupInclude()),
              KafkaRules.regex("group_exclude", c.groupExclude()),
              KafkaRules.regex("topic_include", c.topicInclude()),
              KafkaRules.regex("topic_exclude", c.topicExclude()),
              KafkaRules.watched(c.watchedTopics()),
              KafkaRules.stallWindow(c.stallWindowSeconds()),
              KafkaRules.expectedBrokers(c.expectedBrokers()),
              enabled,
              teams);
        });
  }

  private static ApiException nameConflict() {
    return new ApiException(ErrorCode.ALREADY_EXISTS, "A Kafka cluster has this name")
        .detail("name", "duplicate");
  }

  private static <T> T valid(Supplier<T> s) {
    try {
      return s.get();
    } catch (TargetRules.Invalid e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(e.field(), e.code());
    }
  }

  private static Target target(KafkaCluster c) {
    return new Target("kafka_cluster", c.id().toString(), c.settings().name());
  }

  private static Target testTarget(KafkaSettings s, @Nullable UUID clusterId) {
    return new Target(
        "kafka_cluster",
        clusterId == null ? null : clusterId.toString(),
        String.join(",", s.bootstrapServers()));
  }

  /** The audited fields of a cluster (never the password). */
  static Map<String, Object> fields(KafkaCluster c) {
    KafkaSettings s = c.settings();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("name", s.name());
    m.put("env", s.env());
    m.put("bootstrap_servers", String.join(",", s.bootstrapServers()));
    m.put("security_protocol", s.security().key());
    m.put("sasl_mechanism", s.saslMechanism() == null ? null : s.saslMechanism().key());
    m.put("username", s.username());
    m.put("password_set", c.passwordSet());
    m.put("ca_bundle_sha256", s.caBundle() == null ? null : s.caBundle().sha256());
    m.put("tls_verify_hostname", s.verifyHostname());
    m.put("msk_cluster_arn", s.mskClusterArn());
    m.put("aws_role_arn", s.awsRoleArn());
    m.put("interval_seconds", s.intervalSeconds());
    m.put("group_include", s.groupInclude());
    m.put("group_exclude", s.groupExclude());
    m.put("topic_include", s.topicInclude());
    m.put("topic_exclude", s.topicExclude());
    List<String> watched = new ArrayList<>();
    for (KafkaSettings.WatchedTopic w : s.watchedTopics()) {
      watched.add((w.regex() ? "regex:" : "") + w.pattern() + "/" + w.maxIdleSeconds() + "s");
    }
    m.put("watched_topics", watched);
    m.put("stall_window_seconds", s.stallWindowSeconds());
    m.put("expected_brokers", s.expectedBrokers());
    m.put("enabled", s.enabled());
    m.put("team_ids", s.teamIds().stream().map(UUID::toString).sorted().toList());
    return m;
  }
}
