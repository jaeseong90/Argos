/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpException;
import io.argos.server.integrations.spi.snmp.SnmpTable;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.poll.DeviceSession;
import io.argos.server.ndm.poll.DeviceTarget;
import io.argos.server.ndm.poll.RequestPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.snmp4j.CommunityTarget;
import org.snmp4j.DirectUserTarget;
import org.snmp4j.PDU;
import org.snmp4j.ScopedPDU;
import org.snmp4j.Target;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.security.SecurityLevel;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.VariableBinding;

/**
 * One item run's session on one device (docs/24 sections 3.4, 3.6, 5.3). Not thread-safe; the
 * device-wide rules (one outstanding PDU, rate, shape) live in the transport.
 */
final class Snmp4jSession implements DeviceSession {

  /** Below this much time left a request is not started. */
  static final long MIN_WAIT_MILLIS = 20;

  private enum Kind {
    GET,
    GETNEXT,
    GETBULK
  }

  private final Snmp4jTransport engine;
  private final DeviceTarget device;
  private final Instant deadline;
  private final RequestPolicy policy;
  private final DeviceShape shape;
  private final PollingSocket socket;
  private final UdpAddress address;
  private final Semaphore lock;
  private final Clock clock;
  private int requests;
  private int varBinds;
  private int timeouts;
  private @Nullable String engineIdHex;
  private long engineBoots = -1;
  private @Nullable Target<UdpAddress> target;
  private boolean rediscovered;
  private boolean discoveredHere;
  private boolean budgetExceeded;

  Snmp4jSession(
      Snmp4jTransport engine, DeviceTarget device, Instant deadline, RequestPolicy policy) {
    this.engine = engine;
    this.device = device;
    this.deadline = deadline;
    this.policy = policy;
    this.shape = engine.shape(device.deviceId());
    this.socket = engine.socket(device.deviceId());
    this.address = new UdpAddress(device.address(), device.port());
    this.lock = engine.lock(address);
    this.clock = engine.settings().clock();
  }

  // --- DeviceSession ---

  @Override
  public SnmpVersion version() {
    return device.credential().version();
  }

  @Override
  public @Nullable String engineIdHex() {
    return engineIdHex;
  }

  @Override
  public long engineBoots() {
    return engineBoots;
  }

  @Override
  public int timeouts() {
    return timeouts;
  }

  @Override
  public boolean budgetExceeded() {
    return budgetExceeded;
  }

  @Override
  public int requests() {
    return requests;
  }

  @Override
  public int varBinds() {
    return varBinds;
  }

  @Override
  public int getBatch() {
    return shape.currentGetBatch();
  }

  @Override
  public int maxRepetitions() {
    return shape.currentMaxRepetitions();
  }

  // --- reads ---

  @Override
  public List<VarBind> get(List<Oid> oids) throws SnmpException {
    return batched(Kind.GET, oids);
  }

  @Override
  public List<VarBind> getNext(List<Oid> oids) throws SnmpException {
    return batched(Kind.GETNEXT, oids);
  }

  private List<VarBind> batched(Kind kind, List<Oid> oids) throws SnmpException {
    List<VarBind> out = new ArrayList<>(oids.size());
    int i = 0;
    boolean retriedBatch = false;
    while (i < oids.size()) {
      int batch = Math.max(1, shape.getBatch(clock.instant()));
      List<Oid> chunk = oids.subList(i, Math.min(oids.size(), i + batch));
      PDU resp;
      try {
        resp = send(kind, vbs(chunk), 0, 0);
      } catch (SnmpException e) {
        // docs/24 section 5.3: two batched timeouts in a row and a single GET that works -> halve.
        // Not for reachability (section 5.1: one GET with its retries; a device that stopped
        // answering must end the run as a timeout within the budget, section 5.5).
        if (policy.tunesGetBatch()
            && e.isTimeout()
            && chunk.size() > 1
            && shape.answeredRecently(clock.instant())) {
          int count = shape.batchTimedOut();
          if (count < 2 && !retriedBatch) {
            retriedBatch = true;
            continue;
          }
          send(kind, vbs(chunk.subList(0, 1)), 0, 0);
          shape.halveGet(chunk.size(), clock.instant());
          retriedBatch = false;
          continue;
        }
        throw e;
      }
      if (chunk.size() > 1) {
        shape.batchAnswered();
      }
      if (resp.getErrorStatus() == PDU.tooBig) {
        if (chunk.size() == 1) {
          throw new SnmpException(SnmpException.TOO_BIG, "The device cannot answer even one OID");
        }
        shape.halveGet(chunk.size(), clock.instant());
        continue;
      }
      if (resp.getErrorStatus() != PDU.noError) {
        if (chunk.size() == 1) {
          // One OID the device refuses (genErr, noAccess, noSuchName ...): no value for it.
          out.add(new VarBind(chunk.get(0), SnmpValue.noSuchObject()));
          i++;
          continue;
        }
        // A whole batch refused for one bad OID: ask one by one.
        for (Oid oid : chunk) {
          out.addAll(batchedSingle(kind, oid));
        }
        i += chunk.size();
        continue;
      }
      if (resp.size() != chunk.size()) {
        throw malformed();
      }
      for (int k = 0; k < resp.size(); k++) {
        VariableBinding vb = resp.get(k);
        out.add(
            kind == Kind.GET
                ? new VarBind(chunk.get(k), Snmp4jValues.toValue(vb.getVariable()))
                : Snmp4jValues.toVarBind(vb));
      }
      i += chunk.size();
    }
    return out;
  }

