/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.trap;

import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.SecretBytes;
import io.argos.server.integrations.spi.snmp.SnmpCredential;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.SnmpVersion;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.snmp4j.TrapSupport;
import io.argos.server.ndm.trap.ReceivedTrap;
import io.argos.server.ndm.trap.SourceGate;
import io.argos.server.ndm.trap.TrapLimits;
import io.argos.server.ndm.trap.TrapReceiver;
import io.argos.server.ndm.trap.TrapResult;
import io.argos.server.ndm.trap.TrapVersion;
import io.argos.server.ndm.trap.V1Traps;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.snmp4j.CommandResponder;
import org.snmp4j.CommandResponderEvent;
import org.snmp4j.MessageDispatcherImpl;
import org.snmp4j.MessageException;
import org.snmp4j.PDU;
import org.snmp4j.PDUv1;
import org.snmp4j.event.CounterEvent;
import org.snmp4j.event.CounterListener;
import org.snmp4j.mp.CounterSupport;
import org.snmp4j.mp.MPv1;
import org.snmp4j.mp.MPv2c;
import org.snmp4j.mp.MPv3;
import org.snmp4j.mp.MessageProcessingModel;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.mp.StatusInformation;
import org.snmp4j.security.SecurityLevel;
import org.snmp4j.security.SecurityModel;
import org.snmp4j.security.SecurityModels;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.VariableBinding;

/**
 * The SNMP4J trap listener (docs/24 section 8, SEC-123). One UDP socket and one listen thread; a
 * datagram is decoded only after {@link SourceGate} let it through (length ≤ 16 KiB, per-source and
 * global rates) and a cheap BER check of its header. Authentication: v1/v2c by community
 * (constant-time comparison against every trap credential) and source in that credential's scope;
 * v3 by USM ({@link TrapUsm}, {@link TrapTimeTable}), noAuthNoPriv refused. Unknown senders get no
 * answer: SNMP4J's reports are sent only for authenticated messages (the time window report that
 * synchronises an inform sender), inform responses only to the authenticated sender of the inform
 * in the same datagram cycle, never longer than the request. Each datagram counts exactly one
 * listener result in {@link TrapResult}.
 *
 * <p>Only {@code TRAP}, {@code V1TRAP} and {@code INFORM} PDUs are processed; the only PDU this
 * class creates is the inform {@code RESPONSE}.
 */
final class Snmp4jTrapReceiver implements TrapReceiver, GuardedUdpTransport.Guard {

  /** USM statistics that mean a v3 authentication failure. */
  private static final Set<OID> USM_FAILURES =
      Set.of(
          SnmpConstants.usmStatsUnknownUserNames,
          SnmpConstants.usmStatsWrongDigests,
          SnmpConstants.usmStatsDecryptionErrors,
          SnmpConstants.usmStatsUnsupportedSecLevels,
          SnmpConstants.usmStatsNotInTimeWindows,
          SnmpConstants.usmStatsUnknownEngineIDs);

  private static final OID SYS_UPTIME = new OID("1.3.6.1.2.1.1.3.0");
  private static final OID SNMP_TRAP_OID = new OID("1.3.6.1.6.3.1.1.4.1.0");

  /** The state of the datagram being decoded (listen thread only). */
  private static final class Packet {
    final InetAddress source;
    final int port;
    final int length;
    @Nullable TrapResult result;
    boolean replyAllowed;
    boolean timeWindowReport;

    Packet(InetAddress source, int port, int length) {
      this.source = source;
      this.port = port;
      this.length = length;
    }
  }

  private final TrapReceiver.Config config;
  private final Clock clock;
  private final GuardedUdpTransport transport;
  private final MessageDispatcherImpl dispatcher;
  private final TrapUsm usm;
  private final TrapTimeTable times;
  private final LongAdder suppressedSends = new LongAdder();
  private volatile List<SnmpCredential> communities = List.of();
  private volatile List<SnmpCredential> usersV3 = List.of();
  private @Nullable Packet current; // listen thread only
  private boolean closed;

