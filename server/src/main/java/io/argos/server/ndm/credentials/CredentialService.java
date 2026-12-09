/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.credentials;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.Sensitive;
import io.argos.server.integrations.spi.snmp.AddressRange;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.secrets.EnvelopeCipher;
import io.argos.server.secrets.SecretField;
import io.argos.server.secrets.SecretUnavailableException;
import io.argos.server.storage.postgres.ndm.NdmCredentialRepository;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * SNMP credentials (docs/24 section 3.3, SEC-120): validation, master key envelopes, write-only
 * secrets, scope rules and automatic selection. A secret never leaves this class except as a {@link
 * SnmpCredential} handed to the SNMP engine (whose {@code toString()} masks it).
 */
@Service
public class CredentialService {

  /** Credentials at most. */
  public static final int MAX_CREDENTIALS = 200;

  /** Scope ranges of one credential at most. */
  public static final int MAX_SCOPE = 32;

  /** Credentials automatic selection tries for one device at most. */
  public static final int MAX_AUTO = 5;

  /** Shortest v3 passphrase (RFC 3414 section 11.2). */
  public static final int MIN_PASSPHRASE = 8;

  /** Longest community or passphrase. */
  public static final int MAX_SECRET = 128;

  /**
   * A create or update request. Secrets are write-only: on update, null keeps the stored one.
   *
   * @param name display name
   * @param version {@code v2c} or {@code v3}
   * @param usage {@code poll}, {@code trap} or both
   * @param community v2c community
   * @param user v3 user
   * @param authProtocol v3 authentication protocol name
   * @param authPassphrase v3 authentication passphrase
   * @param privProtocol v3 privacy protocol name, or null/empty for authNoPriv
   * @param privPassphrase v3 privacy passphrase
   * @param contextName v3 context
   * @param scope CIDR ranges
   * @param priority selection order
   */
  public record Command(
      @Nullable String name,
      @Nullable String version,
      @Nullable List<String> usage,
      @Sensitive @Nullable String community,
      @Nullable String user,
      @Nullable String authProtocol,
      @Sensitive @Nullable String authPassphrase,
      @Nullable String privProtocol,
      @Sensitive @Nullable String privPassphrase,
      @Nullable String contextName,
      @Nullable List<String> scope,
      @Nullable Integer priority) {

    /** Never the secrets. */
    @Override
    public String toString() {
      return "Command[name=" + name + ", version=" + version + "]";
    }
  }

  /**
   * What the API shows of a credential.
   *
   * @param credential the stored credential (envelopes are not shown)
   * @param warnings {@code v2c_plaintext}, {@code weak_auth}, {@code weak_privacy}, {@code
   *     v3_no_privacy}
   * @param devices devices that pin it
   */
  public record View(StoredCredential credential, List<String> warnings, int devices) {}

  private final NdmCredentialRepository repository;
  private final EnvelopeCipher cipher;
  private final AuditService audit;
  private final Clock clock;
  private final AtomicLong generation = new AtomicLong();

  public CredentialService(
      NdmCredentialRepository repository, EnvelopeCipher cipher, AuditService audit, Clock clock) {
    this.repository = repository;
    this.cipher = cipher;
    this.audit = audit;
    this.clock = clock;
  }

  /** Increases on every change (the trap listener and the runner reload). */
  public long generation() {
    return generation.get();
  }

  /** Every credential. */
  public List<View> list() {
    List<View> out = new ArrayList<>();
    for (StoredCredential c : repository.list()) {
      out.add(new View(c, warnings(c), repository.devicesUsing(c.id())));
    }
    return out;
  }

  /** One credential. */
  public View get(UUID id) {
    StoredCredential c = find(id);
    return new View(c, warnings(c), repository.devicesUsing(id));
  }

  /** The stored credential, or 404. */
  public StoredCredential find(UUID id) {
    return repository
        .find(id)
        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such credential"));
  }

