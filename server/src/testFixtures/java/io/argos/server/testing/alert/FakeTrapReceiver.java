/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.testing.alert;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.snmp4j.CommandResponder;
import org.snmp4j.CommandResponderEvent;
import org.snmp4j.MessageDispatcherImpl;
import org.snmp4j.MessageException;
import org.snmp4j.PDU;
import org.snmp4j.Snmp;
import org.snmp4j.mp.CounterSupport;
import org.snmp4j.mp.MPv2c;
import org.snmp4j.mp.MPv3;
import org.snmp4j.mp.StatusInformation;
import org.snmp4j.security.AuthHMAC128SHA224;
import org.snmp4j.security.AuthHMAC192SHA256;
import org.snmp4j.security.AuthHMAC256SHA384;
import org.snmp4j.security.AuthHMAC384SHA512;
import org.snmp4j.security.AuthSHA;
import org.snmp4j.security.PrivAES128;
import org.snmp4j.security.PrivAES192;
import org.snmp4j.security.PrivAES256;
import org.snmp4j.security.SecurityModel;
import org.snmp4j.security.SecurityModels;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.security.USM;
import org.snmp4j.security.UsmUser;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.VariableBinding;
import org.snmp4j.transport.DefaultUdpTransportMapping;

/**
 * An in-process SNMP notification receiver for the trap channel tests (JP0-CHANNELS, 18 §19 "알림 채널
 * Mock"): SNMP4J on 127.0.0.1 and a free UDP port, v2c communities and v3 users of the test, its
 * own engine ID (the authoritative engine of informs). It records every SNMPv2-Trap and
 * InformRequest it could decode and answers informs with a configurable error-status. No packet
 * leaves the machine; SNMP4J stays in test fixtures (docs/24 section 2.4 covers main classes).
 *
 * <pre>{@code
 * try (FakeTrapReceiver ems = FakeTrapReceiver.start()) {
 *   ems.community("public-test");
 *   ems.v3User("argos", "sha256", "authpass1", "aes128", "privpass1");
 *   ems.await(1, Duration.ofSeconds(10));
 * }
 * }</pre>
 */
public final class FakeTrapReceiver implements AutoCloseable {

  /** One received notification. */
  public record Received(
      Instant at,
      String type,
      int version,
      String securityName,
      int securityLevel,
      Map<String, String> variables) {

    /** The value of {@code oid} as text (strings as UTF-8, numbers in decimal), or null. */
    public String get(String oid) {
      return variables.get(oid);
    }
  }

  private final Snmp snmp;
  private final USM usm;
  private final byte[] engineId;
  private final DefaultUdpTransportMapping transport;
  private final List<Received> received = new CopyOnWriteArrayList<>();
  private final List<String> communities = new CopyOnWriteArrayList<>();
  private volatile int informErrorStatus;
  private volatile boolean answerInforms = true;

  private FakeTrapReceiver() throws IOException {
    engineId = MPv3.createLocalEngineID(new OctetString("argos-fake-ems"));
    SecurityProtocols protocols = new SecurityProtocols(SecurityProtocols.SecurityProtocolSet.none);
    protocols.addAuthenticationProtocol(new AuthSHA());
    protocols.addAuthenticationProtocol(new AuthHMAC128SHA224());
    protocols.addAuthenticationProtocol(new AuthHMAC192SHA256());
    protocols.addAuthenticationProtocol(new AuthHMAC256SHA384());
    protocols.addAuthenticationProtocol(new AuthHMAC384SHA512());
    protocols.addPrivacyProtocol(new PrivAES128());
    protocols.addPrivacyProtocol(new PrivAES192());
    protocols.addPrivacyProtocol(new PrivAES256());
    usm = new USM(protocols, new OctetString(engineId), 1);
    usm.setEngineDiscoveryEnabled(true);
    MessageDispatcherImpl dispatcher = new MessageDispatcherImpl();
    dispatcher.addMessageProcessingModel(new MPv2c());
    dispatcher.addMessageProcessingModel(
        new MPv3(
            engineId,
            null,
            protocols,
            SecurityModels.getCollection(new SecurityModel[] {usm}),
            CounterSupport.getInstance()));
    transport =
        new DefaultUdpTransportMapping(new UdpAddress(InetAddress.getLoopbackAddress(), 0), false);
    snmp = new Snmp(dispatcher, transport);
    snmp.addCommandResponder(new Responder());
    snmp.listen();
  }

