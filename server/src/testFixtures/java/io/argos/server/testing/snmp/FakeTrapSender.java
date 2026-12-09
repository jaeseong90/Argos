/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.snmp;

import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.Oid;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.snmp4j.TrapSupport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;
import org.snmp4j.CommunityTarget;
import org.snmp4j.MessageDispatcherImpl;
import org.snmp4j.PDU;
import org.snmp4j.PDUv1;
import org.snmp4j.ScopedPDU;
import org.snmp4j.Snmp;
import org.snmp4j.TransportStateReference;
import org.snmp4j.UserTarget;
import org.snmp4j.event.ResponseEvent;
import org.snmp4j.mp.CounterSupport;
import org.snmp4j.mp.MPv1;
import org.snmp4j.mp.MPv2c;
import org.snmp4j.mp.MPv3;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.security.SecurityLevel;
import org.snmp4j.security.SecurityModel;
import org.snmp4j.security.SecurityModels;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.security.USM;
import org.snmp4j.security.UsmUser;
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
import org.snmp4j.transport.TransportListener;

/**
 * Sends SNMP notifications to a trap listener on the loopback (tests of docs/24 section 8 only; the
 * SNMP4J core, never a real device or receiver). v1 and v2c traps, v2c informs, v3 traps with the
 * sender as the authoritative engine (any engine ID per send: the engine ID flood of T-SEC-119d),
 * v3 informs to the listener's engine and raw datagrams. Every datagram that reaches the sender's
 * socket is counted ({@link #datagramsReceived()}): the listener must stay silent to unknown
 * senders (SEC-123).
 *
 * <p>Only TRAP, V1TRAP and INFORM PDUs are built here (the PDU type is always a constant).
 */
public final class FakeTrapSender implements AutoCloseable {

  /** {@code sysUpTime.0}. */
  public static final Oid SYS_UP_TIME = Oid.parse("1.3.6.1.2.1.1.3.0");

  /** {@code snmpTrapOID.0}. */
  public static final Oid SNMP_TRAP_OID = Oid.parse("1.3.6.1.6.3.1.1.4.1.0");

  /** {@code snmpTrapAddress.0}. */
  public static final Oid SNMP_TRAP_ADDRESS = Oid.parse("1.3.6.1.6.3.18.1.3.0");

  private static final SecureRandom RANDOM = new SecureRandom();

  /**
   * A v3 user as the sender knows it.
   *
   * @param user the user name
   * @param auth the authentication protocol, or null for noAuthNoPriv
   * @param authPassphrase the authentication passphrase, or null
   * @param priv the privacy protocol, or null for authNoPriv
   * @param privPassphrase the privacy passphrase, or null
   */
  public record V3User(
      String user,
      @Nullable AuthProtocol auth,
      @Nullable String authPassphrase,
      @Nullable PrivProtocol priv,
      @Nullable String privPassphrase) {

    /** Checks. */
    public V3User {
      Objects.requireNonNull(user, "user");
      if ((auth == null) != (authPassphrase == null)
          || (priv == null) != (privPassphrase == null)) {
        throw new IllegalArgumentException("protocol and passphrase go together");
      }
      if (auth == null && priv != null) {
        throw new IllegalArgumentException("privacy needs authentication");
      }
    }

    int level() {
      if (auth == null) {
        return SecurityLevel.NOAUTH_NOPRIV;
      }
      return priv == null ? SecurityLevel.AUTH_NOPRIV : SecurityLevel.AUTH_PRIV;
    }
  }

  private final UdpAddress target;
  private final DefaultUdpTransportMapping transport;
  private final Snmp snmp;
  private final MPv3 mpv3;
  private final USM usm;
  private final AtomicInteger received = new AtomicInteger();
  private final List<Integer> sentLengths = new CopyOnWriteArrayList<>();
  private final List<Integer> receivedLengths = new CopyOnWriteArrayList<>();
  private byte[] engineId;
  private final long started = System.nanoTime();