  private List<VarBind> batchedSingle(Kind kind, Oid oid) throws SnmpException {
    PDU resp = send(kind, vbs(List.of(oid)), 0, 0);
    if (resp.getErrorStatus() != PDU.noError || resp.size() != 1) {
      return List.of(new VarBind(oid, SnmpValue.noSuchObject()));
    }
    VariableBinding vb = resp.get(0);
    return List.of(
        kind == Kind.GET
            ? new VarBind(oid, Snmp4jValues.toValue(vb.getVariable()))
            : Snmp4jValues.toVarBind(vb));
  }

  @Override
  public List<VarBind> walk(Oid root, int limit) throws SnmpException {
    List<VarBind> out = new ArrayList<>();
    int max = Math.min(limit, capLeft());
    Oid cursor = root;
    while (out.size() < max) {
      int maxRep = Math.max(1, Math.min(shape.maxRepetitions(clock.instant()), max - out.size()));
      PDU resp;
      try {
        resp = send(Kind.GETBULK, vbs(List.of(cursor)), 0, maxRep);
      } catch (SnmpException e) {
        if (SnmpException.BUDGET.equals(e.reason())) {
          return out;
        }
        throw e;
      }
      if (resp.getErrorStatus() == PDU.tooBig) {
        if (maxRep == 1) {
          throw new SnmpException(SnmpException.TOO_BIG, "The device cannot answer one repetition");
        }
        shape.halveBulk(maxRep, clock.instant());
        continue;
      }
      if (resp.getErrorStatus() != PDU.noError) {
        throw snmpError(resp);
      }
      if (resp.size() == 0) {
        return out;
      }
      for (int k = 0; k < resp.size(); k++) {
        VariableBinding vb = resp.get(k);
        Oid oid = Snmp4jValues.fromOid(vb.getOid());
        if (vb.isException() || !oid.startsWith(root) || oid.size() == root.size()) {
          return out;
        }
        if (oid.compareTo(cursor) <= 0) {
          // A device that does not move forward (loop guard).
          return out;
        }
        out.add(new VarBind(oid, Snmp4jValues.toValue(vb.getVariable())));
        cursor = oid;
        if (out.size() >= max) {
          return out;
        }
      }
    }
    return out;
  }

