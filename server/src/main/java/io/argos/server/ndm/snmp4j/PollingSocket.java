/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.ndm.snmp4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.snmp4j.CommandResponderEvent;
import org.snmp4j.MessageDispatcherImpl;
import org.snmp4j.PDU;
import org.snmp4j.Snmp;
import org.snmp4j.Target;
import org.snmp4j.TransportMapping;
import org.snmp4j.event.ResponseEvent;
import org.snmp4j.event.ResponseListener;
import org.snmp4j.mp.CounterSupport;
import org.snmp4j.mp.MPv2c;
import org.snmp4j.mp.MPv3;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.security.SecurityLevel;
import org.snmp4j.security.SecurityModel;
import org.snmp4j.security.SecurityModels;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.security.USM;
import org.snmp4j.security.UsmTimeEntry;
import org.snmp4j.smi.Address;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.transport.DefaultUdpTransportMapping;

/**
 * One shared polling socket (docs/24 section 2.4): an SNMP4J {@link Snmp} with v2c and v3 message
 * processing on one UDP port; requests are matched to answers by request id (v2c) or message id
 * (v3). USM error reports that SNMP4J's standard report strategy drops because they come at
 * noAuthNoPriv (unknown user, wrong digest, decryption error, unsupported security level) are seen
 * here and end the waiting request at once with their reason instead of a timeout.
 */
final class PollingSocket implements AutoCloseable {

  /** USM reports that end a request with their reason. */
  static final List<OID> SECURITY_REPORTS =
      List.of(
          SnmpConstants.usmStatsUnknownUserNames,
          SnmpConstants.usmStatsWrongDigests,
          SnmpConstants.usmStatsDecryptionErrors,
          SnmpConstants.usmStatsUnsupportedSecLevels,
          SnmpConstants.usmStatsNotInTimeWindows,
          SnmpConstants.usmStatsUnknownEngineIDs);

  /**
   * The outcome of one exchange.
   *
   * @param response the response (a RESPONSE or a REPORT PDU), or null on timeout
   * @param report a USM report seen for this exchange outside SNMP4J's matching, or null
   */
  record Exchange(@Nullable PDU response, @Nullable OID report) {}

  private final ReportAwareSnmp snmp;
  private final USM usm;
  private final DefaultUdpTransportMapping transport;
  private final Map<String, Waiter> waiters = new ConcurrentHashMap<>();

  PollingSocket(int index, int receiveBufferBytes, SecurityProtocols protocols) {
    try {
      byte[] localEngine =
          MPv3.createLocalEngineID(
              new OctetString(("argos-ndm-" + index).getBytes(StandardCharsets.US_ASCII)));
      this.usm = new USM(protocols, new OctetString(localEngine), 0);
      SecurityModels models = SecurityModels.getCollection(new SecurityModel[] {usm});
      MessageDispatcherImpl dispatcher = new MessageDispatcherImpl();
      dispatcher.addMessageProcessingModel(new MPv2c());
      dispatcher.addMessageProcessingModel(
          new MPv3(localEngine, null, protocols, models, CounterSupport.getInstance()));
      this.transport = new DefaultUdpTransportMapping(new UdpAddress("0.0.0.0/0"), false);
      transport.setReceiveBufferSize(receiveBufferBytes);
      this.snmp = new ReportAwareSnmp(dispatcher, transport, waiters);
      snmp.listen();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot open an SNMP polling socket", e);
    }
  }

  /**
   * Sends {@code pdu} once (no SNMP4J retry: the session retries itself) and waits for its answer
   * up to the target's timeout.
   */
  Exchange exchange(PDU pdu, Target<UdpAddress> target) throws InterruptedException {
    String key = key(target.getAddress());
    Waiter waiter = new Waiter();
    ResponseListener listener =
        new ResponseListener() {
          @Override
          public <A extends Address> void onResponse(ResponseEvent<A> event) {
            ((Snmp) event.getSource()).cancel(event.getRequest(), this);
            waiter.done.complete(event.getResponse());
          }
        };
    waiters.put(key, waiter);
    try {
      snmp.send(pdu, target, null, listener);
      @Nullable PDU response;
      try {
        response =
            waiter.done.get(
                target.getTimeout() * (target.getRetries() + 1L) + 1_000L, TimeUnit.MILLISECONDS);
      } catch (TimeoutException | ExecutionException e) {
        response = null;
      }
      if (response == null) {
        snmp.cancel(pdu, listener);
        return new Exchange(null, waiter.report);
      }
      return new Exchange(response, null);
    } catch (IOException e) {
      return new Exchange(null, null);
    } finally {
      waiters.remove(key, waiter);
    }
  }

  /**
   * v3 engine discovery: the authoritative engine ID of {@code address}, or null when nothing
   * answered.
   */
  byte @Nullable [] discover(UdpAddress address, long timeoutMillis) {
    return snmp.discoverAuthoritativeEngineID(address, timeoutMillis);
  }

  /** snmpEngineBoots of a v3 engine as last seen, or -1. */
  long engineBoots(byte[] engineId) {
    UsmTimeEntry e = usm.getTimeTable().getEntry(new OctetString(engineId));
    return e == null ? -1 : e.getEngineBoots();
  }

  /** snmpEngineTime of a v3 engine as last seen, or -1. */
  long engineTime(byte[] engineId) {
    UsmTimeEntry e = usm.getTimeTable().getEntry(new OctetString(engineId));
    return e == null ? -1 : e.getLatestReceivedTime();
  }

  /** Forgets the time of a v3 engine (after a new discovery). */
  void forgetEngine(byte[] engineId) {
    usm.removeEngineTime(new OctetString(engineId));
  }

  @Override
  public void close() {
    try {
      snmp.close();
    } catch (IOException e) {
      // closing anyway
    }
  }

  static String key(Address address) {
    if (address instanceof UdpAddress u) {
      InetAddress a = u.getInetAddress();
      return a.getHostAddress() + "/" + u.getPort();
    }
    return String.valueOf(address);
  }

  /** The waiting request of one peer: a USM report seen for it. */
  static final class Waiter {
    final CompletableFuture<@Nullable PDU> done = new CompletableFuture<>();
    volatile @Nullable OID report;
  }

  /** Snmp that sees USM reports before its report handler drops them. */
  private static final class ReportAwareSnmp extends Snmp {
    private final Map<String, Waiter> waiters;

    ReportAwareSnmp(
        MessageDispatcherImpl dispatcher,
        TransportMapping<? extends Address> transport,
        Map<String, Waiter> waiters) {
      super(dispatcher, transport);
      this.waiters = waiters;
    }

    @Override
    public <A extends Address> void processPdu(CommandResponderEvent<A> event) {
      PDU pdu = event.getPDU();
      if (pdu != null
          && pdu.getType() == PDU.REPORT
          && pdu.size() == 1
          && event.getSecurityLevel() == SecurityLevel.NOAUTH_NOPRIV) {
        OID oid = pdu.get(0).getOid();
        Waiter w = waiters.get(key(event.getPeerAddress()));
        if (w != null && SECURITY_REPORTS.contains(oid)) {
          w.report = oid;
          w.done.complete(null);
        }
      }
      super.processPdu(event);
    }
  }
}
