/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.Sensitive;
import io.argos.server.entity.api.DatabaseIdentity.Vendor;
import io.argos.server.integrations.CaBundle;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.ItemSetting;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.TargetSpec;
import io.argos.server.integrations.TlsMode;
import io.argos.server.integrations.Variant;
import io.argos.server.integrations.aws.CloudWatchSettings;
import io.argos.server.integrations.aws.CloudWatchTester;
import io.argos.server.integrations.embedded.aws.CloudWatchService;
import io.argos.server.integrations.jdbc.DriverRegistry;
import io.argos.server.integrations.jdbc.DriverSupport;
import io.argos.server.integrations.jdbc.TrustFiles;
import io.argos.server.integrations.runner.ConnectionTester;
import io.argos.server.integrations.runner.IntegrationRunner;
import io.argos.server.integrations.runner.TargetHealth;
import io.argos.server.integrations.spi.CollectionItem;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.integrations.IntegrationTargetRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
 * Administration of the database monitoring targets (ADR-0011 C-295 (4), SEC-100; {@code
 * /api/v1/admin/integrations}): validation and limits, the encrypted write-only password, the audit
 * events, the runner's refresh, and the dry connection test.
 *
 * <ul>
 *   <li>At most {@value TargetRules#MAX_TARGETS} targets; one per server instance; names unique
 *       ignoring case.
 *   <li>The stored password is sent only to the destination it was entered for (SEC-100 (2)): a
 *       change of vendor, host, port, Oracle service, account or CA bundle, or a weaker TLS mode,
 *       needs the password again ({@code password: required_for_destination_change}); so does a
 *       connection test of such values.
 *   <li>Connection tests run on two threads ({@code argos-integrations-test}); a third concurrent
 *       test is refused (429), and one test ends after {@value #TEST_TIMEOUT_SECONDS} seconds.
 * </ul>
 */
@Service
public class IntegrationTargetService implements DisposableBean {

  /** Longest connection test (several driver candidates may be tried). */
  public static final int TEST_TIMEOUT_SECONDS = 90;

  /** Concurrent connection tests at most. */
  public static final int MAX_CONCURRENT_TESTS = 2;

  private final IntegrationTargetRepository repository;
  private final TargetVault vault;
  private final IntegrationRunner runner;
  private final ConnectionTester tester;
  private final DriverRegistry drivers;
  private final TrustFiles trust;
  private final AuditService audit;
  private final Clock clock;
  private final CloudWatchService cloudWatch;
  private final ThreadPoolExecutor tests;

  public IntegrationTargetService(
      IntegrationTargetRepository repository,
      TargetVault vault,
      IntegrationRunner runner,
      ConnectionTester tester,
      DriverRegistry drivers,
      TrustFiles trust,
      AuditService audit,
      Clock clock,
      CloudWatchService cloudWatch) {
    this.repository = repository;
    this.vault = vault;
    this.runner = runner;
    this.tester = tester;
    this.drivers = drivers;
    this.trust = trust;
    this.audit = audit;
    this.clock = clock;
    this.cloudWatch = cloudWatch;
    AtomicInteger n = new AtomicInteger();
    this.tests =
        new ThreadPoolExecutor(
            MAX_CONCURRENT_TESTS,
            MAX_CONCURRENT_TESTS,
            60,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            r -> {
              Thread t = new Thread(r, "argos-integrations-test-" + n.incrementAndGet());
              t.setDaemon(true);
              return t;
            });
  }

  /**
   * The fields of a target as the API gives them.
   *
   * @param password write-only; on update null keeps the stored one
   * @param caBundle PEM; on update null keeps the stored one and an empty text removes it
   * @param driver {@code auto} (or null), {@code shipped} or a jar file name
   * @param cloudwatch the CloudWatch settings of an AWS-hosted target (docs/21 section 5.4); null
   *     keeps the stored ones (they are removed when the target leaves AWS)
   */
  public record Command(
      @Nullable String vendor,
      @Nullable String variant,
      @Nullable String name,
      @Nullable String host,
      @Nullable Integer port,
      @Nullable String oracleService,
      @Nullable String database,
      @Nullable String username,
      @Sensitive @Nullable String password,
      @Nullable String tlsMode,
      @Nullable String caBundle,
      @Nullable String driver,
      @Nullable String awsRegion,
      @Nullable String clusterIdentifier,
      @Nullable String clusterEndpoint,
      @Nullable String readerEndpoint,
      @Nullable Map<String, ItemInput> items,
      @Nullable Boolean enabled,
      CloudWatchService.@Nullable Input cloudwatch) {

    @Override
    public String toString() {
      return "Command[vendor=" + vendor + ", name=" + name + ", host=" + host + "]";
    }
  }

  /** One item setting as the API gives it. */
  public record ItemInput(@Nullable Boolean enabled, @Nullable Integer intervalSeconds) {}

  /**
   * A target with the runner's health (the {@code cloudwatch} item included), the placement
   * warnings and the CloudWatch settings.
   */
  public record View(
      IntegrationTarget target,
      TargetHealth health,
      List<String> warnings,
      @Nullable CloudWatchSettings cloudwatch) {}

  /** The targets, by name. */
  public List<View> list() {
    Map<UUID, TargetHealth> health = runner.healthAll();
    Map<UUID, CloudWatchSettings> cw = cloudWatch.all();
    return repository.list(TargetRules.MAX_TARGETS + 1).stream()
        .map(t -> view(t, health.get(t.id()), cw.get(t.id())))
        .toList();
  }

  /** One target. */
  public View get(UUID id) {
    IntegrationTarget t = find(id);
    return view(t, runner.health(id).orElse(null), cloudWatch.settings(id).orElse(null));
  }

  /** The runner's health of a target (the {@code cloudwatch} item included). */
  public TargetHealth health(UUID id) {
    IntegrationTarget t = find(id);
    Optional<TargetHealth> h = runner.health(id);
    if (h.isEmpty()) {
      runner.refresh(null);
      h = runner.health(id);
    }
    TargetHealth base = h.orElseGet(() -> pending(t));
    return CloudWatchService.merge(
        base,
        cloudWatch.health(id, cloudWatch.settings(id).orElse(null), t.enabled()).orElse(null));
  }

  /**
   * The monitored targets behind a DATABASE entity (the {@code /databases/{entityId}/monitoring}
   * read of non-administrators): the target of the instance itself, or the targets of a cluster's
   * member instances.
   */
  public List<View> monitoring(long entityId) {
    Map<UUID, TargetHealth> health = runner.healthAll();
    Map<UUID, CloudWatchSettings> cw = cloudWatch.all();
    return repository.list(TargetRules.MAX_TARGETS).stream()
        .filter(
            t -> {
              Long cluster = t.placement().clusterEntityId(t.spec().vendor());
              return t.spec().entityId() == entityId || (cluster != null && cluster == entityId);
            })
        .map(t -> view(t, health.get(t.id()), cw.get(t.id())))
        .toList();
  }

  /** The items a target can collect (the form's toggles). */
  public List<CollectionItem> items() {
    return runner.items();
  }

  /** The drivers now (a fresh read of the directory). */
  public DriverRegistry.Scan drivers() {
    return drivers.scan(true);
  }

  /** The runner's health of every target (the drivers in use). */
  public Map<UUID, TargetHealth> healthAll() {
    return runner.healthAll();
  }

  /** Creates a target. */
  public View create(Command c, Actor actor, @Nullable UUID userId) {
    Vendor vendor = vendor(c);
    TargetSpec spec = spec(c, vendor, null);
    Placement placement = placement(c, vendor);
    String name = valid(() -> TargetRules.name(c.name()));
    String password = valid(() -> TargetRules.password(c.password()));
    Map<String, ItemSetting> items = items(c.items(), vendor);
    CloudWatchService.Change cw = cloudWatch.prepare(c.cloudwatch(), placement, spec.host(), null);
    if (repository.count() >= TargetRules.MAX_TARGETS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 200 monitored databases")
          .detail("targets", "max_" + TargetRules.MAX_TARGETS);
    }
    UUID id = UUID.randomUUID();
    String envelope = vault.seal(id, password);
    Instant now = clock.instant();
    IntegrationTarget target =
        new IntegrationTarget(
            id,
            name,
            spec,
            placement,
            envelope,
            items,
            c.enabled() == null || c.enabled(),
            null,
            null,
            now,
            null,
            now,
            null);
    try {
      repository.insert(target, userId);
    } catch (IntegrationTargetRepository.Conflict e) {
      throw conflict(e);
    }
    cloudWatch.apply(id, cw, userId);
    runner.refresh(id);
    View created = get(id);
    audit.record(
        AuditEvent.INTEGRATION_TARGET_CREATED,
        actor,
        target(created.target()),
        AuditResult.success(),
        null,
        fields(created));
    return created;
  }

  /** Replaces a target's fields. */
  public View update(UUID id, Command c, Actor actor, @Nullable UUID userId) {
    IntegrationTarget before = find(id);
    Vendor vendor = vendor(c);
    TargetSpec spec = spec(c, vendor, before.spec().caBundle());
    Placement placement = placement(c, vendor);
    String name = valid(() -> TargetRules.name(c.name()));
    Map<String, ItemSetting> items = items(c.items(), vendor);
    CloudWatchService.Change cw = cloudWatch.prepare(c.cloudwatch(), placement, spec.host(), id);
    CloudWatchSettings cwBefore = cloudWatch.settings(id).orElse(null);
    String envelope = null;
    if (c.password() != null && !c.password().isEmpty()) {
      envelope = vault.seal(id, valid(() -> TargetRules.password(c.password())));
    } else if (!spec.sameDestination(before.spec())) {
      throw new ApiException(
              ErrorCode.INVALID_REQUEST, "Enter the password again for the new destination")
          .detail("password", "required_for_destination_change");
    }
    IntegrationTarget after =
        new IntegrationTarget(
            id,
            name,
            spec,
            placement,
            envelope == null ? before.passwordEnvelope() : envelope,
            items,
            c.enabled() == null ? before.enabled() : c.enabled(),
            before.serverVersion(),
            before.serverVersionText(),
            before.createdAt(),
            before.createdBy(),
            clock.instant(),
            null);
    try {
      if (!repository.update(after, envelope, userId)) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
    } catch (IntegrationTargetRepository.Conflict e) {
      throw conflict(e);
    }
    cloudWatch.apply(id, cw, userId);
    if (cw == null) {
      cloudWatch.targetChanged(id);
    }
    retainTrustFiles();
    runner.refresh(id);
    View updated = get(id);
    Map<String, Object> b = fields(before);
    b.putAll(CloudWatchService.fields(cwBefore));
    Map<String, Object> a = fields(updated);
    Map<String, Object> changedBefore = new LinkedHashMap<>();
    Map<String, Object> changedAfter = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : a.entrySet()) {
      if (!Objects.equals(b.get(e.getKey()), e.getValue())) {
        changedBefore.put(e.getKey(), b.get(e.getKey()));
        changedAfter.put(e.getKey(), e.getValue());
      }
    }
    changedAfter.put("password_changed", envelope != null);
    if (cw != null && cw.newSecret() != null) {
      changedAfter.put("cloudwatch_secret_changed", true);
    }
    audit.record(
        AuditEvent.INTEGRATION_TARGET_UPDATED,
        actor,
        target(updated.target()),
        AuditResult.success(),
        changedBefore,
        changedAfter);
    return updated;
  }

  /** Deletes a target (its encrypted password goes with the row). */
  public void delete(UUID id, Actor actor) {
    IntegrationTarget before = find(id);
    CloudWatchSettings cwBefore = cloudWatch.settings(id).orElse(null);
    if (!repository.delete(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    retainTrustFiles();
    runner.refresh(null);
    cloudWatch.targetChanged(id);
    audit.record(
        AuditEvent.INTEGRATION_TARGET_DELETED,
        actor,
        target(before),
        AuditResult.success(),
        fields(new View(before, pending(before), List.of(), cwBefore)),
        null);
  }

  /**
   * A dry connection test of unsaved values. With {@code targetId} and no password, the stored
   * password of that target is used, only for its destination.
   */
  public ConnectionTester.Report test(Command c, @Nullable UUID targetId, Actor actor) {
    Vendor vendor = vendor(c);
    IntegrationTarget stored = targetId == null ? null : find(targetId);
    TargetSpec spec = spec(c, vendor, stored == null ? null : stored.spec().caBundle());
    Placement placement = placement(c, vendor);
    String password;
    if (c.password() != null && !c.password().isEmpty()) {
      password = valid(() -> TargetRules.password(c.password()));
    } else if (stored != null) {
      if (!spec.sameDestination(stored.spec())) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST, "Enter the password again for the new destination")
            .detail("password", "required_for_destination_change");
      }
      try {
        password = vault.open(stored.id(), stored.passwordEnvelope());
      } catch (SecretUnavailableException e) {
        audit.record(
            AuditEvent.INTEGRATION_TARGET_TESTED,
            actor,
            testTarget(spec, targetId),
            AuditResult.failure("secret_unavailable"));
        throw e;
      }
    } else {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("password", "required");
    }
    String knownVersion =
        stored != null && stored.spec().identityKey().equals(spec.identityKey())
            ? stored.serverVersion()
            : null;
    String secret = password;
    Future<ConnectionTester.Report> future;
    try {
      future = tests.submit(() -> tester.test(spec, secret, placement, knownVersion));
    } catch (RejectedExecutionException e) {
      throw new ApiException(ErrorCode.RATE_LIMITED, "Two connection tests are running already")
          .detail("test", "busy");
    }
    ConnectionTester.Report report;
    try {
      report = future.get(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      report =
          new ConnectionTester.Report(
              ConnectionTester.StepStatus.FAILED,
              Reasons.CONNECT_TIMEOUT,
              Reasons.hint(Reasons.CONNECT_TIMEOUT),
              null,
              TEST_TIMEOUT_SECONDS * 1000L,
              List.of(
                  new ConnectionTester.Step(
                      "connect",
                      ConnectionTester.StepStatus.FAILED,
                      Reasons.CONNECT_TIMEOUT,
                      TEST_TIMEOUT_SECONDS * 1000L)),
              null,
              null,
              null,
              null,
              DriverSupport.Support.UNKNOWN,
              List.of(),
              List.of(),
              TargetRules.warnings(spec, placement));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ApiException(ErrorCode.INTERNAL);
    } catch (ExecutionException e) {
      throw new ApiException(ErrorCode.INTERNAL);
    }
    audit.record(
        AuditEvent.INTEGRATION_TARGET_TESTED,
        actor,
        testTarget(spec, targetId),
        report.status() == ConnectionTester.StepStatus.FAILED
            ? AuditResult.failure(String.valueOf(report.reason()))
            : AuditResult.success(
                report.status().key() + (report.reason() == null ? "" : ":" + report.reason())));
    return report;
  }

  /**
   * A dry CloudWatch access test (docs/21 section 5.4) of unsaved settings: {@code
   * GetCallerIdentity}, {@code DescribeDBInstances}, one {@code GetMetricData} and {@code
   * DescribeEvents} in the target's region. With {@code targetId} and no secret, the stored secret
   * of that target is used for the same access key id.
   */
  public CloudWatchTester.Report testCloudWatch(Command c, @Nullable UUID targetId, Actor actor) {
    Vendor vendor = vendor(c);
    Placement placement = placement(c, vendor);
    String host = valid(() -> TargetRules.host(c.host()));
    CloudWatchService.Input input = c.cloudwatch();
    if (input == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("cloudwatch", "required");
    }
    if (targetId != null) {
      find(targetId);
    }
    return cloudWatch.test(input, placement, host, targetId, actor);
  }

  @Override
  public void destroy() {
    tests.shutdownNow();
  }

  private View view(
      IntegrationTarget t, @Nullable TargetHealth health, @Nullable CloudWatchSettings cw) {
    TargetHealth base = health == null ? pending(t) : health;
    return new View(
        t,
        CloudWatchService.merge(base, cloudWatch.health(t.id(), cw, t.enabled()).orElse(null)),
        TargetRules.warnings(t.spec(), t.placement()),
        cw);
  }

  private TargetHealth pending(IntegrationTarget t) {
    return new TargetHealth(
        t.id(),
        t.enabled() ? TargetHealth.State.PENDING : TargetHealth.State.DISABLED,
        ItemStatus.UNKNOWN,
        Reasons.PENDING,
        null,
        null,
        null,
        0,
        t.serverVersion(),
        t.serverVersionText(),
        null,
        null,
        "unknown",
        List.of());
  }

  private void retainTrustFiles() {
    Set<String> bases = new HashSet<>();
    for (IntegrationTarget t : repository.list(TargetRules.MAX_TARGETS + 1)) {
      CaBundle ca = t.spec().caBundle();
      if (ca != null) {
        bases.add(TrustFiles.base(t.id(), ca));
      }
    }
    trust.retain(bases);
  }

  private IntegrationTarget find(UUID id) {
    return repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private static Vendor vendor(Command c) {
    return valid(() -> TargetRules.vendor(c.vendor()));
  }

  private static TargetSpec spec(Command c, Vendor vendor, @Nullable CaBundle storedCa) {
    return valid(
        () -> {
          TlsMode tls = TargetRules.tlsMode(c.tlsMode(), vendor);
          CaBundle ca;
          if (c.caBundle() == null) {
            ca = storedCa;
            if (ca != null && tls != TlsMode.VERIFY_FULL) {
              throw new TargetRules.Invalid("ca_bundle", "requires_verify_full");
            }
          } else {
            ca = TargetRules.caBundle(c.caBundle(), tls);
          }
          return new TargetSpec(
              vendor,
              TargetRules.host(c.host()),
              TargetRules.port(c.port(), vendor),
              TargetRules.oracleService(c.oracleService(), vendor),
              TargetRules.database(c.database(), vendor),
              TargetRules.username(c.username()),
              tls,
              ca,
              TargetRules.driver(c.driver()));
        });
  }

  private static Placement placement(Command c, Vendor vendor) {
    return valid(
        () -> {
          Variant variant = TargetRules.variant(c.variant(), vendor);
          return TargetRules.placement(
              variant,
              c.awsRegion(),
              c.clusterIdentifier(),
              c.clusterEndpoint(),
              c.readerEndpoint());
        });
  }

  private Map<String, ItemSetting> items(@Nullable Map<String, ItemInput> input, Vendor vendor) {
    Map<String, ItemSetting> out = new LinkedHashMap<>();
    if (input == null) {
      return out;
    }
    if (input.size() > 64) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("items", "too_many");
    }
    for (Map.Entry<String, ItemInput> e : input.entrySet()) {
      CollectionItem item =
          runner.items().stream()
              .filter(i -> i.id().equals(e.getKey()))
              .findFirst()
              .orElseThrow(
                  () ->
                      new ApiException(ErrorCode.INVALID_REQUEST).detail("items", "unknown_item"));
      if (!item.vendors().contains(vendor)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("items", "not_supported");
      }
      ItemInput in = e.getValue() == null ? new ItemInput(null, null) : e.getValue();
      boolean enabled = in.enabled() == null ? item.enabledByDefault() : in.enabled();
      if (!enabled && !item.optional()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("items", "required_item");
      }
      Integer interval = in.intervalSeconds();
      if (interval != null
          && (interval < item.minimumInterval().toSeconds()
              || interval > TargetRules.MAX_INTERVAL_SECONDS)) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("items", "interval_out_of_range");
      }
      out.put(item.id(), new ItemSetting(enabled, interval));
    }
    return out;
  }

  private static ApiException conflict(IntegrationTargetRepository.Conflict e) {
    return "name".equals(e.field())
        ? new ApiException(ErrorCode.ALREADY_EXISTS, "A monitored database has this name")
            .detail("name", "duplicate")
        : new ApiException(ErrorCode.ALREADY_EXISTS, "This database server is monitored already")
            .detail("host", "duplicate_instance");
  }

  private static <T> T valid(Supplier<T> s) {
    try {
      return s.get();
    } catch (TargetRules.Invalid e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(e.field(), e.code());
    }
  }

  private static Target target(IntegrationTarget t) {
    return new Target("integration_target", t.id().toString(), t.name());
  }

  private static Target testTarget(TargetSpec spec, @Nullable UUID targetId) {
    return new Target(
        "integration_target", targetId == null ? null : targetId.toString(), spec.destination());
  }

  /** The audited fields of a target and its CloudWatch settings (never a secret). */
  static Map<String, Object> fields(View v) {
    Map<String, Object> m = fields(v.target());
    m.putAll(CloudWatchService.fields(v.cloudwatch()));
    return m;
  }

  /** The audited fields of a target (never the password). */
  static Map<String, Object> fields(IntegrationTarget t) {
    Map<String, Object> m = new LinkedHashMap<>();
    TargetSpec s = t.spec();
    Placement p = t.placement();
    m.put("name", t.name());
    m.put("vendor", s.vendor().key());
    m.put("variant", p.variant().key());
    m.put("address", s.address());
    m.put("database", s.database());
    m.put("username", s.username());
    m.put("tls_mode", s.tlsMode().key());
    m.put("ca_bundle_sha256", s.caSha256());
    m.put("driver", s.driver() == null ? "auto" : s.driver());
    m.put("aws_region", p.awsRegion());
    m.put("cluster_identifier", p.clusterIdentifier());
    m.put("cluster_endpoint", p.clusterEndpoint());
    m.put("reader_endpoint", p.readerEndpoint());
    m.put("enabled", t.enabled());
    Map<String, Object> items = new LinkedHashMap<>();
    t.items()
        .forEach(
            (k, v) ->
                items.put(
                    k,
                    v.enabled()
                        + (v.intervalSeconds() == null ? "" : "/" + v.intervalSeconds() + "s")));
    m.put("items", items);
    return m;
  }
}
