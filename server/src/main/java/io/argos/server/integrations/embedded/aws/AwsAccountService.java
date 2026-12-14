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
import io.argos.server.entity.EntityAdministration;
import io.argos.server.integrations.TargetRules.Invalid;
import io.argos.server.integrations.aws.AwsAuth;
import io.argos.server.integrations.aws.AwsFailure;
import io.argos.server.integrations.aws.AwsGatewayFactory.Access;
import io.argos.server.integrations.aws.AwsReasons;
import io.argos.server.integrations.aws.account.AwsAccount;
import io.argos.server.integrations.aws.account.AwsAccountGateway;
import io.argos.server.integrations.aws.account.AwsAccountGateway.Ec2Instance;
import io.argos.server.integrations.aws.account.AwsAccountGateway.MskCluster;
import io.argos.server.integrations.aws.account.AwsAccountGatewayFactory;
import io.argos.server.integrations.aws.account.AwsAccountRules;
import io.argos.server.integrations.aws.account.AwsAccountRunner;
import io.argos.server.integrations.aws.account.AwsAccountSource;
import io.argos.server.integrations.aws.account.AwsCost;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.SecretField;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.aws.AwsAccountRepository;
import io.argos.server.storage.postgres.aws.AwsAccountRepository.Row;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The AWS account connections (docs/27 sections 3.1 and 4, ADR-0011 C-334, SEC-141): validation,
 * the encrypted secret access key (write-only), the monthly cost cap on save ({@code cost_limit}),
 * the connection test, the audit records, and the {@link AwsAccountSource} of the runner.
 *
 * <p>The cap on save (docs/27 section 3.1.5): an enabled connection is checked against what the
 * runner already found for the same regions, services and EC2 tag filter; when the runner does not
 * know all of it (a new connection, a region or service turned on, another filter) the same
 * discovery as the test runs inline first. A save over the cap is refused with {@code cost_limit}.
 * When that discovery fails the connection is saved anyway: the runner requests nothing billable
 * for it before its own discovery has been checked against the cap (plan {@code pending}). A save
 * that neither raises the estimate nor lowers the cap is accepted even when the connection has
 * grown past its cap since (the runner trims it).
 */
public class AwsAccountService implements AwsAccountSource {

