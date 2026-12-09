/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.embedded.aws;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.Sensitive;
import io.argos.server.integrations.Placement;
import io.argos.server.integrations.Reasons;
import io.argos.server.integrations.TargetRules;
import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGateway;
import io.argos.server.integrations.aws.AwsGatewayFactory;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.AwsRules;
import io.argos.server.integrations.aws.CloudWatchRunner;
import io.argos.server.integrations.aws.CloudWatchSettings;
import io.argos.server.integrations.aws.CloudWatchTester;
import io.argos.server.integrations.runner.TargetHealth;
import io.argos.server.integrations.runner.TargetHealth.ItemHealth;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.integrations.CloudWatchRepository;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * The CloudWatch settings of the monitored databases (docs/21 section 5.4): validation, the
 * write-only secret access key, the {@code cloudwatch} item health and the access test.
 *
 * <ul>
 *   <li>Only targets of variant {@code aws_rds} or {@code aws_aurora} with a region have settings;
 *       changing a target to {@code self_hosted} removes them (and the secret).
 *   <li>The secret is write-only: kept on update when the access key id stays, required again when
 *       the key id changes ({@code cloudwatch.secret_access_key: required_for_key_change}), removed
 *       in instance role mode.
 *   <li>Tests run on two threads ({@code argos-cloudwatch-test}); a third concurrent test is
 *       refused (429), one test ends after {@value #TEST_TIMEOUT_SECONDS} seconds.
 * </ul>
 */
@Service
public class CloudWatchService implements DisposableBean {

  /** Longest access test. */
  public static final int TEST_TIMEOUT_SECONDS = 60;

  /**
   * The CloudWatch fields of a target as the API gives them.
   *
   * @param enabled whether to poll (default true)
   * @param auth {@code access_key} or {@code instance_role}
   * @param accessKeyId the IAM access key id ({@code access_key})
   * @param secretAccessKey write-only; on update null keeps the stored one for the same key id
   * @param roleArn a role to assume, or null
   * @param externalId the external id of the role, or null
   * @param instanceIdentifier the DB instance identifier, or null to derive it from the host
   * @param intervalSeconds the poll interval (60 to 3600, default 60)
   * @param remove true removes the settings and the stored secret
   */
  public record Input(
      @Nullable Boolean enabled,
      @Nullable String auth,
      @Nullable String accessKeyId,
      @Sensitive @Nullable String secretAccessKey,
      @Nullable String roleArn,
      @Nullable String externalId,
      @Nullable String instanceIdentifier,
      @Nullable Integer intervalSeconds,
      @Nullable Boolean remove) {

    @Override
    public String toString() {
      return "Input[auth=" + auth + ", keyId=" + AwsRules.maskKeyId(accessKeyId) + "]";
    }
  }

  /**
   * A validated change of a target's settings.
   *
   * @param settings the new settings, or null to remove them
   * @param newSecret a secret to seal, or null
   * @param clearSecret whether the stored secret goes
   */
  public record Change(
      @Nullable CloudWatchSettings settings,
      @Sensitive @Nullable String newSecret,
      boolean clearSecret) {

    /** Without the secret, not even whether there is one (T-SEC-48b). */
    @Override
    public String toString() {
      return "Change[" + settings + ", clearSecret=" + clearSecret + "]";
    }

    /** Whether the settings are removed. */
    public boolean removes() {
      return settings == null;
    }
  }

  private final CloudWatchRepository repository;
  private final CloudWatchVault vault;
  private final CloudWatchRunner runner;
  private final AwsGatewayFactory factory;
  private final AuditService audit;
  private final Clock clock;
  private final ThreadPoolExecutor tests;

  public CloudWatchService(
      CloudWatchRepository repository,
      CloudWatchVault vault,
      CloudWatchRunner runner,
      AwsGatewayFactory factory,
      AuditService audit,
      Clock clock) {
    this.repository = repository;
    this.vault = vault;
    this.runner = runner;
    this.factory = factory;
    this.audit = audit;
    this.clock = clock;
    AtomicInteger n = new AtomicInteger();
    this.tests =
        new ThreadPoolExecutor(
            2,
            2,
            60,
            TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            r -> {
              Thread t = new Thread(r, "argos-cloudwatch-test-" + n.incrementAndGet());
              t.setDaemon(true);
              return t;
            });
  }

  /** The settings of a target. */
  public Optional<CloudWatchSettings> settings(UUID targetId) {
    return repository.find(targetId).map(CloudWatchRepository.Stored::settings);
  }

  /** The settings of every target that has some. */
  public Map<UUID, CloudWatchSettings> all() {
    Map<UUID, CloudWatchSettings> out = new HashMap<>();
    for (CloudWatchRepository.Stored s : repository.list()) {
      out.put(s.settings().targetId(), s.settings());
    }
    return out;
  }

  /**
   * The {@code cloudwatch} item health of a target: empty without settings or when they or the
   * target are paused; {@code unknown} ({@code pending} or {@code runner_disabled}) before the
   * runner's first poll.
   */
  public Optional<ItemHealth> health(
      UUID targetId, @Nullable CloudWatchSettings settings, boolean targetEnabled) {
    if (settings == null || !settings.enabled() || !targetEnabled) {
      return Optional.empty();
    }
    Optional<ItemHealth> h = runner.health(targetId);
    if (h.isPresent()) {
      return h;
    }
    String reason = runner.started() ? Reasons.PENDING : Reasons.RUNNER_DISABLED;
    return Optional.of(
        new ItemHealth(
            CloudWatchRunner.ITEM,
            ItemStatus.UNKNOWN,
            reason,
            Reasons.hint(reason),
            null,
            Map.of(),
            null,
            null,
            0,
            null));
  }

  /**
   * A target's health with the {@code cloudwatch} item added: the overall status becomes the worse
   * of both, with the CloudWatch reason when that item made it worse.
   */
  public static TargetHealth merge(TargetHealth h, @Nullable ItemHealth cloudwatch) {
    if (cloudwatch == null) {
      return h;
    }
    List<ItemHealth> items = new ArrayList<>(h.items());
    items.removeIf(i -> i.item().equals(CloudWatchRunner.ITEM));
    items.add(cloudwatch);
    ItemStatus overall = h.overall().worse(cloudwatch.status());
    String reason =
        (overall != h.overall() && cloudwatch.reason() != null) ? cloudwatch.reason() : h.reason();
    return new TargetHealth(
        h.targetId(),
        h.state(),
        overall,
        reason,
        h.connectedSince(),
        h.lastCheckAt(),
        h.nextCheckAt(),
        h.consecutiveFailures(),
        h.serverVersion(),
        h.serverVersionText(),
        h.driverId(),
        h.driverVersion(),
        h.driverSupport(),
        items);
  }

  /**
   * Validates a change.
   *
   * @param input the API fields, or null (no change, unless the target leaves AWS)
   * @param placement the target's placement after the change
   * @param host the target's host after the change
   * @param targetId the existing target, or null for a new one
   * @return the change, or null for none
   * @throws ApiException 400 with the field and code
   */
  public @Nullable Change prepare(
      @Nullable Input input, Placement placement, String host, @Nullable UUID targetId) {
    CloudWatchRepository.Stored stored =
        targetId == null ? null : repository.find(targetId).orElse(null);
    if (input == null) {
      return (stored != null && !placement.variant().aws()) ? new Change(null, null, true) : null;
    }
    if (Boolean.TRUE.equals(input.remove())) {
      return stored == null ? null : new Change(null, null, true);
    }
    return valid(
        () -> {
          if (!placement.variant().aws()) {
            throw new TargetRules.Invalid(AwsRules.FIELD, "not_applicable");
          }
          String region = placement.awsRegion();
          if (region == null) {
            throw new TargetRules.Invalid("aws_region", "required");
          }
          if (AwsRules.partition(region).isEmpty()) {
            throw new TargetRules.Invalid("aws_region", "partition_unsupported");
          }
          AwsAuth auth = AwsRules.auth(input.auth());
          String keyId = null;
          String secret = null;
          boolean clear = false;
          if (auth == AwsAuth.ACCESS_KEY) {
            CloudWatchSettings before = stored == null ? null : stored.settings();
            boolean keyGiven = input.accessKeyId() != null && !input.accessKeyId().isBlank();
            // Answers show the stored key id masked: absent keeps it (and its secret).
            keyId =
                (!keyGiven && before != null && before.accessKeyId() != null)
                    ? before.accessKeyId()
                    : AwsRules.accessKeyId(input.accessKeyId());
            if (input.secretAccessKey() != null && !input.secretAccessKey().isBlank()) {
              secret = AwsRules.secretAccessKey(input.secretAccessKey());
            } else {
              boolean sameKey =
                  before != null && before.secretSet() && keyId.equals(before.accessKeyId());
              if (!sameKey) {
                throw new TargetRules.Invalid(
                    AwsRules.FIELD + ".secret_access_key",
                    (before != null && before.secretSet())
                        ? "required_for_key_change"
                        : "required");
              }
            }
          } else {
            clear = true;
          }
          String role = AwsRules.roleArn(input.roleArn(), region);
          String external = AwsRules.externalId(input.externalId(), role);
          String instance = AwsRules.storedInstanceIdentifier(input.instanceIdentifier(), host);
          int interval = AwsRules.interval(input.intervalSeconds());
          CloudWatchSettings s =
              new CloudWatchSettings(
                  targetId == null ? new UUID(0, 0) : targetId,
                  input.enabled() == null || input.enabled(),
                  auth,
                  keyId,
                  secret != null || (!clear && stored != null && stored.settings().secretSet()),
                  role,
                  external,
                  instance,
                  interval,
                  clock.instant());
          return new Change(s, secret, clear);
        });
  }

  /** Stores a prepared change for a target (the secret sealed for its id) and polls it now. */
  public void apply(UUID targetId, @Nullable Change change, @Nullable UUID userId) {
    if (change == null) {
      return;
    }
    CloudWatchSettings s = change.settings();
    if (s == null) {
      repository.delete(targetId);
    } else {
      String envelope =
          change.newSecret() == null ? null : vault.seal(targetId, change.newSecret());
      CloudWatchSettings forTarget =
          new CloudWatchSettings(
              targetId,
              s.enabled(),
              s.auth(),
              s.accessKeyId(),
              s.secretSet(),
              s.roleArn(),
              s.externalId(),
              s.instanceIdentifier(),
              s.intervalSeconds(),
              s.updatedAt());
      repository.upsert(forTarget, envelope, change.clearSecret(), userId);
    }
    runner.refresh(targetId);
  }

  /** Reads the settings again after a target change (the target's own fields may matter). */
  public void targetChanged(UUID targetId) {
    runner.refresh(targetId);
  }

  /**
   * The audited CloudWatch fields of a target (never the secret; the key id masked).
   *
   * @param s the settings, or null for none
   */
  public static Map<String, Object> fields(@Nullable CloudWatchSettings s) {
    Map<String, Object> m = new LinkedHashMap<>();
    if (s == null) {
      m.put("cloudwatch", "off");
      return m;
    }
    m.put("cloudwatch", s.enabled() ? "on" : "paused");
    m.put("cloudwatch_auth", s.auth().key());
    m.put("cloudwatch_access_key_id", s.maskedKeyId());
    m.put("cloudwatch_role_arn", s.roleArn());
    m.put("cloudwatch_external_id_set", s.externalId() != null);
    m.put("cloudwatch_instance_identifier", s.instanceIdentifier());
    m.put("cloudwatch_interval_seconds", s.intervalSeconds());
    return m;
  }

  /**
   * The access test of unsaved values. With {@code targetId} and no secret, the stored secret of
   * that target is used when the access key id is the stored one.
   */
  public CloudWatchTester.Report test(
      Input input, Placement placement, String host, @Nullable UUID targetId, Actor actor) {
    Change change = prepareForTest(input, placement, host, targetId);
    CloudWatchSettings s = Objects.requireNonNull(change.settings());
    String region = Objects.requireNonNull(placement.awsRegion());
    String instance = valid(() -> AwsRules.instanceIdentifier(s.instanceIdentifier(), host));
    Target auditTarget =
        new Target(
            "integration_target",
            targetId == null ? null : targetId.toString(),
            "cloudwatch:" + region + "/" + instance);
    String secret = change.newSecret();
    if (s.auth() == AwsAuth.ACCESS_KEY && secret == null) {
      CloudWatchRepository.Stored stored =
          targetId == null ? null : repository.find(targetId).orElse(null);
      String envelope = stored == null ? null : stored.secretEnvelope();
      if (envelope == null) {
        throw new ApiException(ErrorCode.INVALID_REQUEST)
            .detail(AwsRules.FIELD + ".secret_access_key", "required");
      }
      try {
        secret = vault.open(Objects.requireNonNull(targetId), envelope);
      } catch (SecretUnavailableException e) {
        audit.record(
            AuditEvent.INTEGRATION_TARGET_TESTED,
            actor,
            auditTarget,
            AuditResult.failure("secret_unavailable"));
        throw e;
      }
    }
    Access access =
        new Access(region, s.auth(), s.accessKeyId(), secret, s.roleArn(), s.externalId());
    Future<CloudWatchTester.Report> future;
    try {
      future = tests.submit(() -> run(access, instance));
    } catch (RejectedExecutionException e) {
      throw new ApiException(ErrorCode.RATE_LIMITED, "Two CloudWatch tests are running already")
          .detail("test", "busy");
    }
    CloudWatchTester.Report report;
    try {
      report = future.get(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      report = CloudWatchTester.failed(AwsReasons.REGION_UNREACHABLE, "timeout");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ApiException(ErrorCode.INTERNAL);
    } catch (ExecutionException e) {
      throw new ApiException(ErrorCode.INTERNAL);
    }
    audit.record(
        AuditEvent.INTEGRATION_TARGET_TESTED,
        actor,
        auditTarget,
        report.status() == CloudWatchTester.StepStatus.FAILED
            ? AuditResult.failure(String.valueOf(report.reason()))
            : AuditResult.success(
                report.status().key() + (report.reason() == null ? "" : ":" + report.reason())));
    return report;
  }

  private CloudWatchTester.Report run(Access access, String instance) {
    AwsGateway g;
    try {
      g = factory.open(access);
    } catch (AwsFailure f) {
      return CloudWatchTester.failed(f.reason(), f.detail());
    }
    try (AwsGateway gateway = g) {
      return CloudWatchTester.test(gateway, instance, clock);
    }
  }

  private Change prepareForTest(
      Input input, Placement placement, String host, @Nullable UUID targetId) {
    Input forced =
        new Input(
            true,
            input.auth(),
            input.accessKeyId(),
            input.secretAccessKey(),
            input.roleArn(),
            input.externalId(),
            input.instanceIdentifier(),
            input.intervalSeconds(),
            false);
    Change c = prepare(forced, placement, host, targetId);
    if (c == null || c.settings() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(AwsRules.FIELD, "required");
    }
    return c;
  }

  @Override
  public void destroy() {
    tests.shutdownNow();
  }

  private static <T> T valid(Supplier<T> s) {
    try {
      return s.get();
    } catch (TargetRules.Invalid e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(e.field(), e.code());
    }
  }
}