  Snmp4jTrapReceiver(
      TrapReceiver.Config config, List<SnmpCredential> credentials, Clock clock, LongSupplier nanos)
      throws IOException {
    this.config = config;
    this.clock = clock;
    byte[] engine = HexFormat.of().parseHex(config.localEngineIdHex());
    OctetString localEngine = new OctetString(engine);
    int boots = Math.max(1, config.engineBoots().getAsInt());
    int time =
        (int) Math.max(0, Math.min(Integer.MAX_VALUE, config.engineTimeSeconds().getAsLong()));
    SecurityProtocols protocols = TrapSupport.allProtocols();
    CounterSupport counterSupport = new CounterSupport();
    counterSupport.addCounterListener(new Counters());
    this.times = new TrapTimeTable(localEngine, boots, nanos, TrapLimits.ENGINES_TRACKED);
    this.usm =
        new TrapUsm(
            protocols,
            localEngine,
            boots,
            counterSupport,
            times,
            new TrapSupport(protocols),
            nanos);
    usm.setLocalEngine(localEngine, boots, time);
    SecurityModels models = SecurityModels.getCollection(new SecurityModel[] {usm});
    this.dispatcher = new MessageDispatcherImpl();
    dispatcher.addMessageProcessingModel(new MPv1());
    dispatcher.addMessageProcessingModel(new MPv2c());
    dispatcher.addMessageProcessingModel(new MPv3(engine, null, protocols, models, counterSupport));
    dispatcher.addCounterListener(new Counters());
    dispatcher.addCommandResponder(new Responder());
    credentials(credentials);
    this.transport = new GuardedUdpTransport(new UdpAddress(config.bind(), config.port()), this);
    transport.setReceiveBufferSize(config.receiveBufferBytes());
    dispatcher.addTransportMapping(transport);
    transport.addTransportListener(dispatcher);
    transport.listen();
  }

  @Override
  public int port() {
    return transport.getListenAddress().getPort();
  }

  @Override
  public void credentials(List<SnmpCredential> credentials) {
    List<SnmpCredential> c = new ArrayList<>();
    Map<OctetString, SnmpCredential> v3 = new HashMap<>();
    List<SnmpCredential> sorted = new ArrayList<>(credentials);
    sorted.sort(Comparator.comparingInt(SnmpCredential::priority));
    for (SnmpCredential cred : sorted) {
      if (!cred.trap()) {
        continue;
      }
      SnmpCredential copy = copy(cred);
      if (copy.version() == SnmpVersion.V3) {
        String user = copy.user();
        if (user != null) {
          v3.putIfAbsent(new OctetString(user.getBytes(StandardCharsets.UTF_8)), copy);
        }
      } else {
        c.add(copy);
      }
    }
    // The previous copies are not destroyed here: the listen thread may still read them; they are
    // left to the garbage collector (the copies of the last set are destroyed on close).
    communities = List.copyOf(c);
    usersV3 = List.copyOf(v3.values());
    usm.users(v3);
  }

  private static SnmpCredential copy(SnmpCredential c) {
    return new SnmpCredential(
        c.id(),
        c.name(),
        c.version(),
        c.poll(),
        c.trap(),
        c.scope(),
        copy(c.community()),
        c.user(),
        c.authProtocol(),
        copy(c.authPassphrase()),
        c.privProtocol(),
        copy(c.privPassphrase()),
        c.contextName(),
        c.priority());
  }

  private static @Nullable SecretBytes copy(@Nullable SecretBytes s) {
    if (s == null) {
      return null;
    }
    byte[] b = s.bytes();
    try {
      return SecretBytes.of(b);
    } finally {
      Arrays.fill(b, (byte) 0);
    }
  }

  // --- guard (listen thread) ---

  @Override
  public boolean admit(DatagramPacket packet, byte[] data, int length) {
    SourceGate.Verdict v = config.gate().admit(packet.getAddress(), length);
    if (v == SourceGate.Verdict.TOO_BIG) {
      config.counters().count(TrapResult.TOO_BIG);
      return false;
    }
    if (v == SourceGate.Verdict.RATE_LIMITED) {
      config.counters().count(TrapResult.RATE_LIMITED);
      return false;
    }
    if (!plausible(data, packet.getOffset(), length)) {
      config.counters().count(TrapResult.MALFORMED);
      return false;
    }
    return true;
  }

  @Override
  public void begin(DatagramPacket packet, int length) {
    usm.clearLastEngine();
    current = new Packet(packet.getAddress(), packet.getPort(), length);
  }

  @Override
  public void end() {
    Packet p = current;
    current = null;
    if (p != null) {
      config.counters().count(p.result == null ? TrapResult.MALFORMED : p.result);
    }
  }

  @Override
  public boolean maySend(UdpAddress address, int length) {
    Packet p = current;
    boolean ok =
        p != null
            && (p.replyAllowed || p.timeWindowReport)
            && p.source.equals(address.getInetAddress())
            && length <= p.length;
    if (!ok) {
      suppressedSends.increment();
      return false;
    }
    // One answer per datagram.
    p.replyAllowed = false;
    p.timeWindowReport = false;
    return true;
  }

  /** Datagrams not sent (reports to unauthenticated senders, answers longer than the request). */
  long suppressedSends() {
    return suppressedSends.sum();
  }

  /** v3 engines tracked (tests). */
  int trackedEngines() {
    return times.tracked();
  }

  /** Localized v3 keys cached (tests). */
  int cachedKeys() {
    return usm.cached();
  }