  private static final Logger LOG = LoggerFactory.getLogger(AwsAccountService.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** Connections at most. */
  public static final int MAX_ACCOUNTS = AwsAccountRepository.MAX_ACCOUNTS;

  /** Tests at a time. */
  static final int TESTS = 2;

  /** Clusters whose brokers and lag pairs a test reads per region. */
  static final int TEST_CLUSTERS = 10;

  /** Clusters whose brokers and lag pairs the discovery of a save reads per region. */
  static final int SAVE_CLUSTERS = 200;

  /**
   * What an administrator sends (create, update, test). Null fields of an update keep nothing: an
   * update replaces every field except the secret, which is kept when not given.
   */
  public record Command(
      @Nullable String name,
      @Nullable Boolean enabled,
      @Nullable String auth,
      @Nullable String accessKeyId,
      @Sensitive @Nullable String secretAccessKey,
      @Nullable String roleArn,
      @Nullable String externalId,
      @Nullable List<String> regions,
      @Nullable List<String> services,
      @Nullable Map<String, String> ec2TagFilters,
      @Nullable String envTag,
      @Nullable String teamTag,
      @Nullable String nameTag,
      @Nullable List<String> flowWatchClusters,
      @Nullable Integer statusIntervalSeconds,
      @Nullable Integer cloudWatchIntervalSeconds,
      @Nullable Double monthlyCostLimitUsd) {
    @Override
    public String toString() {
      return "Command[name=" + name + ", auth=" + auth + "]";
    }
  }

  /**
   * A connection as the API shows it.
   *
   * @param account the connection (no secret)
   * @param createdAt when it was created
   * @param status the runner's view per region
   * @param inventory what the CloudWatch polls cover
   * @param estimateUsd the monthly CloudWatch estimate
   * @param cost the runner's cost plan (pending before its first discovery)
   */
  public record View(
      AwsAccount account,
      Instant createdAt,
      List<AwsAccountRunner.RegionStatus> status,
      AwsCost.Inventory inventory,
      double estimateUsd,
      AwsAccountRunner.CostPlan cost) {}

  /**
   * The outcome of a test in one region and service.
   *
   * @param region the region
   * @param service {@code sts}, {@code ec2} or {@code msk}
   * @param status {@code ok}, {@code warning} or {@code critical}
   * @param reason a reason code, or null
   * @param hint the reason's hint, or null
   * @param detail the scrubbed AWS error, or null
   * @param permission the IAM action that failed, or null
   * @param found what was found (instances, clusters ...)
   */
  public record TestStep(
      String region,
      String service,
      String status,
      @Nullable String reason,
      @Nullable String hint,
      @Nullable String detail,
      @Nullable String permission,
      Map<String, Integer> found) {}

  /**
   * A test result.
   *
   * @param ok whether every step passed
   * @param awsAccount the AWS account id, or null
   * @param steps per region and service
   * @param inventory what the CloudWatch polls would cover
   * @param estimateUsd the monthly estimate at the given interval
   * @param costLimitUsd the cap
   */
  public record TestResult(
      boolean ok,
      @Nullable String awsAccount,
      List<TestStep> steps,
      AwsCost.Inventory inventory,
      double estimateUsd,
      double costLimitUsd) {}

  private final AwsAccountRepository repository;
  private final EnvelopeCipher cipher;
  private final AwsAccountGatewayFactory factory;
  private final AuditService audit;
  private final Clock clock;
  private final @Nullable EntityAdministration entities;
  private final Supplier<@Nullable AwsAccountRunner> runner;
  private final Semaphore tests = new Semaphore(TESTS);
  private volatile Map<String, UUID> teams = Map.of();
  private volatile Instant teamsReadAt = Instant.EPOCH;

  public AwsAccountService(
      AwsAccountRepository repository,
      EnvelopeCipher cipher,
      AwsAccountGatewayFactory factory,
      AuditService audit,
      Clock clock,
      @Nullable EntityAdministration entities,
      Supplier<@Nullable AwsAccountRunner> runner) {
    this.repository = Objects.requireNonNull(repository, "repository");
    this.cipher = Objects.requireNonNull(cipher, "cipher");
    this.factory = Objects.requireNonNull(factory, "factory");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.entities = entities;
    this.runner = Objects.requireNonNull(runner, "runner");
  }

  // --- AwsAccountSource
  // ---------------------------------------------------------------------------

  @Override
  public List<AwsAccount> accounts() {
    List<AwsAccount> out = new ArrayList<>();
    for (Row r : repository.list()) {
      try {
        out.add(account(r));
      } catch (RuntimeException e) {
        LOG.warn("An AWS account connection has unreadable settings; it is skipped");
      }
    }
    return out;
  }

  @Override
  public Access access(AwsAccount account, String region) {
    if (account.auth() != AwsAuth.ACCESS_KEY) {
      return new Access(
          region, account.auth(), null, null, account.roleArn(), account.externalId());
    }
    Row r =
        repository
            .find(account.id())
            .orElseThrow(() -> new AwsFailure(AwsReasons.CONFIGURATION, "account deleted"));
    if (r.secretEnvelope() == null) {
      throw new AwsFailure(AwsReasons.AUTH_FAILED, "no secret stored");
    }
    String secret;
    try {
      secret = open(account.id(), r.secretEnvelope());
    } catch (SecretUnavailableException e) {
      throw new AwsFailure(AwsReasons.SECRET_UNAVAILABLE, "master key");
    }
    return new Access(
        region,
        AwsAuth.ACCESS_KEY,
        r.accessKeyId(),
        secret,
        account.roleArn(),
        account.externalId());
  }

  @Override
  public boolean assignTeam(long entityId, String teamName) {
    EntityAdministration e = entities;
    if (e == null) {
      return false;
    }
    Instant now = clock.instant();
    if (now.isAfter(teamsReadAt.plusSeconds(60))) {
      teams = Map.copyOf(e.teamsByName());
      teamsReadAt = now;
    }
    UUID team = teams.get(teamName.toLowerCase(Locale.ROOT));
    if (team == null || !e.deviceTeamIds(entityId).isEmpty()) {
      return false;
    }
    return e.replaceDeviceTeams(entityId, Set.of(team), null);
  }

  // --- API
  // ----------------------------------------------------------------------------------------

  /** Every connection by name. */
  public List<View> list() {
    List<View> out = new ArrayList<>();
    for (Row r : repository.list()) {
      out.add(view(r));
    }
    return out;
  }

  /** One connection. */
  public View get(UUID id) {
    return view(row(id));
  }

  /** Registers a connection. */
  public View create(Command c, Actor actor, @Nullable UUID userId) {
    if (repository.count() >= MAX_ACCOUNTS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED).detail("accounts", "too_many");
    }
    UUID id = UUID.randomUUID();
    Valid v = validate(c, null);
    String envelope = v.auth == AwsAuth.ACCESS_KEY ? seal(id, v.secret) : null;
    Instant now = clock.instant();
    Row row =
        new Row(
            id,
            v.name,
            v.enabled,
            v.auth.key(),
            v.accessKeyId,
            envelope,
            v.roleArn,
            v.externalId,
            settingsJson(v.settings),
            now,
            now,
            userId);
    if (v.enabled) {
      AwsCost.Inventory found = discover(v, v.secret);
      if (found != null) {
        checkCost(found, v.settings);
      }
    }
    try {
      repository.insert(row);
    } catch (AwsAccountRepository.Conflict e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS).detail("name", "taken");
    }
    refresh(id);
    View created = get(id);
    audit.record(
        AuditEvent.AWS_ACCOUNT_CREATED,
        actor,
        target(created.account()),
        AuditResult.success(),
        null,
        fields(created.account()));
    return created;
  }

  /** Replaces a connection's fields; the secret only when given (required when auth changes). */
  public View update(UUID id, Command c, Actor actor, @Nullable UUID userId) {
    Row before = row(id);
    AwsAccount old = account(before);
    Valid v = validate(c, before);
    String envelope = null;
    if (v.auth == AwsAuth.ACCESS_KEY) {
      envelope = v.secret != null ? seal(id, v.secret) : before.secretEnvelope();
    }
    if (v.enabled) {
      AwsCost.Inventory inv = knownInventory(id, v.settings);
      if (inv == null) {
        String secret = v.secret;
        if (v.auth == AwsAuth.ACCESS_KEY && secret == null && before.secretEnvelope() != null) {
          secret = open(id, before.secretEnvelope());
        }
        inv = discover(v, secret);
      }
      if (inv != null && !keepsCost(id, old, inv, v.settings)) {
        checkCost(inv, v.settings);
      }
    }
    Row row =
        new Row(
            id,
            v.name,
            v.enabled,
            v.auth.key(),
            v.accessKeyId,
            envelope,
            v.roleArn,
            v.externalId,
            settingsJson(v.settings),
            before.createdAt(),
            clock.instant(),
            userId);
    try {
      if (!repository.update(row)) {
        throw new ApiException(ErrorCode.NOT_FOUND);
      }
    } catch (AwsAccountRepository.Conflict e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS).detail("name", "taken");
    }
    refresh(id);
    View after = get(id);
    Map<String, Object> afterFields = fields(after.account());
    if (v.secret != null) {
      afterFields.put("secret_changed", true);
    }
    audit.record(
        AuditEvent.AWS_ACCOUNT_UPDATED,
        actor,
        target(after.account()),
        AuditResult.success(),
        fields(old),
        afterFields);
    return after;
  }

  /** Deletes a connection and its encrypted secret. */
  public void delete(UUID id, Actor actor) {
    AwsAccount old = account(row(id));
    if (!repository.delete(id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    refresh(null);
    audit.record(
        AuditEvent.AWS_ACCOUNT_DELETED,
        actor,
        target(old),
        AuditResult.success(),
        fields(old),
        null);
  }

  /**
   * Tests a connection with values that may not be saved: the caller identity, then per region the
   * EC2 instances of the filter and the MSK clusters with their brokers and lag pairs; the monthly
   * estimate of what was found. With {@code savedId}, an empty secret uses the stored one.
   */
  public TestResult test(Command c, @Nullable UUID savedId, Actor actor) {
    Row saved = savedId == null ? null : row(savedId);
    Valid v = validate(c, saved);
    if (!tests.tryAcquire()) {
      throw new ApiException(ErrorCode.RATE_LIMITED).detail("test", "busy");
    }
    try {
      String secret = v.secret;
      if (v.auth == AwsAuth.ACCESS_KEY && secret == null && saved != null) {
        String env = saved.secretEnvelope();
        if (env == null) {
          throw new ApiException(ErrorCode.INVALID_REQUEST).detail("secret_access_key", "required");
        }
        secret = open(saved.id(), env);
      }
      TestResult result = runTest(v, secret);
      audit.record(
          AuditEvent.AWS_ACCOUNT_TESTED,
          actor,
          saved == null
              ? new Target("aws_account", null, v.name)
              : new Target("aws_account", saved.id().toString(), saved.name()),
          result.ok() ? AuditResult.success() : AuditResult.failure(testReason(result)),
          null,
          Map.of("regions", v.settings.regions(), "ok", result.ok()));
      return result;
    } finally {
      tests.release();
    }
  }

  /** Tests a saved connection with its stored values. */
  public TestResult testSaved(UUID id, Actor actor) {
    AwsAccount a = account(row(id));
    AwsAccount.Settings st = a.settings();
    Command c =
        new Command(
            a.name(),
            a.enabled(),
            a.auth().key(),
            a.accessKeyId(),
            null,
            a.roleArn(),
            a.externalId(),
            st.regions(),
            List.copyOf(st.services()),
            st.ec2TagFilters(),
            st.envTag(),
            st.teamTag(),
            st.nameTag(),
            st.flowWatchClusters(),
            st.statusIntervalSeconds(),
            st.cloudWatchIntervalSeconds(),
            st.monthlyCostLimitUsd());
    return test(c, id, actor);
  }

  /**
   * The discovery of a save (docs/27 section 3.1.5): what the test would find, every cluster up to
   * {@value #SAVE_CLUSTERS} per region; null when a step failed (the save goes on, the runner
   * checks the cap before it requests anything billable).
   */
  private AwsCost.@Nullable Inventory discover(Valid v, @Nullable String secret) {
    try {
      TestResult r = runTest(v, secret, SAVE_CLUSTERS);
      if (r.ok()) {
        return r.inventory();
      }
      LOG.info(
          "The discovery for the cost cap of an AWS account connection failed ({}); it is saved"
              + " and collects nothing billable until the runner has checked its estimate",
          testReason(r));
    } catch (RuntimeException e) {
      LOG.info(
          "The discovery for the cost cap of an AWS account connection failed ({}); it is saved"
              + " and collects nothing billable until the runner has checked its estimate",
          e.getClass().getSimpleName());
    }
    return null;
  }

  private TestResult runTest(Valid v, @Nullable String secret) {
    return runTest(v, secret, TEST_CLUSTERS);
  }

  private TestResult runTest(Valid v, @Nullable String secret, int maxClusters) {
    List<TestStep> steps = new ArrayList<>();
    AwsCost.Inventory total = AwsCost.Inventory.EMPTY;
    String awsAccount = null;
    boolean ok = true;
    for (String region : v.settings.regions()) {
      Access access =
          new Access(
              region,
              v.auth,
              v.auth == AwsAuth.ACCESS_KEY ? v.accessKeyId : null,
              v.auth == AwsAuth.ACCESS_KEY ? secret : null,
              v.roleArn,
              v.externalId);
      try (AwsAccountGateway g = factory.open(access)) {
        try {
          awsAccount = g.callerIdentity().account();
          steps.add(step(region, "sts", null, null, Map.of()));
        } catch (AwsFailure f) {
          steps.add(step(region, "sts", f, "sts:GetCallerIdentity", Map.of()));
          ok = false;
          continue;
        }
        if (v.settings.has(AwsAccount.EC2)) {
          String permission = "ec2:DescribeInstances";
          try {
            List<Ec2Instance> instances = g.describeInstances(v.settings.ec2TagFilters());
            int running = 0;
            int burstable = 0;
            for (Ec2Instance i : instances) {
              if ("running".equals(i.state())) {
                running++;
                if (AwsCost.burstable(i.instanceType())) {
                  burstable++;
                }
              }
            }
            permission = "ec2:DescribeInstanceStatus";
            g.describeInstanceStatus();
            total = total.plus(new AwsCost.Inventory(running, burstable, 0, 0, 0));
            steps.add(
                step(
                    region,
                    AwsAccount.EC2,
                    null,
                    null,
                    Map.of("instances", instances.size(), "running", running)));
          } catch (AwsFailure f) {
            steps.add(step(region, AwsAccount.EC2, f, permission, Map.of()));
            ok = false;
          }
        }
        if (v.settings.has(AwsAccount.MSK)) {
          String permission = "kafka:ListClustersV2";
          try {
            List<MskCluster> clusters = g.listClusters();
            int provisioned = 0;
            int serverless = 0;
            int brokers = 0;
            int pairs = 0;
            for (MskCluster cl : clusters) {
              if (!cl.provisioned()) {
                serverless++;
                continue;
              }
              provisioned++;
              if (provisioned > maxClusters) {
                continue;
              }
              permission = "kafka:ListNodes";
              brokers += g.listNodes(cl.arn()).size();
              permission = "cloudwatch:ListMetrics";
              pairs +=
                  g.listMetrics(
                          "AWS/Kafka", "EstimatedMaxTimeLag", Map.of("Cluster Name", cl.name()))
                      .size();
            }
            total = total.plus(new AwsCost.Inventory(0, 0, provisioned, brokers, pairs));
            steps.add(
                step(
                    region,
                    AwsAccount.MSK,
                    null,
                    null,
                    Map.of(
                        "clusters", provisioned,
                        "serverless_unsupported", serverless,
                        "brokers", brokers,
                        "consumer_lag_pairs", pairs)));
          } catch (AwsFailure f) {
            steps.add(step(region, AwsAccount.MSK, f, permission, Map.of()));
            ok = false;
          }
        }
      } catch (AwsFailure f) {
        steps.add(step(region, "sts", f, null, Map.of()));
        ok = false;
      }
    }
    double estimate = AwsCost.monthlyUsd(total, v.settings.cloudWatchIntervalSeconds());
    return new TestResult(ok, awsAccount, steps, total, estimate, v.settings.monthlyCostLimitUsd());
  }

  private static TestStep step(
      String region,
      String service,
      @Nullable AwsFailure f,
      @Nullable String permission,
      Map<String, Integer> found) {
    if (f == null) {
      return new TestStep(region, service, "ok", null, null, null, null, found);
    }
    return new TestStep(
        region,
        service,
        AwsReasons.status(f.reason()).name().toLowerCase(Locale.ROOT),
        f.reason(),
        AwsAccountRules.hint(f.reason(), permission),
        f.detail(),
        permission,
        found);
  }

  private static String testReason(TestResult r) {
    Set<String> reasons = new LinkedHashSet<>();
    for (TestStep s : r.steps()) {
      if (s.reason() != null) {
        reasons.add(s.service() + ":" + s.reason());
      }
    }
    return String.join(",", reasons);
  }

  // --- validation
  // ---------------------------------------------------------------------------------

  /** A validated command. */
  private record Valid(
      String name,
      boolean enabled,
      AwsAuth auth,
      @Nullable String accessKeyId,
      @Sensitive @Nullable String secret,
      @Nullable String roleArn,
      @Nullable String externalId,
      AwsAccount.Settings settings) {
    @Override
    public String toString() {
      return "Valid[" + name + "]";
    }
  }

  private Valid validate(Command c, @Nullable Row before) {
    try {
      String name = AwsAccountRules.name(c.name());
      AwsAuth auth = io.argos.server.integrations.aws.AwsRules.auth(c.auth());
      List<String> regions = AwsAccountRules.regions(c.regions());
      Set<String> services = AwsAccountRules.services(c.services());
      String keyId = null;
      String secret = null;
      if (auth == AwsAuth.ACCESS_KEY) {
        keyId = AwsAccountRules.accessKeyId(c.accessKeyId());
        boolean keep =
            before != null
                && before.secretEnvelope() != null
                && keyId.equals(before.accessKeyId())
                && (c.secretAccessKey() == null || c.secretAccessKey().isEmpty());
        if (!keep) {
          secret = AwsAccountRules.secretAccessKey(c.secretAccessKey());
        }
      }
      String role = AwsAccountRules.roleArn(c.roleArn(), regions);
      String external = AwsAccountRules.externalId(c.externalId(), role);
      AwsAccount.Settings settings =
          new AwsAccount.Settings(
              regions,
              services,
              AwsAccountRules.tagFilters(c.ec2TagFilters()),
              AwsAccountRules.mappedTag(c.envTag(), "env_tag"),
              AwsAccountRules.mappedTag(c.teamTag(), "team_tag"),
              AwsAccountRules.mappedTag(c.nameTag(), "name_tag"),
              AwsAccountRules.flowWatch(c.flowWatchClusters()),
              AwsAccountRules.interval(
                  c.statusIntervalSeconds(),
                  AwsAccount.DEFAULT_STATUS_INTERVAL,
                  "status_interval_seconds"),
              AwsAccountRules.interval(
                  c.cloudWatchIntervalSeconds(),
                  AwsAccount.DEFAULT_CLOUDWATCH_INTERVAL,
                  "cloudwatch_interval_seconds"),
              AwsAccountRules.costLimit(c.monthlyCostLimitUsd()));
      return new Valid(
          name, c.enabled() == null || c.enabled(), auth, keyId, secret, role, external, settings);
    } catch (Invalid e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(e.field(), e.code());
    }
  }

  /**
   * Whether a save of an enabled connection neither raises its monthly estimate nor lowers its cap:
   * then it is accepted even when what the runner found has grown past the cap since (the runner
   * trims to the cap, docs/27 section 3.1.5), so a trimmed connection can still be renamed or
   * narrowed.
   */
  private boolean keepsCost(
      UUID id, AwsAccount old, AwsCost.Inventory inv, AwsAccount.Settings next) {
    if (!old.enabled() || next.monthlyCostLimitUsd() < old.settings().monthlyCostLimitUsd()) {
      return false;
    }
    AwsCost.Inventory before = knownInventory(id, old.settings());
    return before != null
        && AwsCost.monthlyMetrics(inv, next.cloudWatchIntervalSeconds())
            <= AwsCost.monthlyMetrics(before, old.settings().cloudWatchIntervalSeconds());
  }

  private static void checkCost(AwsCost.Inventory inv, AwsAccount.Settings s) {
    double estimate = AwsCost.monthlyUsd(inv, s.cloudWatchIntervalSeconds());
    // The runner's rule (docs/27 3.1.5): more metrics than the cap pays for would be trimmed.
    if (inv.metricsPerPoll()
        > AwsCost.maxMetricsPerPoll(s.monthlyCostLimitUsd(), s.cloudWatchIntervalSeconds())) {
      throw new ApiException(ErrorCode.COST_LIMIT)
          .detail(
              "cloudwatch_interval_seconds",
              String.format(
                  Locale.ROOT,
                  "estimate_usd:%.2f>limit_usd:%.2f",
                  estimate,
                  s.monthlyCostLimitUsd()));
    }
  }

  // --- mapping
  // ------------------------------------------------------------------------------------

  private Row row(UUID id) {
    return repository.find(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private View view(Row r) {
    AwsAccount a = account(r);
    AwsAccountRunner run = runner.get();
    List<AwsAccountRunner.RegionStatus> status = run == null ? List.of() : run.status(a.id());
    AwsCost.Inventory inv = run == null ? AwsCost.Inventory.EMPTY : run.inventory(a.id());
    AwsAccountRunner.CostPlan cost =
        run == null
            ? new AwsAccountRunner.CostPlan(
                AwsAccountRunner.COST_PENDING,
                0,
                0,
                a.settings().monthlyCostLimitUsd(),
                0,
                0,
                0,
                null)
            : run.costPlan(a.id());
    return new View(
        a,
        r.createdAt(),
        status,
        inv,
        AwsCost.monthlyUsd(inv, a.settings().cloudWatchIntervalSeconds()),
        cost);
  }

  /** What the runner found for these settings, or null when it does not know all of it. */
  private AwsCost.@Nullable Inventory knownInventory(UUID id, AwsAccount.Settings settings) {
    AwsAccountRunner run = runner.get();
    return run == null ? null : run.discovered(id, settings).orElse(null);
  }

  private void refresh(@Nullable UUID id) {
    AwsAccountRunner run = runner.get();
    if (run != null) {
      try {
        run.refresh(id);
      } catch (RuntimeException e) {
        LOG.debug("AWS account runner refresh failed: {}", e.getClass().getSimpleName());
      }
    }
  }

  static AwsAccount account(Row r) {
    JsonNode s = JSON.readTree(r.settingsJson());
    List<String> regions = strings(s.path("regions"));
    Set<String> services = new LinkedHashSet<>(strings(s.path("services")));
    Map<String, String> filters = new LinkedHashMap<>();
    JsonNode f = s.path("ec2_tag_filters");
    if (f.isObject()) {
      for (Map.Entry<String, JsonNode> e : f.properties()) {
        filters.put(e.getKey(), e.getValue().asString());
      }
    }
    AwsAccount.Settings settings =
        new AwsAccount.Settings(
            regions,
            services,
            filters,
            text(s, "env_tag"),
            text(s, "team_tag"),
            text(s, "name_tag"),
            strings(s.path("flow_watch_clusters")),
            s.path("status_interval_seconds").asInt(AwsAccount.DEFAULT_STATUS_INTERVAL),
            s.path("cloudwatch_interval_seconds").asInt(AwsAccount.DEFAULT_CLOUDWATCH_INTERVAL),
            s.path("monthly_cost_limit_usd").asDouble(AwsAccount.DEFAULT_MONTHLY_COST_LIMIT));
    return new AwsAccount(
        r.id(),
        r.name(),
        r.enabled(),
        AwsAuth.of(r.auth()).orElse(AwsAuth.INSTANCE_ROLE),
        r.accessKeyId(),
        r.secretEnvelope() != null,
        r.roleArn(),
        r.externalId(),
        settings,
        r.updatedAt());
  }

  static String settingsJson(AwsAccount.Settings s) {
    ObjectNode o = JSON.createObjectNode();
    ArrayNode regions = o.putArray("regions");
    s.regions().forEach(regions::add);
    ArrayNode services = o.putArray("services");
    AwsAccount.SERVICES.stream().filter(s::has).forEach(services::add);
    ObjectNode filters = o.putObject("ec2_tag_filters");
    s.ec2TagFilters().forEach(filters::put);
    putText(o, "env_tag", s.envTag());
    putText(o, "team_tag", s.teamTag());
    putText(o, "name_tag", s.nameTag());
    ArrayNode flow = o.putArray("flow_watch_clusters");
    s.flowWatchClusters().forEach(flow::add);
    o.put("status_interval_seconds", s.statusIntervalSeconds());
    o.put("cloudwatch_interval_seconds", s.cloudWatchIntervalSeconds());
    o.put("monthly_cost_limit_usd", s.monthlyCostLimitUsd());
    return o.toString();
  }

  private static void putText(ObjectNode o, String field, @Nullable String value) {
    if (value != null) {
      o.put(field, value);
    }
  }

  private static @Nullable String text(JsonNode n, String field) {
    JsonNode v = n.get(field);
    return v == null || v.isNull() ? null : v.asString();
  }

  private static List<String> strings(JsonNode n) {
    List<String> out = new ArrayList<>();
    if (n.isArray()) {
      n.forEach(x -> out.add(x.asString()));
    }
    return out;
  }

  private static Target target(AwsAccount a) {
    return new Target("aws_account", a.id().toString(), a.name());
  }

  /** The audited fields: never the secret (only whether one is stored). */
  static Map<String, Object> fields(AwsAccount a) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("name", a.name());
    m.put("enabled", a.enabled());
    m.put("auth", a.auth().key());
    m.put("access_key_id", io.argos.server.integrations.aws.AwsRules.maskKeyId(a.accessKeyId()));
    m.put("secret_stored", a.secretStored());
    m.put("role_arn", a.roleArn());
    m.put("regions", a.settings().regions());
    m.put("services", List.copyOf(a.settings().services()));
    m.put("ec2_tag_filter_keys", List.copyOf(a.settings().ec2TagFilters().keySet()));
    m.put("env_tag", a.settings().envTag());
    m.put("team_tag", a.settings().teamTag());
    m.put("name_tag", a.settings().nameTag());
    m.put("flow_watch_clusters", a.settings().flowWatchClusters().size());
    m.put("status_interval_seconds", a.settings().statusIntervalSeconds());
    m.put("cloudwatch_interval_seconds", a.settings().cloudWatchIntervalSeconds());
    m.put("monthly_cost_limit_usd", a.settings().monthlyCostLimitUsd());
    return m;
  }

  // --- secrets
  // ------------------------------------------------------------------------------------

  private String seal(UUID id, @Sensitive @Nullable String secret) {
    if (secret == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("secret_access_key", "required");
    }
    if (!cipher.available()) {
      throw new SecretUnavailableException("no_master_key");
    }
    return SecretField.AWS_ACCOUNT_SECRET_KEY.encryptString(cipher, secret, id.toString());
  }

  private String open(UUID id, String envelope) {
    return SecretField.AWS_ACCOUNT_SECRET_KEY.decryptString(cipher, envelope, id.toString());
  }
}