  @Override
  public SnmpTable bulkTable(List<Oid> columns, int limit) throws SnmpException {
    int n = columns.size();
    if (n == 0) {
      return new SnmpTable(columns, List.of(), false);
    }
    Oid[] cursors = columns.toArray(new Oid[0]);
    boolean[] active = new boolean[n];
    Arrays.fill(active, true);
    List<VarBind> collected = new ArrayList<>();
    int max = Math.min(limit, capLeft());
    boolean truncated = false;
    while (true) {
      List<Integer> open = new ArrayList<>();
      for (int c = 0; c < n; c++) {
        if (active[c]) {
          open.add(c);
        }
      }
      if (open.isEmpty()) {
        break;
      }
      if (collected.size() >= max) {
        truncated = true;
        break;
      }
      int room = max - collected.size();
      int maxRep = Math.max(1, Math.min(shape.maxRepetitions(clock.instant()), room / open.size()));
      List<Oid> starts = new ArrayList<>(open.size());
      for (int c : open) {
        starts.add(cursors[c]);
      }
      PDU resp;
      try {
        resp = send(Kind.GETBULK, vbs(starts), 0, maxRep);
      } catch (SnmpException e) {
        if (SnmpException.BUDGET.equals(e.reason())) {
          truncated = true;
          break;
        }
        throw e;
      }
      if (resp.getErrorStatus() == PDU.tooBig) {
        if (maxRep == 1) {
          throw new SnmpException(SnmpException.TOO_BIG, "The device cannot answer one table row");
        }
        shape.halveBulk(maxRep, clock.instant());
        continue;
      }
      if (resp.getErrorStatus() != PDU.noError) {
        throw snmpError(resp);
      }
      boolean progress = false;
      for (int k = 0; k < resp.size(); k++) {
        int c = open.get(k % open.size());
        if (!active[c]) {
          continue;
        }
        VariableBinding vb = resp.get(k);
        Oid oid = Snmp4jValues.fromOid(vb.getOid());
        Oid column = columns.get(c);
        if (vb.isException()
            || !oid.startsWith(column)
            || oid.size() == column.size()
            || oid.compareTo(cursors[c]) <= 0) {
          active[c] = false;
          continue;
        }
        collected.add(new VarBind(oid, Snmp4jValues.toValue(vb.getVariable())));
        cursors[c] = oid;
        progress = true;
        if (collected.size() >= max) {
          break;
        }
      }
      if (!progress && resp.size() == 0) {
        break;
      }
    }
    return SnmpTable.fromVarBinds(columns, collected, truncated);
  }

  @Override
  public SnmpTable getRows(List<Oid> columns, List<Oid> indexes) throws SnmpException {
    List<Oid> oids = new ArrayList<>(columns.size() * indexes.size());
    for (Oid index : indexes) {
      for (Oid column : columns) {
        oids.add(column.append(index));
      }
    }
    return SnmpTable.fromVarBinds(columns, get(oids), false);
  }

  // --- requests ---

  private int capLeft() {
    return Math.max(0, policy.varBindCap() - varBinds);
  }

  private static List<VariableBinding> vbs(List<Oid> oids) {
    List<VariableBinding> out = new ArrayList<>(oids.size());
    for (Oid o : oids) {
      out.add(new VariableBinding(Snmp4jValues.toOid(o)));
    }
    return out;
  }

  private PDU send(Kind kind, List<VariableBinding> vbs, int nonRepeaters, int maxRepetitions)
      throws SnmpException {
    try {
      return sendWithinBudget(kind, vbs, nonRepeaters, maxRepetitions);
    } catch (SnmpException e) {
      if (SnmpException.BUDGET.equals(e.reason())) {
        budgetExceeded = true;
      }
      throw e;
    }
  }