  /** Creates a credential. */
  public View create(Command c, Actor actor, @Nullable UUID userId) {
    if (repository.count() >= MAX_CREDENTIALS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 200 SNMP credentials")
          .detail("credentials", "max_" + MAX_CREDENTIALS);
    }
    requireCipher();
    UUID id = UUID.randomUUID();
    StoredCredential stored = build(id, c, null);
    try {
      repository.insert(stored, userId);
    } catch (NdmCredentialRepository.DuplicateName e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS, "The name is taken")
          .detail("name", "duplicate");
    }
    generation.incrementAndGet();
    View v = get(id);
    audit.record(
        AuditEvent.NDM_CREDENTIAL_CREATED,
        actor,
        target(stored),
        AuditResult.success(),
        null,
        fields(stored));
    return v;
  }

  /**
   * Updates a credential; a wider scope needs the secrets again (docs/24 section 3.3), a narrower
   * one does not.
   */
  public View update(UUID id, Command c, Actor actor, @Nullable UUID userId) {
    StoredCredential before = find(id);
    requireCipher();
    StoredCredential after = build(id, c, before);
    boolean secretsGiven =
        after.version() == SnmpVersion.V2C
            ? c.community() != null
            : c.authPassphrase() != null
                && (after.privProtocol() == null || c.privPassphrase() != null);
    if (!covers(before.scope(), after.scope()) && !secretsGiven) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "A wider scope needs the secrets again")
          .detail("scope", "secret_required_for_wider_scope");
    }
    try {
      repository.update(after, userId);
    } catch (NdmCredentialRepository.DuplicateName e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS, "The name is taken")
          .detail("name", "duplicate");
    }
    generation.incrementAndGet();
    Map<String, Object> b = fields(before);
    Map<String, Object> a = fields(after);
    a.put("community_changed", c.community() != null);
    a.put("auth_passphrase_changed", c.authPassphrase() != null);
    a.put("priv_passphrase_changed", c.privPassphrase() != null);
    audit.record(
        AuditEvent.NDM_CREDENTIAL_UPDATED, actor, target(after), AuditResult.success(), b, a);
    return get(id);
  }

  /** Deletes a credential no device pins. */
  public void delete(UUID id, Actor actor) {
    StoredCredential c = find(id);
    int devices = repository.devicesUsing(id);
    if (devices > 0) {
      throw new ApiException(ErrorCode.INVALID_STATE, "Devices use this credential")
          .detail("devices", Integer.toString(devices));
    }
    repository.delete(id);
    generation.incrementAndGet();
    audit.record(
        AuditEvent.NDM_CREDENTIAL_DELETED,
        actor,
        target(c),
        AuditResult.success(),
        fields(c),
        null);
  }

  // --- decryption and selection ---

  /**
   * The decrypted credential (the caller destroys it after use).
   *
   * @throws SecretUnavailableException when a secret cannot be decrypted (409 secret_unavailable)
   */
  public SnmpCredential open(StoredCredential c) {
    String row = c.id().toString();
    SecretBytes community = null;
    SecretBytes auth = null;
    SecretBytes priv = null;
    if (c.communityEnvelope() != null) {
      community = decrypt(SecretField.NDM_COMMUNITY, c.communityEnvelope(), row);
    }
    if (c.authEnvelope() != null) {
      auth = decrypt(SecretField.NDM_AUTH_KEY, c.authEnvelope(), row);
    }
    if (c.privEnvelope() != null) {
      priv = decrypt(SecretField.NDM_PRIV_KEY, c.privEnvelope(), row);
    }
    return new SnmpCredential(
        c.id(),
        c.name(),
        c.version(),
        c.usagePoll(),
        c.usageTrap(),
        c.scope(),
        community,
        c.user(),
        c.authProtocol(),
        auth,
        c.privProtocol(),
        priv,
        c.contextName(),
        c.priority());
  }

  private SecretBytes decrypt(SecretField field, String envelope, String row) {
    byte[] plain = field.decrypt(cipher, envelope, row);
    try {
      return SecretBytes.of(plain);
    } finally {
      java.util.Arrays.fill(plain, (byte) 0);
    }
  }

  /**
   * The credentials to try for a device, in order (docs/24 section 3.3): the pinned one, or the
   * polling credentials whose scope contains the address, the learnt one first, then by priority,
   * at most {@link #MAX_AUTO}. A pinned credential out of scope is returned in {@link
   * Candidates#outOfScope()} and never sent.
   */
  public Candidates candidates(
      InetAddress address,
      @Nullable UUID pinned,
      @Nullable UUID learnt,
      List<StoredCredential> all) {
    if (pinned != null) {
      for (StoredCredential c : all) {
        if (c.id().equals(pinned)) {
          return inScope(c, address)
              ? new Candidates(List.of(c), false)
              : new Candidates(List.of(), true);
        }
      }
      return new Candidates(List.of(), false);
    }
    List<StoredCredential> out = new ArrayList<>();
    if (learnt != null) {
      for (StoredCredential c : all) {
        if (c.id().equals(learnt) && c.usagePoll() && inScope(c, address)) {
          out.add(c);
        }
      }
    }
    List<StoredCredential> sorted = new ArrayList<>(all);
    sorted.sort((a, b) -> Integer.compare(a.priority(), b.priority()));
    for (StoredCredential c : sorted) {
      if (out.size() >= MAX_AUTO) {
        break;
      }
      if (c.usagePoll() && inScope(c, address) && !out.contains(c)) {
        out.add(c);
      }
    }
    return new Candidates(out, false);
  }

  /**
   * The credentials a device may try.
   *
   * @param list in order
   * @param outOfScope the pinned credential exists but its scope does not contain the address
   */
  public record Candidates(List<StoredCredential> list, boolean outOfScope) {}

  /** The stored credentials (cheap; the runner reads them once per reload). */
  public List<StoredCredential> all() {
    return repository.list();
  }

  /** Whether {@code address} is in the credential's scope. */
  public static boolean inScope(StoredCredential c, InetAddress address) {
    for (AddressRange r : c.scope()) {
      if (r.contains(address)) {
        return true;
      }
    }
    return false;
  }

  // --- validation ---

  private StoredCredential build(UUID id, Command c, @Nullable StoredCredential before) {
    String name = trim(c.name());
    if (name == null && before != null) {
      name = before.name();
    }
    if (name == null || name.isEmpty() || name.length() > 64 || hasControl(name)) {
      throw invalid("name", "length");
    }
    SnmpVersion version;
    try {
      version =
          c.version() == null && before != null ? before.version() : SnmpVersion.of(c.version());
    } catch (IllegalArgumentException e) {
      throw invalid("version", "unknown");
    }
    if (!version.polls()) {
      throw invalid("version", "v1_not_supported");
    }
    boolean poll;
    boolean trap;
    if (c.usage() == null && before != null) {
      poll = before.usagePoll();
      trap = before.usageTrap();
    } else {
      List<String> usage = c.usage() == null ? List.of("poll") : c.usage();
      poll = usage.contains("poll");
      trap = usage.contains("trap");
      boolean unknown = usage.stream().anyMatch(u -> !"poll".equals(u) && !"trap".equals(u));
      if ((!poll && !trap) || unknown) {
        throw invalid("usage", "poll_or_trap");
      }
    }
    List<AddressRange> scope = new ArrayList<>();
    List<String> scopeText = c.scope();
    if (scopeText == null && before != null) {
      scope.addAll(before.scope());
    } else {
      if (scopeText == null || scopeText.isEmpty()) {
        throw invalid("scope", "required");
      }
      if (scopeText.size() > MAX_SCOPE) {
        throw invalid("scope", "max_" + MAX_SCOPE);
      }
      for (String s : scopeText) {
        try {
          scope.add(AddressRange.parse(s));
        } catch (IllegalArgumentException e) {
          throw invalid("scope", "not_a_cidr");
        }
      }
    }
    int priority = c.priority() != null ? c.priority() : before != null ? before.priority() : 100;
    if (priority < 0 || priority > 10_000) {
      throw invalid("priority", "range");
    }
    String row = id.toString();
    Instant now = clock.instant();
    Instant created = before == null ? now : before.createdAt();
    if (version == SnmpVersion.V2C) {
      String envelope =
          before != null && before.version() == SnmpVersion.V2C ? before.communityEnvelope() : null;
      if (c.community() != null) {
        envelope = seal(SecretField.NDM_COMMUNITY, secret("community", c.community(), 1), row);
      }
      if (envelope == null) {
        throw invalid("community", "required");
      }
      return new StoredCredential(
          id, name, version, poll, trap, envelope, null, null, null, null, null, null, scope,
          priority, created, now);
    }
    String user = c.user() != null ? trim(c.user()) : before == null ? null : before.user();
    if (user == null || user.isEmpty() || user.length() > 32 || hasControl(user)) {
      throw invalid("user", "length");
    }
    AuthProtocol auth;
    if (c.authProtocol() == null && before != null && before.authProtocol() != null) {
      auth = before.authProtocol();
    } else {
      if (c.authProtocol() == null || c.authProtocol().isBlank()) {
        // docs/24 section 3.2: no silent fall-back; noAuthNoPriv is not supported.
        throw invalid("auth_protocol", "required");
      }
      try {
        auth = AuthProtocol.of(c.authProtocol());
      } catch (IllegalArgumentException e) {
        throw invalid("auth_protocol", "unknown");
      }
    }
    String authEnvelope =
        before != null && before.version() == SnmpVersion.V3 ? before.authEnvelope() : null;
    if (c.authPassphrase() != null) {
      authEnvelope =
          seal(
              SecretField.NDM_AUTH_KEY,
              secret("auth_passphrase", c.authPassphrase(), MIN_PASSPHRASE),
              row);
    }
    if (authEnvelope == null) {
      throw invalid("auth_passphrase", "required");
    }
    PrivProtocol priv;
    if (c.privProtocol() == null && before != null) {
      priv = before.privProtocol();
    } else if (c.privProtocol() == null || c.privProtocol().isBlank()) {
      priv = null;
    } else {
      try {
        priv = PrivProtocol.of(c.privProtocol());
      } catch (IllegalArgumentException e) {
        // aes192, aes256 and 3des are refused: the key extension must be explicit.
        throw invalid("priv_protocol", "unknown");
      }
    }
    String privEnvelope = null;
    if (priv != null) {
      privEnvelope = before != null && before.privProtocol() != null ? before.privEnvelope() : null;
      if (c.privPassphrase() != null) {
        privEnvelope =
            seal(
                SecretField.NDM_PRIV_KEY,
                secret("priv_passphrase", c.privPassphrase(), MIN_PASSPHRASE),
                row);
      }
      if (privEnvelope == null) {
        throw invalid("priv_passphrase", "required");
      }
    }
    String context =
        c.contextName() != null
            ? trim(c.contextName())
            : before == null ? null : before.contextName();
    if (context != null && (context.length() > 32 || hasControl(context))) {
      throw invalid("context_name", "length");
    }
    if (context != null && context.isEmpty()) {
      context = null;
    }
    return new StoredCredential(
        id,
        name,
        version,
        poll,
        trap,
        null,
        user,
        auth,
        authEnvelope,
        priv,
        privEnvelope,
        context,
        scope,
        priority,
        created,
        now);
  }

  private static String secret(String field, String value, int min) {
    if (value.length() < min || value.length() > MAX_SECRET || hasControl(value)) {
      throw invalid(field, "length");
    }
    return value;
  }

  private String seal(SecretField field, @Sensitive String value, String row) {
    byte[] plain = value.getBytes(StandardCharsets.UTF_8);
    try {
      return field.encrypt(cipher, plain, row);
    } finally {
      java.util.Arrays.fill(plain, (byte) 0);
    }
  }

  private void requireCipher() {
    if (!cipher.available()) {
      throw new SecretUnavailableException("no_master_key");
    }
  }

  /** Warnings of a credential (docs/24 sections 3.1, 3.2). */
  public static List<String> warnings(StoredCredential c) {
    List<String> out = new ArrayList<>();
    if (c.version() == SnmpVersion.V2C) {
      out.add("v2c_plaintext");
      return out;
    }
    if (c.authProtocol() != null && c.authProtocol().weak()) {
      out.add("weak_auth");
    }
    if (c.privProtocol() == null) {
      out.add("v3_no_privacy");
    } else if (c.privProtocol().weak()) {
      out.add("weak_privacy");
    }
    return out;
  }

  /** Whether every range of {@code after} lies inside a range of {@code before}. */
  static boolean covers(List<AddressRange> before, List<AddressRange> after) {
    for (AddressRange a : after) {
      boolean covered = false;
      for (AddressRange b : before) {
        if (b.covers(a)) {
          covered = true;
          break;
        }
      }
      if (!covered) {
        return false;
      }
    }
    return true;
  }

  /** The audited fields (never a secret). */
  static Map<String, Object> fields(StoredCredential c) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("name", c.name());
    m.put("version", c.version().key());
    List<String> usage = new ArrayList<>();
    if (c.usagePoll()) {
      usage.add("poll");
    }
    if (c.usageTrap()) {
      usage.add("trap");
    }
    m.put("usage", usage);
    m.put("user", c.user());
    m.put("auth_protocol", c.authProtocol() == null ? null : c.authProtocol().key());
    m.put("priv_protocol", c.privProtocol() == null ? null : c.privProtocol().key());
    m.put("context_name", c.contextName());
    m.put("scope", c.scope().stream().map(AddressRange::toString).toList());
    m.put("priority", c.priority());
    m.put("community_set", c.communityEnvelope() != null);
    m.put("auth_passphrase_set", c.authEnvelope() != null);
    m.put("priv_passphrase_set", c.privEnvelope() != null);
    return m;
  }

  private static Target target(StoredCredential c) {
    return new Target("ndm_credential", c.id().toString(), c.name());
  }

  private static ApiException invalid(String field, String reason) {
    return new ApiException(ErrorCode.INVALID_REQUEST, "Invalid SNMP credential")
        .detail(field, reason);
  }

  private static @Nullable String trim(@Nullable String s) {
    return s == null ? null : s.strip();
  }

  private static boolean hasControl(String s) {
    for (int i = 0; i < s.length(); i++) {
      if (Character.isISOControl(s.charAt(i))) {
        return true;
      }
    }
    return false;
  }
}
