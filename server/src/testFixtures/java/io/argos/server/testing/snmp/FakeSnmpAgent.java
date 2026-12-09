/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.snmp;

import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;
import org.snmp4j.CommandResponder;
import org.snmp4j.CommandResponderEvent;
import org.snmp4j.MessageDispatcher;
import org.snmp4j.MessageDispatcherImpl;
import org.snmp4j.MessageException;
import org.snmp4j.PDU;
import org.snmp4j.ScopedPDU;
import org.snmp4j.Snmp;
import org.snmp4j.TransportMapping;
import org.snmp4j.TransportStateReference;
import org.snmp4j.asn1.BERInputStream;
import org.snmp4j.asn1.BEROutputStream;
import org.snmp4j.mp.CounterSupport;
import org.snmp4j.mp.MPv2c;
import org.snmp4j.mp.MPv3;
import org.snmp4j.mp.MessageProcessingModel;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.mp.StateReference;
import org.snmp4j.mp.StatusInformation;
import org.snmp4j.security.AuthHMAC128SHA224;
import org.snmp4j.security.AuthHMAC192SHA256;
import org.snmp4j.security.AuthHMAC256SHA384;
import org.snmp4j.security.AuthHMAC384SHA512;
import org.snmp4j.security.AuthMD5;
import org.snmp4j.security.AuthSHA;
import org.snmp4j.security.PrivAES128;
import org.snmp4j.security.PrivAES192;
import org.snmp4j.security.PrivAES256;
import org.snmp4j.security.PrivDES;
import org.snmp4j.security.SecurityLevel;
import org.snmp4j.security.SecurityModel;
import org.snmp4j.security.SecurityModels;
import org.snmp4j.security.SecurityParameters;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.security.SecurityStateReference;
import org.snmp4j.security.USM;
import org.snmp4j.security.UsmTimeEntry;
import org.snmp4j.security.UsmUser;
import org.snmp4j.security.nonstandard.PrivAES192With3DESKeyExtension;
import org.snmp4j.security.nonstandard.PrivAES256With3DESKeyExtension;
import org.snmp4j.smi.Address;
import org.snmp4j.smi.Counter32;
import org.snmp4j.smi.Counter64;
import org.snmp4j.smi.Gauge32;
import org.snmp4j.smi.Integer32;
import org.snmp4j.smi.IpAddress;
import org.snmp4j.smi.Null;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.Opaque;
import org.snmp4j.smi.TimeTicks;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.Variable;
import org.snmp4j.smi.VariableBinding;
import org.snmp4j.transport.DefaultUdpTransportMapping;

/**
 * An SNMP agent inside the test JVM (docs/24 section 16.1), built on SNMP4J core's {@link
 * CommandResponder} (no SNMP4J-Agent). It listens on {@code 127.0.0.1} and a free UDP port and
 * answers GET, GETNEXT and GETBULK from an in-memory MIB view (a {@link Snmprec} recording or
 * values set by the test). SET is never served: it is counted ({@link #pduCounts()}) and dropped.
 *
 * <p>Security: SNMPv2c communities and SNMPv3 USM users with every authentication and privacy
 * protocol of docs/24 section 3.2 (AES-192/256 with the Blumenthal and the Reeder/Cisco key
 * extension as different protocols). Like common agents, USM error reports (unknown user, wrong
 * digest, decryption error, unsupported security level, unknown engine ID) go out at noAuthNoPriv.
 *
 * <p>Fault injection for deterministic tests: dropped requests, delays (answered asynchronously, so
 * overlapping requests are visible in {@link #maxConcurrent()}), {@code tooBig} above a varbind
 * count, a wrong request id, a malformed datagram, non-increasing GETNEXT answers, a reboot (engine
 * boots + 1 and sysUpTime from zero), an engine time shift, a stuck {@code notInTimeWindow} and a
 * new engine ID (device replaced).
 *
 * <p>Nothing is logged. Thread-safe: tests may change values and faults while requests arrive.
 *
 * <pre>
 * try (FakeSnmpAgent agent = FakeSnmpAgent.builder()
 *     .community("public")
 *     .v3User("ops", AuthProtocol.SHA256, "auth-pass-1", PrivProtocol.AES128, "priv-pass-1")
 *     .records(Snmprec.resource("ndm/recordings/switch.snmprec"))
 *     .start()) {
 *   agent.port(); ...
 * }
 * </pre>
 */
