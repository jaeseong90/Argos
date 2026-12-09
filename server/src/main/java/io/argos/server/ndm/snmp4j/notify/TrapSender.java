/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j.notify;

import io.argos.server.alert.channel.ChannelConfig;
import io.argos.server.alert.channel.DeliveryException;
import io.argos.server.alert.channel.SnmpTrapOids;
import io.argos.server.alert.channel.TrapTransport;
import io.argos.server.config.ArgosProperties;
import io.argos.server.integrations.spi.snmp.AuthProtocol;
import io.argos.server.integrations.spi.snmp.PrivProtocol;
import io.argos.server.integrations.spi.snmp.SnmpValue;
import io.argos.server.integrations.spi.snmp.TrapSecurity;
import io.argos.server.integrations.spi.snmp.VarBind;
import io.argos.server.ndm.snmp4j.Snmp4jLogging;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snmp4j.CommunityTarget;
import org.snmp4j.MessageDispatcherImpl;
import org.snmp4j.PDU;
import org.snmp4j.ScopedPDU;
import org.snmp4j.Snmp;
import org.snmp4j.Target;
import org.snmp4j.UserTarget;
import org.snmp4j.event.ResponseEvent;
import org.snmp4j.mp.CounterSupport;
import org.snmp4j.mp.MPv2c;
import org.snmp4j.mp.MPv3;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.security.AuthHMAC128SHA224;
import org.snmp4j.security.AuthHMAC192SHA256;
import org.snmp4j.security.AuthHMAC256SHA384;
import org.snmp4j.security.AuthHMAC384SHA512;
import org.snmp4j.security.AuthSHA;
import org.snmp4j.security.PrivAES128;
import org.snmp4j.security.PrivAES192;
import org.snmp4j.security.PrivAES256;
import org.snmp4j.security.SecurityLevel;
import org.snmp4j.security.SecurityModel;
import org.snmp4j.security.SecurityModels;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.security.USM;
import org.snmp4j.security.UsmUser;
import org.snmp4j.security.nonstandard.PrivAES192With3DESKeyExtension;
import org.snmp4j.security.nonstandard.PrivAES256With3DESKeyExtension;
import org.snmp4j.smi.Gauge32;
import org.snmp4j.smi.Integer32;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.TimeTicks;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.Variable;
import org.snmp4j.smi.VariableBinding;
import org.snmp4j.transport.DefaultUdpTransportMapping;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The SNMP4J side of the SNMP trap channel (12 §5.14.2, ADR-0011 C-317, docs/24 section 2.4): the
 * only class of the channel that imports {@code org.snmp4j}. One {@code Snmp} instance with its own
 * message dispatcher and USM (not the polling sockets' nor the trap listener's), one UDP socket
 * bound to an ephemeral port of {@code argos.alert.snmp.bind-address}: it receives nothing but the
 * answers to its own informs (no command responder is registered, so requests and traps that reach
 * it are dropped). No SET PDU is ever built (SEC-121).
 *
 * <ul>
 *   <li>v2c: {@code CommunityTarget}; the community travels in clear text (the channel screen
 *       warns).
 *   <li>v3 trap: this server is the authoritative engine: engine ID {@code ndm.engine_id} ({@link
 *       TrapSecurity#localEngineIdHex()}), boots and time from {@link EngineBoots} (increased and
 *       stored before the first send of a start). The user's keys are localized to that engine.
 *   <li>v3 inform: the receiver is authoritative: its engine ID is discovered once per channel and
 *       receiver address and kept in memory; the keys are localized to it.
 *   <li>One send at a time (a user name of two channels may carry different passphrases; an inform
 *       waits at most 3 seconds for its answer).
 * </ul>
 *
 * Nothing is logged with a community, passphrase, key or variable value; SNMP4J's own log goes
 * through {@link Snmp4jLogging}.
 */
@Component
public class TrapSender implements TrapTransport {

  private static final Logger LOG = LoggerFactory.getLogger(TrapSender.class);

  /** Wait for an inform's answer (12 §5.14.2). */
  static final long INFORM_TIMEOUT_MS = 3_000;

  /** Discovered inform receivers kept at most. */
  static final int MAX_RECEIVERS = 256;

  private final ObjectProvider<TrapSecurity> security;
  private final EngineBoots boots;
  private final String bindAddress;
  private final Object lock = new Object();
  private final Map<String, byte[]> receivers =
      new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
          return size() > MAX_RECEIVERS;
        }
      };
  private @Nullable Snmp snmp;
  private @Nullable USM usm;
  private byte @Nullable [] localEngine;
  private @Nullable DefaultUdpTransportMapping socket;

  public TrapSender(
      ObjectProvider<TrapSecurity> security, EngineBoots boots, ArgosProperties properties) {
    this.security = security;
    this.boots = boots;
    String bind = properties.alert().snmp().bindAddress();
    this.bindAddress = bind == null ? "0.0.0.0" : bind;
  }

  @Override
  public @Nullable String localEngineIdHex() {
    try {
      TrapSecurity s = security.getIfAvailable();
      return s == null ? null : s.localEngineIdHex();
    } catch (RuntimeException e) {
      return null;
    }
  }

  @Override
  public Result send(Request request) throws DeliveryException {
    long start = System.nanoTime();
    ChannelConfig.Snmp s = request.settings();
    synchronized (lock) {
      Snmp engine = open(s.v3());
      UdpAddress address =
          new UdpAddress(request.destination().pinned(), request.destination().port());
      PDU pdu = s.v3() ? scoped(s) : new PDU();
      if (s.inform()) {
        pdu.setType(PDU.INFORM);
      } else {
        pdu.setType(PDU.TRAP);
      }
      pdu.add(
          new VariableBinding(
              new OID(SnmpTrapOids.SYS_UP_TIME), new TimeTicks(boots.upTimeHundredths())));
      pdu.add(
          new VariableBinding(
              new OID(SnmpTrapOids.SNMP_TRAP_OID), new OID(request.trapOid().toIntArray())));
      for (VarBind v : request.variables()) {
        pdu.add(new VariableBinding(new OID(v.oid().toIntArray()), variable(v.value())));
      }
      Target<UdpAddress> target =
          s.v3() ? userTarget(engine, request.channelId(), address, s) : community(address, s);
      try {
        if (!s.inform()) {
          engine.send(pdu, target);
          return new Result(0, (System.nanoTime() - start) / 1_000_000L);
        }
        ResponseEvent<UdpAddress> event = engine.send(pdu, target);
        PDU response = event == null ? null : event.getResponse();
        if (response == null) {
          throw DeliveryException.transientFailure("inform_timeout", null);
        }
        if (response.getType() == PDU.REPORT) {
          receivers.remove(receiverKey(request.channelId(), address));
          throw DeliveryException.permanent("inform_error", null);
        }
        return new Result(response.getErrorStatus(), (System.nanoTime() - start) / 1_000_000L);
      } catch (IOException e) {
        throw DeliveryException.transientFailure("connect_failed", null);
      }
    }
  }

  /** The sender and its USM, opened on the first send (the engine boots are stored first). */
  private Snmp open(boolean v3) throws DeliveryException {
    if (v3 && localEngine == null && snmp != null) {
      close();
    }
    if (snmp != null) {
      return snmp;
    }
    Snmp4jLogging.install();
    byte[] engineId = null;
    String hex = localEngineIdHex();
    if (hex != null) {
      engineId = HexFormat.of().parseHex(hex);
    } else if (v3) {
      throw DeliveryException.permanent("snmp_unavailable", null);
    }
    try {
      MessageDispatcherImpl dispatcher = new MessageDispatcherImpl();
      dispatcher.addMessageProcessingModel(new MPv2c());
      SecurityProtocols protocols = protocols();
      if (engineId != null) {
        int engineBoots = boots.boots();
        USM u = new USM(protocols, new OctetString(engineId), engineBoots);
        u.setLocalEngine(new OctetString(engineId), engineBoots, boots.engineTimeSeconds());
        u.setEngineDiscoveryEnabled(true);
        SecurityModels models = SecurityModels.getCollection(new SecurityModel[] {u});
        dispatcher.addMessageProcessingModel(
            new MPv3(engineId, null, protocols, models, CounterSupport.getInstance()));
        this.usm = u;
        this.localEngine = engineId;
      }
      DefaultUdpTransportMapping transport =
          new DefaultUdpTransportMapping(
              new UdpAddress(InetAddress.getByName(bindAddress), 0), false);
      Snmp opened = new Snmp(dispatcher, transport);
      opened.listen();
      this.socket = transport;
      this.snmp = opened;
      return opened;
    } catch (IOException e) {
      LOG.warn("The SNMP trap sender could not open its socket: {}", e.getClass().getSimpleName());
      throw DeliveryException.transientFailure("connect_failed", null);
    }
  }

  /** The local UDP port of the sending socket, or -1 when it is not open (tests). */
  public int localPort() {
    synchronized (lock) {
      return socket == null ? -1 : socket.getListenAddress().getPort();
    }
  }

  @PreDestroy
  void close() {
    synchronized (lock) {
      if (snmp != null) {
        try {
          snmp.close();
        } catch (IOException e) {
          // closing
        }
      }
      snmp = null;
      usm = null;
      localEngine = null;
      socket = null;
      receivers.clear();
    }
  }

  private static ScopedPDU scoped(ChannelConfig.Snmp s) {
    ScopedPDU pdu = new ScopedPDU();
    if (s.contextName() != null) {
      pdu.setContextName(new OctetString(s.contextName()));
    }
    return pdu;
  }

  private static CommunityTarget<UdpAddress> community(UdpAddress address, ChannelConfig.Snmp s) {
    CommunityTarget<UdpAddress> t =
        new CommunityTarget<>(address, new OctetString(Objects.requireNonNull(s.community())));
    t.setVersion(SnmpConstants.version2c);
    t.setTimeout(INFORM_TIMEOUT_MS);
    t.setRetries(0);
    return t;
  }

  private UserTarget<UdpAddress> userTarget(
      Snmp engine, UUID channel, UdpAddress address, ChannelConfig.Snmp s)
      throws DeliveryException {
    USM u = Objects.requireNonNull(usm, "usm");
    byte[] authoritative;
    if (s.inform()) {
      String key = receiverKey(channel, address);
      authoritative = receivers.get(key);
      if (authoritative == null) {
        authoritative = engine.discoverAuthoritativeEngineID(address, INFORM_TIMEOUT_MS);
        if (authoritative == null || authoritative.length == 0) {
          throw DeliveryException.transientFailure("inform_timeout", null);
        }
        receivers.put(key, authoritative);
      }
    } else {
      authoritative = Objects.requireNonNull(localEngine, "engine");
    }
    OctetString user = new OctetString(Objects.requireNonNull(s.user()));
    boolean priv = "authPriv".equals(s.securityLevel());
    UsmUser usmUser =
        new UsmUser(
            user,
            authOid(AuthProtocol.of(Objects.requireNonNull(s.authProtocol()))),
            new OctetString(
                Objects.requireNonNull(s.authPassphrase()).getBytes(StandardCharsets.UTF_8)),
            priv ? privOid(PrivProtocol.of(Objects.requireNonNull(s.privProtocol()))) : null,
            priv
                ? new OctetString(
                    Objects.requireNonNull(s.privPassphrase()).getBytes(StandardCharsets.UTF_8))
                : null);
    u.removeAllUsers(user);
    u.addUser(usmUser, new OctetString(authoritative));
    UserTarget<UdpAddress> t = new UserTarget<>();
    t.setAddress(address);
    t.setVersion(SnmpConstants.version3);
    t.setSecurityModel(SecurityModel.SECURITY_MODEL_USM);
    t.setSecurityName(user);
    t.setSecurityLevel(priv ? SecurityLevel.AUTH_PRIV : SecurityLevel.AUTH_NOPRIV);
    t.setAuthoritativeEngineID(authoritative);
    t.setTimeout(INFORM_TIMEOUT_MS);
    t.setRetries(0);
    return t;
  }

  private static String receiverKey(UUID channel, UdpAddress address) {
    return channel + "|" + address;
  }

  /** The protocols a channel may use: MD5 and DES are refused at save (16 §8.7) and absent here. */
  static SecurityProtocols protocols() {
    SecurityProtocols p = new SecurityProtocols(SecurityProtocols.SecurityProtocolSet.none);
    p.addAuthenticationProtocol(new AuthSHA());
    p.addAuthenticationProtocol(new AuthHMAC128SHA224());
    p.addAuthenticationProtocol(new AuthHMAC192SHA256());
    p.addAuthenticationProtocol(new AuthHMAC256SHA384());
    p.addAuthenticationProtocol(new AuthHMAC384SHA512());
    p.addPrivacyProtocol(new PrivAES128());
    p.addPrivacyProtocol(new PrivAES192());
    p.addPrivacyProtocol(new PrivAES256());
    p.addPrivacyProtocol(new PrivAES192With3DESKeyExtension());
    p.addPrivacyProtocol(new PrivAES256With3DESKeyExtension());
    return p;
  }

  static OID authOid(AuthProtocol p) {
    return switch (p) {
      case SHA1 -> AuthSHA.ID;
      case SHA224 -> AuthHMAC128SHA224.ID;
      case SHA256 -> AuthHMAC192SHA256.ID;
      case SHA384 -> AuthHMAC256SHA384.ID;
      case SHA512 -> AuthHMAC384SHA512.ID;
      case MD5 -> throw new IllegalArgumentException("MD5 is refused (16 §8.7)");
    };
  }

  static OID privOid(PrivProtocol p) {
    return switch (p) {
      case AES128 -> PrivAES128.ID;
      case AES192_BLUMENTHAL -> PrivAES192.ID;
      case AES256_BLUMENTHAL -> PrivAES256.ID;
      case AES192_CISCO -> PrivAES192With3DESKeyExtension.ID;
      case AES256_CISCO -> PrivAES256With3DESKeyExtension.ID;
      case DES -> throw new IllegalArgumentException("DES is refused (16 §8.7)");
    };
  }

  private static Variable variable(SnmpValue v) {
    return switch (v.type()) {
      case INTEGER -> new Integer32((int) v.longValue());
      case OCTET_STRING -> new OctetString(v.bytes());
      case GAUGE32 -> new Gauge32(v.longValue());
      case TIMETICKS -> new TimeTicks(v.longValue());
      case OBJECT_IDENTIFIER -> new OID(Objects.requireNonNull(v.oidValue()).toIntArray());
      default -> throw new IllegalArgumentException("not a notification variable type");
    };
  }
}