  /**
   * A cheap check of the BER header before SNMP4J decodes: a SEQUENCE whose first element is the
   * INTEGER version 0 (v1), 1 (v2c) or 3 (v3).
   */
  static boolean plausible(byte[] data, int offset, int length) {
    if (length < 8 || data.length < offset + length || (data[offset] & 0xFF) != 0x30) {
      return false;
    }
    int i = offset + 1;
    int first = data[i++] & 0xFF;
    if (first > 0x80) {
      int n = first & 0x7F;
      if (n > 2) {
        return false;
      }
      i += n;
    } else if (first == 0x80) {
      return false;
    }
    if (i + 3 > offset + length || data[i] != 0x02 || data[i + 1] != 0x01) {
      return false;
    }
    int version = data[i + 2];
    return version == 0 || version == 1 || version == 3;
  }

  private final class Counters implements CounterListener {
    @Override
    public void incrementCounter(CounterEvent event) {
      Packet p = current;
      if (p == null) {
        return;
      }
      OID oid = event.getOid();
      if (USM_FAILURES.contains(oid)) {
        p.result = TrapResult.AUTH_FAILED;
        if (oid.equals(SnmpConstants.usmStatsNotInTimeWindows)) {
          // Checked after the digest: the sender proved the key; its report is authenticated.
          p.timeWindowReport = true;
        }
      } else if (p.result == null
          && (oid.equals(SnmpConstants.snmpInASNParseErrs)
              || oid.equals(SnmpConstants.snmpInBadVersions)
              || oid.equals(SnmpConstants.snmpInvalidMsgs)
              || oid.equals(SnmpConstants.snmpUnknownSecurityModels)
              || oid.equals(SnmpConstants.snmpUnknownPDUHandlers))) {
        p.result = TrapResult.MALFORMED;
      }
    }
  }

  private final class Responder implements CommandResponder {
    @Override
    public <A extends org.snmp4j.smi.Address> void processPdu(CommandResponderEvent<A> event) {
      Packet p = current;
      if (p == null) {
        return;
      }
      event.setProcessed(true);
      try {
        p.result = handle(event, p);
      } catch (RuntimeException e) {
        p.result = TrapResult.MALFORMED;
      }
    }
  }

  private <A extends org.snmp4j.smi.Address> TrapResult handle(
      CommandResponderEvent<A> event, Packet p) {
    PDU pdu = event.getPDU();
    if (pdu == null) {
      return TrapResult.MALFORMED;
    }
    int type = pdu.getType();
    if (type != PDU.TRAP && type != PDU.V1TRAP && type != PDU.INFORM) {
      return TrapResult.MALFORMED;
    }
    int model = event.getMessageProcessingModel();
    SnmpCredential credential;
    TrapVersion version;
    String engineHex = null;
    boolean authNoPriv = false;
    if (model == MessageProcessingModel.MPv3) {
      if (event.getSecurityLevel() < SecurityLevel.AUTH_NOPRIV) {
        return TrapResult.AUTH_FAILED;
      }
      credential = usm.credential(new OctetString(event.getSecurityName()));
      if (credential == null) {
        return TrapResult.AUTH_FAILED;
      }
      version = TrapVersion.V3;
      authNoPriv = event.getSecurityLevel() == SecurityLevel.AUTH_NOPRIV;
      if (type == PDU.TRAP) {
        // The sender is the authoritative engine of a trap (the device's snmpEngineID).
        byte[] e = usm.lastEngine();
        if (e != null && e.length > 0) {
          engineHex = HexFormat.of().formatHex(e);
        }
      }
    } else if (model == MessageProcessingModel.MPv1 || model == MessageProcessingModel.MPv2c) {
      credential = community(event.getSecurityName(), p.source);
      if (credential == null) {
        return TrapResult.UNKNOWN_COMMUNITY;
      }
      version = model == MessageProcessingModel.MPv1 ? TrapVersion.V1 : TrapVersion.V2C;
      if ((version == TrapVersion.V1) != (type == PDU.V1TRAP)) {
        return TrapResult.MALFORMED;
      }
    } else {
      return TrapResult.MALFORMED;
    }
    if (pdu.size() > TrapLimits.VARBINDS_MAX) {
      return TrapResult.TOO_BIG;
    }
    ReceivedTrap trap;
    try {
      trap = convert(pdu, version, credential, engineHex, type == PDU.INFORM, authNoPriv, p);
    } catch (IllegalArgumentException | ClassCastException e) {
      return TrapResult.MALFORMED;
    }
    if (trap == null) {
      return TrapResult.MALFORMED;
    }
    if (!config.handler().accept(trap)) {
      return TrapResult.QUEUE_FULL;
    }
    if (type == PDU.INFORM) {
      respond(event, pdu, p);
    }
    return TrapResult.ACCEPTED;
  }