  private PDU sendWithinBudget(
      Kind kind, List<VariableBinding> vbs, int nonRepeaters, int maxRepetitions)
      throws SnmpException {
    int attempts = 0;
    while (attempts <= policy.retries()) {
      attempts++;
      long left = Duration.between(clock.instant(), deadline).toMillis();
      if (left < MIN_WAIT_MILLIS) {
        throw Snmp4jTransport.budget();
      }
      Target<UdpAddress> t = target(left);
      if (t == null) {
        // v3 engine discovery got no answer: this attempt timed out.
        timeouts++;
        counter(kind, Result.TIMEOUT).incrementAndGet();
        continue;
      }
      left = Duration.between(clock.instant(), deadline).toMillis();
      if (left < MIN_WAIT_MILLIS) {
        throw Snmp4jTransport.budget();
      }
      t.setTimeout(Math.min(policy.timeout().toMillis(), left));
      t.setRetries(0);
      PDU pdu = newPdu(kind, vbs, nonRepeaters, maxRepetitions);
      engine.acquire(lock, shape, deadline);
      PollingSocket.Exchange ex;
      try {
        ex = socket.exchange(pdu, t);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw Snmp4jTransport.budget();
      } finally {
        lock.release();
      }
      requests++;
      PDU resp = ex.response();
      OID report = ex.report();
      if (resp != null && resp.getType() == PDU.REPORT) {
        report = resp.size() > 0 ? resp.get(0).getOid() : new OID();
      }
      if (report != null) {
        if (SnmpConstants.usmStatsUnknownEngineIDs.equals(report) && !rediscovered) {
          // docs/24 section 3.4: a new engine ID (the device was replaced); find it, localize
          // again.
          rediscovered = true;
          shape.engineIdHex(null);
          target = null;
          attempts--;
          continue;
        }
        counter(kind, Result.ERROR).incrementAndGet();
        throw usm(report);
      }
      if (resp == null) {
        timeouts++;
        counter(kind, Result.TIMEOUT).incrementAndGet();
        if (engineIdHex != null && !discoveredHere && !rediscovered) {
          // docs/24 section 3.4: a replaced device answers a request for its old engine ID with a
          // report from its new one, which SNMP4J discards. Ask for the engine once.
          rediscovered = true;
          long remaining = Duration.between(clock.instant(), deadline).toMillis();
          if (remaining < MIN_WAIT_MILLIS) {
            throw Snmp4jTransport.budget();
          }
          byte[] found = discover(remaining);
          if (found != null && !HexFormat.of().formatHex(found).equals(engineIdHex)) {
            shape.engineIdHex(HexFormat.of().formatHex(found));
            target = null;
            attempts--;
          }
        }
        continue;
      }
      if (resp.getType() != PDU.RESPONSE) {
        counter(kind, Result.ERROR).incrementAndGet();
        throw malformed();
      }
      shape.answered(clock.instant());
      counter(kind, resp.getErrorStatus() == PDU.noError ? Result.OK : Result.ERROR)
          .incrementAndGet();
      varBinds += resp.size();
      engine.counters.varBinds.addAndGet(resp.size());
      if (engineIdHex != null) {
        engineBoots = socket.engineBoots(HexFormat.of().parseHex(engineIdHex));
      }
      return resp;
    }
    throw new SnmpException(
        SnmpException.TIMEOUT,
        "No answer: check the device's SNMP access list for the Argos server (or Docker host)"
            + " address");
  }

  private PDU newPdu(Kind kind, List<VariableBinding> vbs, int nonRepeaters, int maxRepetitions) {
    PDU pdu;
    if (version() == SnmpVersion.V3) {
      ScopedPDU scoped = new ScopedPDU();
      String context = device.credential().contextName();
      if (context != null) {
        scoped.setContextName(new OctetString(context));
      }
      pdu = scoped;
    } else {
      pdu = new PDU();
    }
    // Constant types only, each in its own call (NdmReadOnlyRulesTest reads them from the
    // bytecode).
    switch (kind) {
      case GET -> pdu.setType(PDU.GET);
      case GETNEXT -> pdu.setType(PDU.GETNEXT);
      case GETBULK -> pdu.setType(PDU.GETBULK);
    }
    for (VariableBinding vb : vbs) {
      pdu.add(new VariableBinding(vb.getOid()));
    }
    if (kind == Kind.GETBULK) {
      pdu.setNonRepeaters(nonRepeaters);
      pdu.setMaxRepetitions(maxRepetitions);
    }
    return pdu;
  }

  /** The SNMP4J target; for v3 discovers the engine first. Null when discovery got no answer. */
  private @Nullable Target<UdpAddress> target(long leftMillis) throws SnmpException {
    if (target != null) {
      return target;
    }
    SnmpCredential c = device.credential();
    if (c.version() != SnmpVersion.V3) {
      SecretBytes community = c.community();
      if (community == null) {
        throw new SnmpException(SnmpException.SNMP_ERROR, "The credential has no community");
      }
      byte[] value = community.bytes();
      try {
        CommunityTarget<UdpAddress> ct = new CommunityTarget<>(address, new OctetString(value));
        ct.setVersion(SnmpConstants.version2c);
        target = ct;
      } finally {
        Arrays.fill(value, (byte) 0);
      }
      return target;
    }
    String hex = shape.engineIdHex();
    if (hex == null && !rediscovered) {
      hex = device.engineIdHex();
    }
    if (hex == null) {
      byte[] found = discover(leftMillis);
      if (found == null) {
        return null;
      }
      hex = HexFormat.of().formatHex(found);
      shape.engineIdHex(hex);
      discoveredHere = true;
    }
    byte[] engineId = HexFormat.of().parseHex(hex);
    UsmKeys.Keys k = engine.keys().keys(c, engineId);
    UsmKeys keys = engine.keys();
    byte[] authKey = k.auth();
    byte[] privKey = k.priv();
    DirectUserTarget<UdpAddress> ut =
        new DirectUserTarget<>(
            address,
            new OctetString(String.valueOf(c.user())),
            engineId,
            keys.auth(Objects.requireNonNull(c.authProtocol())),
            new OctetString(authKey),
            c.privProtocol() == null ? null : keys.priv(c.privProtocol()),
            privKey == null ? null : new OctetString(privKey));
    Arrays.fill(authKey, (byte) 0);
    if (privKey != null) {
      Arrays.fill(privKey, (byte) 0);
    }
    ut.setVersion(SnmpConstants.version3);
    ut.setSecurityLevel(privKey == null ? SecurityLevel.AUTH_NOPRIV : SecurityLevel.AUTH_PRIV);
    engineIdHex = hex;
    target = ut;
    return target;
  }