  /** A receiver on 127.0.0.1 and a free port. */
  public static FakeTrapReceiver start() {
    try {
      return new FakeTrapReceiver();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The UDP port. */
  public int port() {
    return transport.getListenAddress().getPort();
  }

  /** This receiver's engine ID (lower-case hex): the authoritative engine of informs. */
  public String engineIdHex() {
    return HexFormat.of().formatHex(engineId);
  }

  /** Accepts v2c notifications with {@code community}. */
  public FakeTrapReceiver community(String community) {
    communities.add(community);
    return this;
  }

  /**
   * Adds a v3 user for any sender engine (traps: SNMP4J localizes the keys for the sender's engine
   * on first sight) and for this receiver's engine (informs).
   *
   * @param auth {@code sha1}, {@code sha224}, {@code sha256}, {@code sha384} or {@code sha512}
   * @param priv {@code aes128}, {@code aes192-blumenthal} or {@code aes256-blumenthal}, or null
   */
  public FakeTrapReceiver v3User(
      String user, String auth, String authPass, String priv, String privPass) {
    UsmUser u =
        new UsmUser(
            new OctetString(user),
            authOid(auth),
            new OctetString(authPass.getBytes(StandardCharsets.UTF_8)),
            priv == null ? null : privOid(priv),
            privPass == null ? null : new OctetString(privPass.getBytes(StandardCharsets.UTF_8)));
    usm.addUser(u);
    usm.addUser(u, new OctetString(engineId));
    return this;
  }

  /** Adds a v3 user localized to a known sender engine (the trap sender's engine ID). */
  public FakeTrapReceiver v3UserFor(
      String senderEngineHex,
      String user,
      String auth,
      String authPass,
      String priv,
      String privPass) {
    UsmUser u =
        new UsmUser(
            new OctetString(user),
            authOid(auth),
            new OctetString(authPass.getBytes(StandardCharsets.UTF_8)),
            priv == null ? null : privOid(priv),
            privPass == null ? null : new OctetString(privPass.getBytes(StandardCharsets.UTF_8)));
    usm.addUser(u, new OctetString(HexFormat.of().parseHex(senderEngineHex)));
    return this;
  }

  /** The error-status of the following inform answers (0: success). */
  public FakeTrapReceiver informErrorStatus(int status) {
    this.informErrorStatus = status;
    return this;
  }

  /** Whether informs are answered (false: the sender times out). */
  public FakeTrapReceiver answerInforms(boolean answer) {
    this.answerInforms = answer;
    return this;
  }

  /** The notifications so far, in order. */
  public List<Received> received() {
    return new ArrayList<>(received);
  }

  /**
   * Waits until at least {@code count} notifications arrived.
   *
   * @throws AssertionError when they did not arrive in time
   */
  public List<Received> await(int count, Duration timeout) {
    long end = System.nanoTime() + timeout.toNanos();
    while (received.size() < count) {
      if (System.nanoTime() > end) {
        throw new AssertionError(
            "expected " + count + " SNMP notifications, got " + received.size() + " in " + timeout);
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new AssertionError("interrupted", e);
      }
    }
    return received();
  }

  /** Forgets the recorded notifications. */
  public void clear() {
    received.clear();
  }

  @Override
  public void close() {
    try {
      snmp.close();
    } catch (IOException e) {
      // closing
    }
  }

  private static OID authOid(String key) {
    return switch (key) {
      case "sha1" -> AuthSHA.ID;
      case "sha224" -> AuthHMAC128SHA224.ID;
      case "sha256" -> AuthHMAC192SHA256.ID;
      case "sha384" -> AuthHMAC256SHA384.ID;
      case "sha512" -> AuthHMAC384SHA512.ID;
      default -> throw new IllegalArgumentException(key);
    };
  }

  private static OID privOid(String key) {
    return switch (key) {
      case "aes128" -> PrivAES128.ID;
      case "aes192-blumenthal" -> PrivAES192.ID;
      case "aes256-blumenthal" -> PrivAES256.ID;
      default -> throw new IllegalArgumentException(key);
    };
  }

  private final class Responder implements CommandResponder {
    @Override
    public <A extends org.snmp4j.smi.Address> void processPdu(CommandResponderEvent<A> event) {
      PDU pdu = event.getPDU();
      if (pdu == null || (pdu.getType() != PDU.TRAP && pdu.getType() != PDU.INFORM)) {
        return;
      }
      String security = new String(event.getSecurityName(), StandardCharsets.UTF_8);
      if (event.getMessageProcessingModel() != MPv3.ID && !communities.contains(security)) {
        return;
      }
      Map<String, String> vars = new LinkedHashMap<>();
      for (VariableBinding vb : pdu.getVariableBindings()) {
        String value =
            vb.getVariable() instanceof OctetString s
                ? new String(s.getValue(), StandardCharsets.UTF_8)
                : vb.getVariable().toString();
        vars.put(vb.getOid().toDottedString(), value);
      }
      received.add(
          new Received(
              Instant.now(),
              pdu.getType() == PDU.INFORM ? "inform" : "trap",
              event.getMessageProcessingModel(),
              security,
              event.getSecurityLevel(),
              Map.copyOf(vars)));
      if (pdu.getType() == PDU.INFORM && answerInforms) {
        PDU response = (PDU) pdu.clone();
        response.setType(PDU.RESPONSE);
        response.setErrorStatus(informErrorStatus);
        response.setErrorIndex(0);
        StatusInformation status = new StatusInformation();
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
                  status);
        } catch (MessageException e) {
          // the sender times out
        }
      }
      event.setProcessed(true);
    }
  }
}