  /** Answers an accepted inform with the same request id and varbinds (RFC 3416 4.2.7). */
  private <A extends org.snmp4j.smi.Address> void respond(
      CommandResponderEvent<A> event, PDU request, Packet p) {
    PDU response = (PDU) request.clone();
    response.setType(PDU.RESPONSE);
    response.setErrorStatus(0);
    response.setErrorIndex(0);
    p.replyAllowed = true;
    try {
      event
          .getMessageDispatcher()
          .returnResponsePdu(
              event.getMessageProcessingModel(),
              event.getSecurityModel(),
              event.getSecurityName(),
              event.getSecurityLevel(),
              response,
              event.getMaxSizeResponsePDU(),
              event.getStateReference(),
              new StatusInformation());
    } catch (MessageException e) {
      // the sender retries
    } finally {
      p.replyAllowed = false;
    }
  }

  private @Nullable SnmpCredential community(byte[] community, InetAddress source) {
    if (community == null) {
      return null;
    }
    SnmpCredential found = null;
    // Every credential is compared (constant time each) so that timing does not tell which matched.
    for (SnmpCredential c : communities) {
      SecretBytes s = c.community();
      boolean match = s != null && s.matches(community);
      if (match && found == null && c.inScope(source)) {
        found = c;
      }
    }
    return found;
  }

  private @Nullable ReceivedTrap convert(
      PDU pdu,
      TrapVersion version,
      SnmpCredential credential,
      @Nullable String engineHex,
      boolean inform,
      boolean authNoPriv,
      Packet p) {
    List<? extends VariableBinding> vbs = pdu.getVariableBindings();
    Long uptime = null;
    Oid trapOid;
    ReceivedTrap.V1Fields v1 = null;
    int start = 0;
    if (pdu instanceof PDUv1 v) {
      Oid enterprise = TrapSupport.oid(v.getEnterprise());
      InetAddress agent = null;
      if (v.getAgentAddress() != null && v.getAgentAddress().getInetAddress() != null) {
        InetAddress a = v.getAgentAddress().getInetAddress();
        agent = a.isAnyLocalAddress() ? null : a;
      }
      long specific = v.getSpecificTrap() & 0xFFFF_FFFFL;
      trapOid = V1Traps.trapOid(enterprise, v.getGenericTrap(), specific);
      v1 = new ReceivedTrap.V1Fields(enterprise, v.getGenericTrap(), specific, agent);
      uptime = v.getTimestamp() & 0xFFFF_FFFFL;
    } else {
      Oid found = null;
      for (int i = 0; i < Math.min(2, vbs.size()); i++) {
        VariableBinding vb = vbs.get(i);
        if (vb.getOid().equals(SYS_UPTIME) && i == 0) {
          SnmpValue t = TrapSupport.value(vb.getVariable());
          if (t.type() == SnmpValue.Type.TIMETICKS) {
            uptime = t.longValue();
          }
          start = 1;
        } else if (vb.getOid().equals(SNMP_TRAP_OID)) {
          SnmpValue t = TrapSupport.value(vb.getVariable());
          found = t.oidValue();
          start = i + 1;
          break;
        }
      }
      if (found == null) {
        return null;
      }
      trapOid = found;
    }
    List<VarBind> out = new ArrayList<>(vbs.size());
    boolean truncated = false;
    int total = 0;
    for (int i = start; i < vbs.size(); i++) {
      VariableBinding vb = vbs.get(i);
      Oid oid = TrapSupport.oid(vb.getOid());
      SnmpValue value = TrapSupport.value(vb.getVariable());
      int room =
          Math.max(
              0, Math.min(TrapLimits.VALUE_MAX_BYTES, TrapLimits.VALUES_TOTAL_MAX_BYTES - total));
      if (value.length() > room) {
        value = cut(value, room);
        truncated = true;
      }
      total += value.length();
      out.add(new VarBind(oid, value));
    }
    return new ReceivedTrap(
        clock.instant(),
        p.source,
        p.port,
        version,
        credential.id(),
        engineHex,
        inform,
        authNoPriv,
        trapOid,
        uptime,
        v1,
        out,
        truncated);
  }

  private static SnmpValue cut(SnmpValue v, int n) {
    byte[] b = Arrays.copyOf(v.bytes(), n);
    return v.type() == SnmpValue.Type.OPAQUE ? SnmpValue.opaque(b) : SnmpValue.octets(b);
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    try {
      transport.close();
    } catch (IOException e) {
      // closing anyway
    }
    usm.users(Map.of());
    for (SnmpCredential c : communities) {
      c.destroy();
    }
    for (SnmpCredential c : usersV3) {
      c.destroy();
    }
    communities = List.of();
    usersV3 = List.of();
  }
}