public final class FakeSnmpAgent implements AutoCloseable {

  /** sysUpTime.0. */
  public static final Oid SYS_UP_TIME = Oid.parse("1.3.6.1.2.1.1.3.0");

  /**
   * The documentation enterprise number of Argos (ADR-0011 C-308 PJ-1) for generated engine IDs.
   */
  private static final int ENTERPRISE = 32473;

  private final Snmp snmp;
  private final USM usm;
  private final DefaultUdpTransportMapping transport;
  private final ScheduledExecutorService delayed;
  private final ConcurrentSkipListMap<Oid, SnmpValue> data;
  private final List<byte[]> communities;
  private final List<V3User> users;
  private final Map<String, AtomicInteger> pduCounts = new ConcurrentHashMap<>();
  private final AtomicInteger requests = new AtomicInteger();
  private final AtomicInteger rejected = new AtomicInteger();
  private final AtomicInteger inFlight = new AtomicInteger();
  private final AtomicInteger maxConcurrent = new AtomicInteger();
  private final AtomicInteger dropNext = new AtomicInteger();
  private final AtomicInteger wrongRequestIdNext = new AtomicInteger();
  private final AtomicInteger malformedNext = new AtomicInteger();
  private final List<Integer> bulkMaxRepetitions = new CopyOnWriteArrayList<>();
  private volatile boolean dropAll;
  private volatile boolean nonIncreasing;
  private volatile boolean notInTimeWindow;
  private volatile int tooBigAbove;
  private volatile int silentAbove;
  private volatile long delayMillis;
  private volatile boolean liveSysUpTime;
  private final AtomicLong upSinceNanos = new AtomicLong(System.nanoTime());
  private volatile byte[] engineId;
  private volatile boolean closed;