  private byte @Nullable [] discover(long leftMillis) throws SnmpException {
    long timeout = Math.max(1, Math.min(policy.timeout().toMillis(), leftMillis));
    engine.acquire(lock, shape, deadline);
    try {
      requests++;
      byte[] id = socket.discover(address, timeout);
      if (id == null || id.length == 0) {
        return null;
      }
      engine.counters.getOk.incrementAndGet();
      shape.answered(clock.instant());
      return id;
    } finally {
      lock.release();
    }
  }

  // --- errors and counters ---

  private enum Result {
    OK,
    TIMEOUT,
    ERROR
  }

  private AtomicLong counter(Kind kind, Result result) {
    Snmp4jTransport.Counters c = engine.counters;
    return switch (kind) {
      case GET ->
          switch (result) {
            case OK -> c.getOk;
            case TIMEOUT -> c.getTimeout;
            case ERROR -> c.getError;
          };
      case GETNEXT ->
          switch (result) {
            case OK -> c.getNextOk;
            case TIMEOUT -> c.getNextTimeout;
            case ERROR -> c.getNextError;
          };
      case GETBULK ->
          switch (result) {
            case OK -> c.getBulkOk;
            case TIMEOUT -> c.getBulkTimeout;
            case ERROR -> c.getBulkError;
          };
    };
  }

  /** The reason of a USM report (docs/24 section 3.6). */
  static SnmpException usm(OID report) {
    if (SnmpConstants.usmStatsUnknownUserNames.equals(report)) {
      return new SnmpException(
          SnmpException.USM_UNKNOWN_USER, "The device has no SNMPv3 user of this name");
    }
    if (SnmpConstants.usmStatsWrongDigests.equals(report)) {
      return new SnmpException(
          SnmpException.USM_WRONG_DIGEST,
          "Authentication failed: check the authentication passphrase and protocol");
    }
    if (SnmpConstants.usmStatsDecryptionErrors.equals(report)) {
      return new SnmpException(
          SnmpException.USM_DECRYPTION_ERROR,
          "Decryption failed: check the privacy passphrase, protocol and AES key extension"
              + " (-blumenthal or -cisco)");
    }
    if (SnmpConstants.usmStatsNotInTimeWindows.equals(report)) {
      return new SnmpException(
          SnmpException.USM_NOT_IN_TIME_WINDOW,
          "Time window resynchronisation failed: check the device clock and engineBoots");
    }
    if (SnmpConstants.usmStatsUnsupportedSecLevels.equals(report)) {
      return new SnmpException(
          SnmpException.USM_UNSUPPORTED_SECURITY_LEVEL,
          "The device does not allow this security level for the user");
    }
    if (SnmpConstants.usmStatsUnknownEngineIDs.equals(report)) {
      return new SnmpException(
          SnmpException.SNMP_ERROR, "The device rejects its own engine ID after rediscovery");
    }
    return new SnmpException(SnmpException.SNMP_ERROR, "The device sent an unexpected report");
  }

  private static SnmpException snmpError(PDU resp) {
    return new SnmpException(
        SnmpException.SNMP_ERROR, "The device answered with error status " + resp.getErrorStatus());
  }

  private static SnmpException malformed() {
    return new SnmpException(
        SnmpException.MALFORMED, "The device's answer did not match the request");
  }
}