  /** A sender bound to an ephemeral port of {@code bind} that sends to {@code target:port}. */
  public FakeTrapSender(InetAddress bind, InetAddress target, int port) {
    this.target = new UdpAddress(target, port);
    this.engineId = randomEngineId();
    try {
      transport =
          new DefaultUdpTransportMapping(new UdpAddress(bind, 0), false) {
            @Override
            public void sendMessage(
                UdpAddress address,
                byte[] message,
                TransportStateReference state,
                long timeoutMillis,
                int maxRetries)
                throws IOException {
              sentLengths.add(message.length);
              super.sendMessage(address, message, state, timeoutMillis, maxRetries);
            }
          };
      MessageDispatcherImpl dispatcher = new MessageDispatcherImpl();
      dispatcher.addMessageProcessingModel(new MPv1());
      dispatcher.addMessageProcessingModel(new MPv2c());
      SecurityProtocols protocols = TrapSupport.allProtocols();
      usm = new USM(protocols, new OctetString(engineId), 1);
      SecurityModels models = SecurityModels.getCollection(new SecurityModel[] {usm});
      mpv3 = new MPv3(engineId, null, protocols, models, CounterSupport.getInstance());
      dispatcher.addMessageProcessingModel(mpv3);
      transport.addTransportListener(new Counter());
      snmp = new Snmp(dispatcher, transport);
      snmp.listen();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A sender on the loopback to {@code 127.0.0.1:port}. */
  public static FakeTrapSender loopback(int port) {
    InetAddress lo = InetAddress.getLoopbackAddress();
    return new FakeTrapSender(lo, lo, port);
  }

  /** A random engine ID of the enterprise format (RFC 3411: 0x80 + enterprise + 8 octets). */
  public static byte[] randomEngineId() {
    byte[] b = new byte[13];
    ByteBuffer.wrap(b).putInt(0x80000000 | 99999).put((byte) 4);
    byte[] tail = new byte[8];
    RANDOM.nextBytes(tail);
    System.arraycopy(tail, 0, b, 5, 8);
    return b;
  }

  /** The sender's own engine ID (lower-case hex), the authoritative engine of its v3 traps. */
  public String engineIdHex() {
    return HexFormat.of().formatHex(engineId);
  }

  /** The local UDP port. */
  public int localPort() {
    return transport.getListenAddress().getPort();
  }

  /** Datagrams that reached the sender's socket so far (answers, reports). */
  public int datagramsReceived() {
    return received.get();
  }

  /** The lengths of the datagrams sent, in order. */
  public List<Integer> sentLengths() {
    return List.copyOf(sentLengths);
  }

  /** The lengths of the datagrams received, in order. */
  public List<Integer> receivedLengths() {
    return List.copyOf(receivedLengths);
  }

  /** A v1 trap (RFC 1157). */
  public void v1Trap(
      String community,
      Oid enterprise,
      int generic,
      int specific,
      @Nullable InetAddress agentAddr,
      long timeTicks,
      List<VarBind> varbinds) {
    PDUv1 pdu = new PDUv1();
    pdu.setType(PDU.V1TRAP);
    pdu.setEnterprise(new OID(enterprise.toIntArray()));
    pdu.setGenericTrap(generic);
    pdu.setSpecificTrap(specific);
    pdu.setAgentAddress(
        new IpAddress(agentAddr == null ? new byte[] {0, 0, 0, 0} : agentAddr.getAddress()));
    pdu.setTimestamp(timeTicks);
    add(pdu, varbinds);
    send(pdu, community(community, SnmpConstants.version1));
  }

  /** A v2c trap (sysUpTime.0, snmpTrapOID.0, then {@code varbinds}). */
  public void v2cTrap(String community, Oid trapOid, List<VarBind> varbinds) {
    PDU pdu = new PDU();
    pdu.setType(PDU.TRAP);
    header(pdu, trapOid);
    add(pdu, varbinds);
    send(pdu, community(community, SnmpConstants.version2c));
  }

  /** A v2c inform; returns the answer's varbinds, or null when none came within {@code timeout}. */
  public @Nullable List<VarBind> v2cInform(
      String community, Oid trapOid, List<VarBind> varbinds, Duration timeout) {
    PDU pdu = new PDU();
    pdu.setType(PDU.INFORM);
    header(pdu, trapOid);
    add(pdu, varbinds);
    CommunityTarget<UdpAddress> t = community(community, SnmpConstants.version2c);
    t.setTimeout(timeout.toMillis());
    return answer(pdu, t);
  }

  /** A v3 trap with the sender's current engine ID as the authoritative engine. */
  public void v3Trap(V3User user, Oid trapOid, List<VarBind> varbinds) {
    v3Trap(user, engineId, trapOid, varbinds);
  }

  /** A v3 trap with {@code engine} as the authoritative engine (the sender's engine ID changes). */
  public synchronized void v3Trap(V3User user, byte[] engine, Oid trapOid, List<VarBind> varbinds) {
    engineId = engine.clone();
    mpv3.setLocalEngineID(engineId);
    usm.setLocalEngine(new OctetString(engineId), 1, uptimeSeconds());
    ScopedPDU pdu = new ScopedPDU();
    pdu.setType(PDU.TRAP);
    header(pdu, trapOid);
    add(pdu, varbinds);
    send(pdu, userTarget(user, engineId));
  }

  /**
   * A v3 inform to the listener's engine {@code receiverEngineIdHex}; returns the answer's
   * varbinds, or null when no answer (only reports or nothing) came within {@code timeout}.
   */
  public synchronized @Nullable List<VarBind> v3Inform(
      V3User user,
      String receiverEngineIdHex,
      Oid trapOid,
      List<VarBind> varbinds,
      Duration timeout) {
    byte[] receiver = HexFormat.of().parseHex(receiverEngineIdHex);
    ScopedPDU pdu = new ScopedPDU();
    pdu.setType(PDU.INFORM);
    header(pdu, trapOid);
    add(pdu, varbinds);
    UserTarget<UdpAddress> t = userTarget(user, receiver);
    t.setTimeout(timeout.toMillis());
    t.setRetries(1);
    return answer(pdu, t);
  }

  /** Sends {@code datagram} as is from a separate socket of {@code bind}. */
  public static void raw(InetAddress bind, InetAddress target, int port, byte[] datagram) {
    try (DatagramSocket s = new DatagramSocket(new InetSocketAddress(bind, 0))) {
      s.send(new DatagramPacket(datagram, datagram.length, target, port));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** A text value. */
  public static VarBind text(String oid, String value) {
    return new VarBind(Oid.parse(oid), SnmpValue.text(value));
  }

  /** An INTEGER value. */
  public static VarBind integer(String oid, int value) {
    return new VarBind(Oid.parse(oid), SnmpValue.integer(value));
  }

  /** {@code snmpTrapAddress.0} with {@code address}. */
  public static VarBind trapAddress(InetAddress address) {
    return new VarBind(SNMP_TRAP_ADDRESS, SnmpValue.ipAddress(address.getAddress()));
  }

  private void header(PDU pdu, Oid trapOid) {
    pdu.add(
        new VariableBinding(
            new OID(SYS_UP_TIME.toIntArray()), new TimeTicks(uptimeSeconds() * 100L)));
    pdu.add(
        new VariableBinding(new OID(SNMP_TRAP_OID.toIntArray()), new OID(trapOid.toIntArray())));
  }

  private int uptimeSeconds() {
    return (int) Math.min(Integer.MAX_VALUE, (System.nanoTime() - started) / 1_000_000_000L);
  }

  private static void add(PDU pdu, List<VarBind> varbinds) {
    for (VarBind vb : varbinds) {
      pdu.add(new VariableBinding(new OID(vb.oid().toIntArray()), variable(vb.value())));
    }
  }

  private CommunityTarget<UdpAddress> community(String community, int version) {
    CommunityTarget<UdpAddress> t =
        new CommunityTarget<>(target, new OctetString(community.getBytes(StandardCharsets.UTF_8)));
    t.setVersion(version);
    t.setRetries(0);
    t.setTimeout(1_000);
    return t;
  }

  private UserTarget<UdpAddress> userTarget(V3User user, byte[] authoritative) {
    OctetString name = new OctetString(user.user().getBytes(StandardCharsets.UTF_8));
    UsmUser u =
        new UsmUser(
            name,
            user.auth() == null ? null : TrapSupport.authProtocol(user.auth()),
            user.authPassphrase() == null ? null : new OctetString(user.authPassphrase()),
            user.priv() == null ? null : TrapSupport.privProtocol(user.priv()),
            user.privPassphrase() == null ? null : new OctetString(user.privPassphrase()));
    usm.removeAllUsers(name);
    usm.addUser(u, new OctetString(authoritative));
    UserTarget<UdpAddress> t = new UserTarget<>();
    t.setAddress(target);
    t.setVersion(SnmpConstants.version3);
    t.setSecurityModel(SecurityModel.SECURITY_MODEL_USM);
    t.setSecurityName(name);
    t.setSecurityLevel(user.level());
    t.setAuthoritativeEngineID(authoritative);
    t.setRetries(0);
    t.setTimeout(1_000);
    return t;
  }

  private void send(PDU pdu, org.snmp4j.Target<UdpAddress> t) {
    try {
      snmp.send(pdu, t);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private @Nullable List<VarBind> answer(PDU pdu, org.snmp4j.Target<UdpAddress> t) {
    ResponseEvent<UdpAddress> e;
    try {
      e = snmp.send(pdu, t);
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
    PDU r = e == null ? null : e.getResponse();
    if (r == null || r.getType() != PDU.RESPONSE) {
      return null;
    }
    return r.getVariableBindings().stream()
        .map(vb -> new VarBind(TrapSupport.oid(vb.getOid()), TrapSupport.value(vb.getVariable())))
        .toList();
  }

  private static Variable variable(SnmpValue v) {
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

  /** Counts every datagram that reaches the socket. */
  private final class Counter implements TransportListener {
    @Override
    public <A extends org.snmp4j.smi.Address> void processMessage(
        org.snmp4j.TransportMapping<? super A> sourceTransport,
        A incomingAddress,
        ByteBuffer wholeMessage,
        TransportStateReference tmStateReference) {
      received.incrementAndGet();
      receivedLengths.add(wholeMessage.remaining());
    }
  }

  @Override
  public void close() {
    try {
      snmp.close();
    } catch (IOException e) {
      // closing anyway
    }
  }
}