  private FakeSnmpAgent(Builder b) throws IOException {
    this.data = new ConcurrentSkipListMap<>(b.records);
    this.communities = new CopyOnWriteArrayList<>(b.communities);
    this.users = new CopyOnWriteArrayList<>(b.users);
    this.liveSysUpTime = b.liveSysUpTime;
    this.engineId = b.engineId != null ? b.engineId.clone() : randomEngineId();
    SecurityProtocols protocols = new SecurityProtocols(SecurityProtocols.SecurityProtocolSet.any);
    this.usm = new USM(protocols, new OctetString(engineId), b.engineBoots);
    // An agent is the authoritative engine of every request: a request for another engine ID gets
    // an unknownEngineID report (as after a device replacement), not a remote-engine entry.
    usm.setEngineDiscoveryEnabled(false);
    usm.getTimeTable().addEntry(new UsmTimeEntry(new OctetString(engineId), b.engineBoots, 0));
    SecurityModels models = SecurityModels.getCollection(new SecurityModel[] {usm});
    MPv3 mpv3 = new AgentMPv3(engineId, protocols, models);
    MessageDispatcherImpl dispatcher = new MessageDispatcherImpl();
    dispatcher.addMessageProcessingModel(new MPv2c());
    dispatcher.addMessageProcessingModel(mpv3);
    this.transport =
        new DefaultUdpTransportMapping(
            new UdpAddress(
                b.bindAddress != null ? b.bindAddress : InetAddress.getLoopbackAddress(), b.port));
    this.snmp = new Snmp(dispatcher, transport);
    addUsers();
    this.delayed =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "fake-snmp-agent-delay");
              t.setDaemon(true);
              return t;
            });
    snmp.addCommandResponder(new Responder());
    snmp.listen();
  }

  /** A new builder. */
  public static Builder builder() {
    return new Builder();
  }

  // --- where it listens ---

  /** The address it listens on (127.0.0.1). */
  public InetAddress address() {
    return transport.getListenAddress().getInetAddress();
  }

  /** The UDP port it listens on. */
  public int port() {
    return transport.getListenAddress().getPort();
  }

  /** The current engine ID (lower-case hex). */
  public String engineIdHex() {
    return HexFormat.of().formatHex(engineId);
  }

  /** The current snmpEngineBoots. */
  public int engineBoots() {
    return usm.getEngineBoots();
  }

  // --- the MIB view ---

  /** Sets one value. */
  public void set(Oid oid, SnmpValue value) {
    data.put(Objects.requireNonNull(oid), Objects.requireNonNull(value));
  }

  /** Removes one value. */
  public void remove(Oid oid) {
    data.remove(oid);
  }

  /** Replaces the whole view. */
  public void replaceAll(SortedMap<Oid, SnmpValue> values) {
    data.clear();
    data.putAll(values);
  }

  /** The current value at {@code oid}, or null. */
  public @Nullable SnmpValue get(Oid oid) {
    return data.get(oid);
  }

  /** A copy of the view. */
  public SortedMap<Oid, SnmpValue> snapshot() {
    return new TreeMap<>(data);
  }

  // --- faults ---

  /** Drops every request while {@code drop} is true (the device does not answer). */
  public void dropAll(boolean drop) {
    this.dropAll = drop;
  }

  /** Drops the next {@code n} GET/GETNEXT/GETBULK requests. */
  public void dropNext(int n) {
    dropNext.set(n);
  }

  /** Answers after {@code delay} (asynchronously; zero for immediately). */
  public void delay(Duration delay) {
    this.delayMillis = delay.toMillis();
  }

  /** Answers {@code tooBig} when a response would carry more than {@code n} varbinds (0: off). */
  public void tooBigAbove(int n) {
    this.tooBigAbove = n;
  }

  /**
   * Does not answer requests with more than {@code n} varbinds (0: off): a device that drops large
   * requests instead of answering {@code tooBig}.
   */
  public void silentAbove(int n) {
    this.silentAbove = n;
  }

  /** Answers the next {@code n} requests with a request id that does not match. */
  public void wrongRequestIdNext(int n) {
    wrongRequestIdNext.set(n);
  }

  /** Answers the next {@code n} requests with a datagram that is not SNMP. */
  public void malformedNext(int n) {
    malformedNext.set(n);
  }

  /** GETNEXT and GETBULK answer the requested OID itself (a looping agent) while true. */
  public void nonIncreasing(boolean on) {
    this.nonIncreasing = on;
  }

  /** Every authenticated v3 request gets a {@code notInTimeWindow} report while true. */
  public void notInTimeWindow(boolean on) {
    this.notInTimeWindow = on;
  }

  /** sysUpTime counts from the agent start (or last {@link #reboot()}) while true. */
  public void liveSysUpTime(boolean on) {
    this.liveSysUpTime = on;
  }

  /** A reboot: engineBoots + 1, engine time and sysUpTime from zero. */
  public void reboot() {
    int boots = usm.getEngineBoots() + 1;
    snmp.setLocalEngine(engineId, boots, 0);
    upSinceNanos.set(System.nanoTime());
    if (data.containsKey(SYS_UP_TIME)) {
      data.put(SYS_UP_TIME, SnmpValue.timeTicks(0));
    }
  }

  /** Moves the engine time by {@code shift} (outside the 150 s window: {@code notInTimeWindow}). */
  public void shiftEngineTime(Duration shift) {
    long time = Math.max(0, usm.getEngineTime() + shift.toSeconds());
    snmp.setLocalEngine(engineId, usm.getEngineBoots(), (int) Math.min(Integer.MAX_VALUE, time));
  }

  /** A replaced device: a new engine ID (users are localized again). */
  public void changeEngineId(byte[] newEngineId) {
    usm.removeEngineTime(new OctetString(engineId));
    this.engineId = newEngineId.clone();
    snmp.setLocalEngine(engineId, usm.getEngineBoots(), usm.getEngineTime());
    usm.getTimeTable()
        .addEntry(new UsmTimeEntry(new OctetString(engineId), usm.getEngineBoots(), 0));
    usm.removeAllUsers();
    addUsers();
  }

  /** Clears every fault. */
  public void clearFaults() {
    dropAll = false;
    dropNext.set(0);
    delayMillis = 0;
    tooBigAbove = 0;
    silentAbove = 0;
    wrongRequestIdNext.set(0);
    malformedNext.set(0);
    nonIncreasing = false;
    notInTimeWindow = false;
  }

  // --- counters ---

  /**
   * Received PDUs by type ({@code get}, {@code getnext}, {@code getbulk}, {@code set}, {@code
   * other}) that passed authentication.
   */
  public Map<String, Integer> pduCounts() {
    Map<String, Integer> out = new TreeMap<>();
    for (String k : List.of("get", "getnext", "getbulk", "set", "other")) {
      AtomicInteger c = pduCounts.get(k);
      out.put(k, c == null ? 0 : c.get());
    }
    return out;
  }

  /** Authenticated GET, GETNEXT and GETBULK requests received (dropped ones included). */
  public int requests() {
    return requests.get();
  }

  /** v2c requests with an unknown community (never answered). */
  public int rejected() {
    return rejected.get();
  }

  /** Most requests that were waiting for their (delayed) answer at the same time. */
  public int maxConcurrent() {
    return maxConcurrent.get();
  }

  /** The max-repetitions of every GETBULK received, in order. */
  public List<Integer> bulkMaxRepetitions() {
    return List.copyOf(bulkMaxRepetitions);
  }

  /** Resets the counters (not the faults). */
  public void resetCounters() {
    pduCounts.clear();
    requests.set(0);
    rejected.set(0);
    maxConcurrent.set(0);
    bulkMaxRepetitions.clear();
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    delayed.shutdownNow();
    try {
      snmp.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // --- internals ---

  private void addUsers() {
    for (V3User u : users) {
      OctetString name = new OctetString(u.name());
      UsmUser user =
          new UsmUser(
              name,
              authOid(u.auth()),
              new OctetString(u.authPassphrase()),
              u.priv() == null ? null : privOid(u.priv()),
              u.privPassphrase() == null ? null : new OctetString(u.privPassphrase()));
      usm.addUser(user, new OctetString(engineId));
    }
  }

  private static byte[] randomEngineId() {
    byte[] id = new byte[13];
    id[0] = (byte) (0x80 | (ENTERPRISE >>> 24));
    id[1] = (byte) (ENTERPRISE >>> 16);
    id[2] = (byte) (ENTERPRISE >>> 8);
    id[3] = (byte) ENTERPRISE;
    id[4] = 5; // octets
    byte[] random = new byte[8];
    new SecureRandom().nextBytes(random);
    System.arraycopy(random, 0, id, 5, 8);
    return id;
  }

  /** SNMP4J's OID of an authentication protocol name of docs/24 section 3.2. */
  public static OID authOid(AuthProtocol p) {
    return switch (p) {
      case MD5 -> AuthMD5.ID;
      case SHA1 -> AuthSHA.ID;
      case SHA224 -> AuthHMAC128SHA224.ID;
      case SHA256 -> AuthHMAC192SHA256.ID;
      case SHA384 -> AuthHMAC256SHA384.ID;
      case SHA512 -> AuthHMAC384SHA512.ID;
    };
  }

  /** SNMP4J's OID of a privacy protocol name of docs/24 section 3.2. */
  public static OID privOid(PrivProtocol p) {
    return switch (p) {
      case DES -> PrivDES.ID;
      case AES128 -> PrivAES128.ID;
      case AES192_BLUMENTHAL -> PrivAES192.ID;
      case AES256_BLUMENTHAL -> PrivAES256.ID;
      case AES192_CISCO -> PrivAES192With3DESKeyExtension.ID;
      case AES256_CISCO -> PrivAES256With3DESKeyExtension.ID;
    };
  }

  private static String typeKey(int type) {
    return switch (type) {
      case PDU.GET -> "get";
      case PDU.GETNEXT -> "getnext";
      case PDU.GETBULK -> "getbulk";
      case PDU.SET -> "set";
      default -> "other";
    };
  }

  private SnmpValue current(Oid oid) {
    if (liveSysUpTime && oid.equals(SYS_UP_TIME)) {
      long ticks = (System.nanoTime() - upSinceNanos.get()) / 10_000_000L;
      return SnmpValue.timeTicks(ticks & 0xFFFF_FFFFL);
    }
    return data.get(oid);
  }

  private VariableBinding answerGet(OID requested) {
    Oid oid = Oid.of(requested.getValue());
    SnmpValue v = data.containsKey(oid) ? current(oid) : null;
    if (v != null) {
      return new VariableBinding(requested, toVariable(v));
    }
    boolean objectKnown = false;
    if (oid.size() > 1) {
      Oid parent = oid.prefix(oid.size() - 1);
      Oid next = data.ceilingKey(parent);
      objectKnown = next != null && next.startsWith(parent);
    }
    return new VariableBinding(requested, objectKnown ? Null.noSuchInstance : Null.noSuchObject);
  }

  private VariableBinding answerNext(OID requested) {
    Oid oid = Oid.of(requested.getValue());
    if (nonIncreasing) {
      SnmpValue v = data.get(oid);
      return new VariableBinding(requested, v == null ? new Integer32(0) : toVariable(v));
    }
    Oid next = data.higherKey(oid);
    if (next == null) {
      return new VariableBinding(requested, Null.endOfMibView);
    }
    return new VariableBinding(new OID(next.toIntArray()), toVariable(current(next)));
  }

  private PDU answer(PDU req) {
    PDU resp = (PDU) req.clone();
    // clear() also zeroes the request id.
    resp.clear();
    resp.setRequestID(req.getRequestID());
    resp.setType(PDU.RESPONSE);
    resp.setErrorStatus(0);
    resp.setErrorIndex(0);
    List<? extends VariableBinding> vbs = req.getVariableBindings();
    switch (req.getType()) {
      case PDU.GET -> {
        for (VariableBinding vb : vbs) {
          resp.add(answerGet(vb.getOid()));
        }
      }
      case PDU.GETNEXT -> {
        for (VariableBinding vb : vbs) {
          resp.add(answerNext(vb.getOid()));
        }
      }
      default -> {
        int nonRepeaters = Math.max(0, Math.min(req.getNonRepeaters(), vbs.size()));
        int maxRep = Math.max(0, req.getMaxRepetitions());
        bulkMaxRepetitions.add(maxRep);
        for (int i = 0; i < nonRepeaters; i++) {
          resp.add(answerNext(vbs.get(i).getOid()));
        }
        List<OID> cursors = new ArrayList<>();
        for (int i = nonRepeaters; i < vbs.size(); i++) {
          cursors.add(vbs.get(i).getOid());
        }
        for (int r = 0; r < maxRep && !cursors.isEmpty(); r++) {
          boolean allEnd = true;
          for (int c = 0; c < cursors.size(); c++) {
            VariableBinding next = answerNext(cursors.get(c));
            resp.add(next);
            cursors.set(c, next.getOid());
            if (!next.isException()) {
              allEnd = false;
            }
          }
          if (allEnd) {
            break;
          }
        }
      }
    }
    return resp;
  }

  private <A extends Address> void send(CommandResponderEvent<A> event, PDU resp) {
    try {
      event
          .getMessageDispatcher()
          .returnResponsePdu(
              event.getMessageProcessingModel(),
              event.getSecurityModel(),
              event.getSecurityName(),
              event.getSecurityLevel(),
              resp,
              event.getMaxSizeResponsePDU(),
              event.getStateReference(),
              new StatusInformation());
    } catch (MessageException e) {
      // The client sees a timeout; the agent stays silent (no logging).
    } finally {
      inFlight.decrementAndGet();
    }
  }

  private static Variable toVariable(SnmpValue v) {
    return switch (v.type()) {
      case INTEGER -> new Integer32((int) v.longValue());
      case OCTET_STRING -> new OctetString(v.bytes());
      case OBJECT_IDENTIFIER -> new OID(Objects.requireNonNull(v.oidValue()).toIntArray());
      case IP_ADDRESS -> new IpAddress(v.bytes());
      case COUNTER32 -> new Counter32(v.longValue());
      case GAUGE32 -> new Gauge32(v.longValue());
      case TIMETICKS -> new TimeTicks(v.longValue());
      case OPAQUE -> new Opaque(v.bytes());
      case COUNTER64 -> new Counter64(v.longValue());
      case NULL -> new Null();
      case NO_SUCH_OBJECT -> Null.noSuchObject;
      case NO_SUCH_INSTANCE -> Null.noSuchInstance;
      case END_OF_MIB_VIEW -> Null.endOfMibView;
    };
  }

  private final class Responder implements CommandResponder {

    @Override
    public <A extends Address> void processPdu(CommandResponderEvent<A> event) {
      PDU req = event.getPDU();
      if (req == null || closed) {
        return;
      }
      int model = event.getMessageProcessingModel();
      if (model == MessageProcessingModel.MPv2c) {
        byte[] community = event.getSecurityName();
        boolean known = false;
        for (byte[] c : communities) {
          if (java.util.Arrays.equals(c, community)) {
            known = true;
            break;
          }
        }
        if (!known) {
          rejected.incrementAndGet();
          event.setProcessed(true);
          return;
        }
      } else if (model != MessageProcessingModel.MPv3) {
        event.setProcessed(true);
        return;
      }
      int type = req.getType();
      pduCounts.computeIfAbsent(typeKey(type), k -> new AtomicInteger()).incrementAndGet();
      event.setProcessed(true);
      if (type != PDU.GET && type != PDU.GETNEXT && type != PDU.GETBULK) {
        // SET (never served, SEC-121) and anything else: no answer.
        return;
      }
      requests.incrementAndGet();
      if (dropAll || decrementIfPositive(dropNext)) {
        return;
      }
      int silent = silentAbove;
      if (silent > 0 && req.size() > silent) {
        return;
      }
      if (notInTimeWindow
          && model == MessageProcessingModel.MPv3
          && event.getSecurityLevel() >= SecurityLevel.AUTH_NOPRIV) {
        MPv3 mp = (MPv3) event.getMessageDispatcher().getMessageProcessingModel(MPv3.ID);
        mp.sendReport(
            event.getMessageDispatcher(),
            req instanceof ScopedPDU s ? s : null,
            SecurityLevel.AUTH_NOPRIV,
            event.getSecurityModel(),
            new OctetString(event.getSecurityName()),
            event.getMaxSizeResponsePDU(),
            event.getStateReference(),
            new VariableBinding(SnmpConstants.usmStatsNotInTimeWindows, new Counter32(1)));
        return;
      }
      if (decrementIfPositive(malformedNext)) {
        sendGarbage(event);
        return;
      }
      PDU resp = answer(req);
      int limit = tooBigAbove;
      if (limit > 0 && resp.size() > limit) {
        resp.clear();
        resp.setRequestID(req.getRequestID());
        resp.setErrorStatus(PDU.tooBig);
        resp.setErrorIndex(0);
      }
      if (decrementIfPositive(wrongRequestIdNext)) {
        resp.setRequestID(new Integer32(req.getRequestID().getValue() ^ 0x5A5A5A));
      }
      int now = inFlight.incrementAndGet();
      maxConcurrent.accumulateAndGet(now, Math::max);
      long delay = delayMillis;
      if (delay > 0) {
        Future<?> unused = delayed.schedule(() -> send(event, resp), delay, TimeUnit.MILLISECONDS);
      } else {
        send(event, resp);
      }
    }

    private <A extends Address> void sendGarbage(CommandResponderEvent<A> event) {
      TransportMapping<? super A> tm = event.getTransportMapping();
      byte[] garbage = "not an SNMP message".getBytes(StandardCharsets.US_ASCII);
      try {
        tm.sendMessage(event.getPeerAddress(), garbage, event.getTmStateReference(), 0, 0);
      } catch (IOException e) {
        // ignored: the client sees a timeout
      }
    }
  }

  private static boolean decrementIfPositive(AtomicInteger counter) {
    while (true) {
      int v = counter.get();
      if (v <= 0) {
        return false;
      }
      if (counter.compareAndSet(v, v - 1)) {
        return true;
      }
    }
  }

  /**
   * The agent's MPv3: USM error reports go out at noAuthNoPriv (RFC 3414 section 3.2 and what
   * common agents do), so a manager with a wrong key can still read why it was refused. {@code
   * notInTimeWindow} stays authenticated.
   */
  private static final class AgentMPv3 extends MPv3 {

    private static final List<OID> NO_AUTH_REPORTS =
        List.of(
            SnmpConstants.usmStatsUnknownUserNames,
            SnmpConstants.usmStatsUnknownEngineIDs,
            SnmpConstants.usmStatsWrongDigests,
            SnmpConstants.usmStatsDecryptionErrors,
            SnmpConstants.usmStatsUnsupportedSecLevels);

    AgentMPv3(byte[] engineId, SecurityProtocols protocols, SecurityModels models) {
      super(engineId, null, protocols, models, CounterSupport.getInstance());
    }

    /**
     * Like common agents, a request whose decrypted scoped PDU is not BER (wrong privacy key or key
     * extension) gets a {@code usmStatsDecryptionErrors} report; SNMP4J alone would drop it.
     */
    @Override
    public int extractScopedPDU(
        BERInputStream wholeMsg,
        SecurityModel secModel,
        TransportStateReference tmStateReference,
        HeaderData header,
        Integer32 securityLevel,
        Integer32 maxSizeResponseScopedPDU,
        StatusInformation statusInformation,
        OctetString securityName,
        OctetString securityEngineID,
        Integer32 snmpVersion,
        SecurityParameters secParameters,
        BEROutputStream scopedPDU,
        SecurityStateReference secStateReference)
        throws IOException {
      int status =
          super.extractScopedPDU(
              wholeMsg,
              secModel,
              tmStateReference,
              header,
              securityLevel,
              maxSizeResponseScopedPDU,
              statusInformation,
              securityName,
              securityEngineID,
              snmpVersion,
              secParameters,
              scopedPDU,
              secStateReference);
      if (status == SnmpConstants.SNMPv3_USM_OK
          && securityLevel.getValue() == SecurityLevel.AUTH_PRIV
          && scopedPDU.getBuffer() != null) {
        try {
          new ScopedPDU().decodeBER(new BERInputStream(scopedPDU.rewind()));
        } catch (IOException | RuntimeException e) {
          statusInformation.setSecurityLevel(new Integer32(SecurityLevel.NOAUTH_NOPRIV));
          statusInformation.setErrorIndication(
              new VariableBinding(SnmpConstants.usmStatsDecryptionErrors, new Counter32(1)));
          return SnmpConstants.SNMPv3_USM_DECRYPTION_ERROR;
        }
      }
      return status;
    }

    @Override
    public int sendReport(
        MessageDispatcher messageDispatcher,
        ScopedPDU pdu,
        int securityLevel,
        int securityModel,
        OctetString securityName,
        int maxSizeResponseScopedPDU,
        StateReference<?> stateReference,
        VariableBinding payload) {
      int level =
          payload != null && NO_AUTH_REPORTS.contains(payload.getOid())
              ? SecurityLevel.NOAUTH_NOPRIV
              : securityLevel;
      if (payload != null
          && SnmpConstants.usmStatsUnknownEngineIDs.equals(payload.getOid())
          && stateReference != null) {
        // The report comes from this engine (RFC 3414 section 3.2 step 3): SNMP4J would put the
        // unknown engine ID of the request into it and fail to find a time for it.
        stateReference.setSecurityEngineID(getLocalEngineID());
      }
      return super.sendReport(
          messageDispatcher,
          pdu,
          level,
          securityModel,
          securityName,
          maxSizeResponseScopedPDU,
          stateReference,
          payload);
    }
  }

  private record V3User(
      String name,
      AuthProtocol auth,
      String authPassphrase,
      @Nullable PrivProtocol priv,
      @Nullable String privPassphrase) {}

  /** Builds and starts an agent. */
  public static final class Builder {
    private final List<byte[]> communities = new ArrayList<>();
    private final List<V3User> users = new ArrayList<>();
    private final SortedMap<Oid, SnmpValue> records = new TreeMap<>();
    private byte @Nullable [] engineId;
    private int engineBoots = 1;
    private boolean liveSysUpTime;
    private @Nullable InetAddress bindAddress;
    private int port;

    private Builder() {}

    /**
     * Listens on another loopback address and a fixed port (default 127.0.0.1 and a free port):
     * several agents on 127.0.0.2, 127.0.0.3 ... with the same port look like devices of one range
     * to network discovery. Only loopback addresses are accepted (tests never listen elsewhere).
     */
    public Builder bind(InetAddress address, int port) {
      if (!address.isLoopbackAddress()) {
        throw new IllegalArgumentException("loopback addresses only");
      }
      this.bindAddress = address;
      this.port = port;
      return this;
    }

    /** Accepts SNMPv2c requests with this community (several may be given). */
    public Builder community(String community) {
      communities.add(community.getBytes(StandardCharsets.UTF_8));
      return this;
    }

    /**
     * Adds an SNMPv3 user (authPriv; {@code priv} and {@code privPassphrase} null for authNoPriv).
     * Passphrases are at least 8 characters (RFC 3414).
     */
    public Builder v3User(
        String name,
        AuthProtocol auth,
        String authPassphrase,
        @Nullable PrivProtocol priv,
        @Nullable String privPassphrase) {
      if ((priv == null) != (privPassphrase == null)) {
        throw new IllegalArgumentException("privacy protocol and passphrase go together");
      }
      users.add(new V3User(name, auth, authPassphrase, priv, privPassphrase));
      return this;
    }

    /** The authoritative engine ID (default: a random one under enterprise 32473). */
    public Builder engineId(byte[] id) {
      this.engineId = id.clone();
      return this;
    }

    /** The initial snmpEngineBoots (default 1). */
    public Builder engineBoots(int boots) {
      this.engineBoots = boots;
      return this;
    }

    /** Adds values (a {@link Snmprec} recording, for example). */
    public Builder records(Map<Oid, SnmpValue> values) {
      records.putAll(values);
      return this;
    }

    /** Adds one value. */
    public Builder value(Oid oid, SnmpValue value) {
      records.put(oid, value);
      return this;
    }

    /** sysUpTime.0 counts from the start (default: the recorded value). */
    public Builder liveSysUpTime() {
      this.liveSysUpTime = true;
      return this;
    }

    /** Starts the agent (127.0.0.1 and a free UDP port unless {@link #bind} chose others). */
    public FakeSnmpAgent start() {
      try {
        return new FakeSnmpAgent(this);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }
}
